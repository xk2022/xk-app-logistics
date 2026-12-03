package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xksystem.logistics.support.Driver005Database;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.ResourceKind;
import com.xksystem.logistics.tms.ResourcePosition;
import com.xksystem.logistics.tms.TmsDtos;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.execution.ExecutionDtos;
import com.xksystem.logistics.tms.execution.ExecutionPhase;
import com.xksystem.logistics.tms.execution.ExecutionValidation;
import com.xksystem.logistics.tom.TaskQueries;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * New isolated migration proof, not a rerun of the historical suites. Each database
 * is created on the explicitly guarded native cluster and dropped by its creator.
 * Legacy fixtures are written under their original V9/V10 constraints, then carried
 * to V17 before this work package's upgrade. No constraint or trigger is disabled.
 */
@Execution(ExecutionMode.SAME_THREAD)
class Driver005UpgradeIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant AT = Instant.parse("2026-11-20T08:00:00.123456Z");
    private static final List<String> DRIVER_TABLES = List.of("tms_execution_protocol", "tms_driver_scope_lock",
            "tms_driver_run", "tms_driver_command", "tms_driver_event", "tms_driver_exception",
            "tms_driver_exception_request", "tms_driver_photo", "tms_driver_event_photo",
            "tms_driver_exception_event", "tms_driver_submission");

    @Test
    void initializesEmptyV18WithoutAccountsDriverFactsOrFormalPolicyAndRetainsDeferredSeals() throws Exception {
        try (OwnedDatabase database = OwnedDatabase.create()) {
            assertThat(database.flyway("18").migrate().migrationsExecuted).isEqualTo(18);
            assertThat(database.flyway("18").validateWithResult().validationSuccessful).isTrue();
            assertThat(database.flyway("18").migrate().migrationsExecuted).isZero();
            JdbcTemplate jdbc = database.jdbc();
            assertVersions(jdbc, 18);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.upms_account", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.crm_customer", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_assignment", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_exception_approval", Long.class)).isZero();
            for (String table : DRIVER_TABLES) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics." + quote(table), Long.class))
                        .as("No synthetic or formal fact is seeded in %s", table).isZero();
            }
            assertSeals(jdbc);
            System.out.println(JSON.writeValueAsString(Map.of("proof", "005_EMPTY_V18",
                    "serverVersionNum", 170012, "migrationVersions", 18, "newFactRows", 0,
                    "schemaSha256", schemaDigest(jdbc), "formalActivation", "BLOCKED")));
        }
    }

    @Test
    void upgradesNonemptyV17PreservingEveryOldRowReceiptAndChecksumWithOnlyTechnicalLegacyBackfill() throws Exception {
        String upgradedSchema;
        try (OwnedDatabase database = OwnedDatabase.create()) {
            assertThat(database.flyway("9").migrate().migrationsExecuted).isEqualTo(9);
            JdbcTemplate jdbc = database.jdbc();
            Fixture fixture = seedLegacyV9(jdbc);
            assertThat(database.flyway("10").migrate().migrationsExecuted).isEqualTo(1);
            String departureJson = seedLegacyV10(jdbc, fixture);
            assertThat(database.flyway("17").migrate().migrationsExecuted).isEqualTo(7);
            assertThat(database.flyway("17").validateWithResult().validationSuccessful).isTrue();
            assertVersions(jdbc, 17);

            Map<String, TableProof> before = businessProofs(jdbc);
            assertThat(before.size()).isGreaterThanOrEqualTo(49);
            for (String table : List.of("upms_account", "crm_customer", "crm_contact", "crm_address",
                    "fms_driver", "fms_vehicle", "order_core", "tom_order", "transport_task",
                    "tms_assignment", "tms_resource_reservation", "tms_dispatch_event", "tms_idempotency",
                    "tms_execution", "tms_execution_event", "tms_execution_command")) {
                assertThat(before.get(table).rows()).as("Nonempty synthetic baseline in %s", table).isPositive();
            }
            List<String> historyColumns = columns(jdbc, "flyway_schema_history");
            int historyRank = jdbc.queryForObject("SELECT max(installed_rank) FROM logistics.flyway_schema_history", Integer.class);
            TableProof originalHistory = tableProof(jdbc, "flyway_schema_history", historyColumns,
                    " WHERE t.installed_rank <= " + historyRank);
            var checksums = jdbc.queryForList("SELECT version,checksum,script FROM logistics.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank");
            String rawReceipt = jdbc.queryForObject("SELECT original_data::text FROM logistics.tms_execution_command WHERE assignment_id=?", String.class, fixture.legacy().id());
            assertThat(rawReceipt).isEqualTo(departureJson);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE released_at IS NULL AND completion_id IS NULL", Long.class)).isEqualTo(4);

            assertThat(database.flyway("18").migrate().migrationsExecuted).isEqualTo(1);
            assertThat(database.flyway("18").validateWithResult().validationSuccessful).isTrue();
            assertVersions(jdbc, 18);
            assertThat(jdbc.queryForList("SELECT version,checksum,script FROM logistics.flyway_schema_history WHERE installed_rank<=? AND success AND version IS NOT NULL ORDER BY installed_rank", historyRank))
                    .isEqualTo(checksums);
            assertThat(tableProof(jdbc, "flyway_schema_history", historyColumns, " WHERE t.installed_rank <= " + historyRank))
                    .isEqualTo(originalHistory);
            for (var entry : before.entrySet()) {
                assertThat(columns(jdbc, entry.getKey())).as("Original column list in %s", entry.getKey()).isEqualTo(entry.getValue().columns());
                assertThat(tableProof(jdbc, entry.getKey(), entry.getValue().columns(), ""))
                        .as("Complete original text/JSON/bytea rows in %s", entry.getKey()).isEqualTo(entry.getValue());
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_execution_protocol", Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForMap("SELECT assignment_id,protocol,cause FROM logistics.tms_execution_protocol"))
                    .containsEntry("assignment_id", fixture.legacy().id()).containsEntry("protocol", "LEGACY_V1")
                    .containsEntry("cause", "MIGRATED_EXISTING_FACT");
            assertThat(jdbc.queryForList("SELECT assignment_id FROM logistics.tms_driver_scope_lock ORDER BY assignment_id", UUID.class))
                    .containsExactlyInAnyOrder(fixture.legacy().id(), fixture.waiting().id());
            for (String table : DRIVER_TABLES.subList(2, DRIVER_TABLES.size())) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics." + quote(table), Long.class))
                        .as("Upgrade does not fabricate driver history in %s", table).isZero();
            }
            assertRejected(jdbc, "SELECT logistics.claim_execution_protocol(?,'DRIVER_005')", fixture.legacy().id());
            assertRejected(jdbc, "SELECT logistics.claim_execution_protocol(?,'LEGACY_V1')", fixture.waiting().id());
            assertRejected(jdbc, "SELECT logistics.claim_execution_protocol(?,'DRIVER_005')", fixture.waiting().id());
            assertRejected(jdbc, "DELETE FROM logistics.tms_execution_protocol WHERE assignment_id=?", fixture.legacy().id());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_execution_protocol", Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_driver_scope_lock", Long.class)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT original_data::text FROM logistics.tms_execution_command WHERE assignment_id=?", String.class, fixture.legacy().id()))
                    .isEqualTo(rawReceipt);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE released_at IS NULL AND completion_id IS NULL", Long.class)).isEqualTo(4);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_completion", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tom_order_closure", Long.class)).isZero();
            assertSeals(jdbc);
            Map<String, TableProof> after = new LinkedHashMap<>();
            before.forEach((table, proof) -> after.put(table, tableProof(jdbc, table, proof.columns(), "")));
            assertThat(after).isEqualTo(before);
            var historyAfter = tableProof(jdbc, "flyway_schema_history", historyColumns, "");
            assertThat(database.flyway("18").migrate().migrationsExecuted).isZero();
            assertThat(tableProof(jdbc, "flyway_schema_history", historyColumns, "")).isEqualTo(historyAfter);
            upgradedSchema = schemaDigest(jdbc);
            System.out.println(JSON.writeValueAsString(Map.of("proof", "005_NONEMPTY_V17_TO_V18",
                    "existingTableProofs", before, "oldFlywayRows", originalHistory.rows(),
                    "oldFlywaySha256", originalHistory.sha256(), "legacyProtocolBackfill", 1,
                    "assignmentScopeAnchors", 2, "activeReservationRows", 4,
                    "historicalReceiptSha256", sha256(rawReceipt.getBytes(StandardCharsets.UTF_8)),
                    "schemaSha256", upgradedSchema, "formalActivation", "BLOCKED")));
        }
        // Disk-constrained environment: the nonempty database is gone before the
        // independent empty initializer is created. No second clone remains alive.
        try (OwnedDatabase empty = OwnedDatabase.create()) {
            assertThat(empty.flyway("18").migrate().migrationsExecuted).isEqualTo(18);
            assertThat(schemaDigest(empty.jdbc())).as("Nonempty upgrade and independent empty initialization have the same complete schema")
                    .isEqualTo(upgradedSchema);
        }
    }

    private static Fixture seedLegacyV9(JdbcTemplate jdbc) {
        UUID admin = UUID.randomUUID(), customer = UUID.randomUUID(), type = UUID.randomUUID();
        OffsetDateTime at = AT.atOffset(ZoneOffset.UTC);
        insertDisabledAccount(jdbc, admin, "ADMIN", at);
        jdbc.update("INSERT INTO logistics.crm_customer(id,customer_code,name,tax_id,phone,email,enabled,version,created_at,updated_at,created_by,updated_by) VALUES (?,'SYNTHETIC_005_UPGRADE','合成升級客戶 é ',NULL,NULL,NULL,false,7,?,?,?,?)", customer, at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.crm_contact(id,customer_id,name,title,enabled,version,created_at,updated_at,created_by,updated_by) VALUES (?,?,'合成聯絡人','Synthetic only',true,2,?,?,?,?)", UUID.randomUUID(), customer, at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.crm_address(id,customer_id,label,address,enabled,version,created_at,updated_at,created_by,updated_by) VALUES (?,?,'SYNTHETIC','合成保留地址 é ',false,4,?,?,?,?)", UUID.randomUUID(), customer, at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.adm_dict_item(id,category_id,code,label,enabled,sort_order,read_only,version,created_at,updated_at) SELECT ?,id,'SYNTHETIC_005_UPGRADE','合成升級車種',true,0,false,0,?,? FROM logistics.adm_dict_category WHERE code='VEHICLE_TYPE'", type, at, at);
        Assignment legacy = seedAssignment(jdbc, admin, customer, type, at, "LEGACY");
        Assignment waiting = seedAssignment(jdbc, admin, customer, type, at, "WAITING");
        return new Fixture(legacy, waiting);
    }

    private static Assignment seedAssignment(JdbcTemplate jdbc, UUID admin, UUID customer, UUID type,
            OffsetDateTime at, String label) {
        UUID account = UUID.randomUUID(), driver = UUID.randomUUID(), vehicle = UUID.randomUUID();
        UUID order = UUID.randomUUID(), cargo = UUID.randomUUID(), task = UUID.randomUUID(), assignment = UUID.randomUUID();
        insertDisabledAccount(jdbc, account, "DRIVER", at);
        String code = "SYNTHETIC005_" + label, plate = "SYNTHETIC005-" + label;
        String orderNo = "SYNTHETIC005-ORDER-" + label, taskNo = "SYNTHETIC005-TASK-" + label;
        jdbc.update("INSERT INTO logistics.fms_driver(id,driver_code,name,account_id,employment_status,duty_status,version,created_at,created_by,updated_at,updated_by) VALUES (?,?,'合成升級司機',?,'ACTIVE','ON_DUTY',0,?,?,?,?)", driver, code, account, at, admin, at, admin);
        jdbc.update("INSERT INTO logistics.fms_vehicle(id,plate_no,vehicle_type_id,capacity_ton,administrative_status,version,created_at,created_by,updated_at,updated_by) VALUES (?,?,?,12.3400,'AVAILABLE',0,?,?,?,?)", vehicle, plate, type, at, admin, at, admin);
        jdbc.update("INSERT INTO logistics.order_core(id,company_scope,order_no,lifecycle_status,created_at,updated_at,created_by,updated_by) VALUES (?,'SINGLE_COMPANY',?,'OPEN',?,?,?,?)", order, orderNo, at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.tom_order(order_id,order_type,customer_id,customer_name,acceptance_status,version,remark,shipping_present,created_at,updated_at,created_by,updated_by) VALUES (?,'LOCAL',?,'合成歷史名稱','ACCEPTED',1,?,false,?,?,?,?)", order, customer, "合成\u0000原文 é ".getBytes(StandardCharsets.UTF_8), at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.cargo_item(id,order_id,client_ref,input_position,sequence,item_kind,package_qty,gross_weight,cbm,created_at,updated_at,created_by,updated_by) VALUES (?,?,'CARGO',0,1,'CARGO',1,0.0000000000000000001,0,?,?,?,?)", cargo, order, at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.transport_task(id,task_no,order_id,item_id,client_ref,input_position,task_kind,pickup_name,pickup_address,delivery_name,delivery_address,contact_present,required_task,created_at,updated_at,created_by,updated_by) VALUES (?,?,?,?,'TASK',0,?,?,?,?,?,false,true,?,?,?,?)", task, taskNo, order, cargo, bytes("SYNTHETIC"), bytes("合成出發"), bytes("合成\u0000地址 é "), bytes("合成抵達"), bytes("合成目的地"), at, at, admin, admin);
        jdbc.update("INSERT INTO logistics.tms_task_dispatch(task_id,order_id,company_scope,order_no,task_no,source_order_version,generation) VALUES (?,?,'SINGLE_COMPANY',?,?,1,1)", task, order, orderNo, taskNo);
        var source = new TaskQueries.Source(task, taskNo, order, orderNo, "LOCAL", 1,
                new TaskQueries.Item("CARGO", null, null, 1, "0.0000000000000000001", "0"),
                "SYNTHETIC", "合成出發", "合成\u0000地址 é ", "合成抵達", "合成目的地", null, null, null, true);
        var driverSnapshot = new TmsDtos.DriverSnapshot(driver, code, "合成升級司機", 0);
        var vehicleSnapshot = new TmsDtos.VehicleSnapshot(vehicle, plate, type, "SYNTHETIC_005_UPGRADE", "合成升級車種", 0);
        var reservations = List.of(new TmsDtos.Reservation(UUID.randomUUID(), ResourceKind.DRIVER, ResourcePosition.DRIVER, driver, AT, null, null),
                new TmsDtos.Reservation(UUID.randomUUID(), ResourceKind.VEHICLE, ResourcePosition.MAIN, vehicle, AT, null, null));
        var event = new TmsDtos.Event(UUID.randomUUID(), "ASSIGNED", assignment, null, 0, 1, admin, AT, null);
        var value = new TmsDtos.Assignment(assignment, task, order, "ASSIGNED", 0, 1, null,
                driverSnapshot, vehicleSnapshot, null, source, PolicyMode.SYNTHETIC_TEST_ONLY, admin, AT,
                null, null, null, null, null, reservations, List.of(event));
        String original = JSON.writeValueAsString(new TmsDtos.CommandResult(task, 1, value));
        jdbc.update("INSERT INTO logistics.tms_assignment(id,task_id,order_id,status,version,assigned_generation,driver_id,main_vehicle_id,driver_snapshot,main_vehicle_snapshot,source_snapshot,policy_mode,assigned_by,assigned_at) VALUES (?,?,?,'ASSIGNED',0,1,?,?,?::json,?::json,?::json,'SYNTHETIC_TEST_ONLY',?,?)", assignment, task, order, driver, vehicle, JSON.writeValueAsString(driverSnapshot), JSON.writeValueAsString(vehicleSnapshot), JSON.writeValueAsString(source), admin, at);
        for (var reservation : reservations) {
            boolean isDriver = reservation.kind() == ResourceKind.DRIVER;
            jdbc.update("INSERT INTO logistics.tms_resource_reservation(id,assignment_id,driver_id,vehicle_id,position,acquired_at) VALUES (?,?,?,?,?,?)", reservation.id(), assignment, isDriver ? driver : null, isDriver ? null : vehicle, reservation.position().name(), at);
        }
        jdbc.update("INSERT INTO logistics.tms_dispatch_event(id,task_id,action,assignment_id,from_generation,to_generation,actor_id,occurred_at,snapshot) VALUES (?,?,'ASSIGNED',?,0,1,?,?,?::json)", event.id(), task, assignment, admin, at, original);
        var command = JSON.createObjectNode().put("expectedGeneration", 0).put("driverId", driver.toString()).put("mainVehicleId", vehicle.toString()).putNull("trailerId");
        TmsValidation.command(command, TmsValidation.Action.ASSIGN);
        jdbc.update("INSERT INTO logistics.tms_idempotency(id,company_scope,actor_id,http_method,canonical_path,idempotency_key,request_hash,task_id,original_status,original_data,created_at) VALUES (?,'SINGLE_COMPANY',?,'POST',?,?,?,?,200,?::json,?)", UUID.randomUUID(), admin, "/api/v1/tms/tasks/" + task + "/dispatch", "synthetic005-" + assignment, TmsValidation.hash(command), task, original, at);
        return new Assignment(assignment, task, driver, account);
    }

    private static String seedLegacyV10(JdbcTemplate jdbc, Fixture fixture) {
        Assignment assignment = fixture.legacy();
        Instant occurred = AT.plusSeconds(60);
        var result = new ExecutionDtos.DepartureResult(assignment.id(), assignment.task(),
                new ExecutionDtos.View(ExecutionPhase.DEPARTED, 1, occurred));
        String original = JSON.writeValueAsString(result);
        OffsetDateTime at = occurred.atOffset(ZoneOffset.UTC);
        var command = ExecutionValidation.command(bytes("{\"expectedVersion\":0}"));
        jdbc.update("INSERT INTO logistics.tms_execution(assignment_id,phase,version,departed_at,updated_at) VALUES (?,'DEPARTED',1,?,?)", assignment.id(), at, at);
        jdbc.update("INSERT INTO logistics.tms_execution_event(id,assignment_id,from_phase,to_phase,from_version,to_version,actor_id,occurred_at,snapshot) VALUES (?,?,'WAITING','DEPARTED',0,1,?,?,?::json)", UUID.randomUUID(), assignment.id(), assignment.account(), at, original);
        jdbc.update("INSERT INTO logistics.tms_execution_command(id,company_scope,actor_id,driver_id,http_method,canonical_path,idempotency_key,request_hash,assignment_id,task_id,original_status,original_data,created_at) VALUES (?,'SINGLE_COMPANY',?,?,'POST',?,?,?,?,?,200,?::json,?)", UUID.randomUUID(), assignment.account(), assignment.driver(), "/api/v1/tms/my-tasks/" + assignment.id() + "/depart", "synthetic005-depart-" + assignment.id(), command.hash(), assignment.id(), assignment.task(), original, at);
        return original;
    }

    private static void insertDisabledAccount(JdbcTemplate jdbc, UUID id, String role, OffsetDateTime at) {
        // This is an intentionally non-authenticatable historical row, not a shared credential.
        jdbc.update("INSERT INTO logistics.upms_account(id,username,display_name,role,enabled,must_change_password,password_hash,auth_version,version,created_at,updated_at) VALUES (?,?, '合成升級帳號',?,false,true,'!',0,0,?,?)", id, "upgrade005." + id.toString().replace("-", ""), role, at, at);
    }

    private static Map<String, TableProof> businessProofs(JdbcTemplate jdbc) {
        var proofs = new LinkedHashMap<String, TableProof>();
        for (String table : jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' AND tablename NOT IN ('flyway_schema_history','upms_lock') ORDER BY tablename", String.class)) {
            proofs.put(table, tableProof(jdbc, table, columns(jdbc, table), ""));
        }
        return proofs;
    }

    private static List<String> columns(JdbcTemplate jdbc, String table) {
        return jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema='logistics' AND table_name=? ORDER BY ordinal_position", String.class, table);
    }

    private static TableProof tableProof(JdbcTemplate jdbc, String table, List<String> columns, String predicate) {
        String projection = columns.stream().map(name -> "t." + quote(name) + "::text").collect(java.util.stream.Collectors.joining(","));
        var rows = jdbc.queryForList("SELECT to_jsonb(ARRAY[" + projection + "])::text FROM logistics." + quote(table)
                + " t" + predicate + " ORDER BY 1", String.class);
        MessageDigest digest = digest();
        for (String row : rows) {
            byte[] value = row.getBytes(StandardCharsets.UTF_8);
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(value.length).array());
            digest.update(value);
        }
        return new TableProof(List.copyOf(columns), rows.size(), HexFormat.of().formatHex(digest.digest()));
    }

    private static String schemaDigest(JdbcTemplate jdbc) {
        var entries = new ArrayList<String>();
        entries.addAll(jdbc.queryForList("SELECT jsonb_build_array('column',table_name,column_name,ordinal_position,data_type,udt_name,is_nullable,column_default,is_generated,generation_expression)::text FROM information_schema.columns WHERE table_schema='logistics' ORDER BY table_name,ordinal_position", String.class));
        entries.addAll(jdbc.queryForList("SELECT jsonb_build_array('constraint',r.relname,c.conname,c.contype,c.condeferrable,c.condeferred,c.convalidated,pg_get_constraintdef(c.oid,true))::text FROM pg_constraint c JOIN pg_class r ON r.oid=c.conrelid JOIN pg_namespace n ON n.oid=r.relnamespace WHERE n.nspname='logistics' ORDER BY r.relname,c.conname", String.class));
        entries.addAll(jdbc.queryForList("SELECT jsonb_build_array('index',indexname,indexdef)::text FROM pg_indexes WHERE schemaname='logistics' ORDER BY indexname", String.class));
        entries.addAll(jdbc.queryForList("SELECT jsonb_build_array('trigger',r.relname,t.tgname,t.tgenabled,t.tgdeferrable,t.tginitdeferred,pg_get_triggerdef(t.oid,true))::text FROM pg_trigger t JOIN pg_class r ON r.oid=t.tgrelid JOIN pg_namespace n ON n.oid=r.relnamespace WHERE n.nspname='logistics' AND NOT t.tgisinternal ORDER BY r.relname,t.tgname", String.class));
        entries.addAll(jdbc.queryForList("SELECT jsonb_build_array('function',p.proname,pg_get_function_identity_arguments(p.oid),pg_get_functiondef(p.oid))::text FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='logistics' ORDER BY p.proname,pg_get_function_identity_arguments(p.oid)", String.class));
        return sha256(String.join("\n", entries).getBytes(StandardCharsets.UTF_8));
    }

    private static void assertVersions(JdbcTemplate jdbc, int last) {
        assertThat(jdbc.queryForList("SELECT version FROM logistics.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank", String.class))
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(1, last).mapToObj(Integer::toString).toList());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.flyway_schema_history WHERE NOT success", Long.class)).isZero();
    }

    private static void assertSeals(JdbcTemplate jdbc) {
        for (String name : List.of("execution_protocol_immutable", "tms_driver_scope_lock_immutable", "tms_driver_scope_lock_created",
                "tms_driver_run_protected", "tms_driver_event_actor", "a_driver_no_release", "a_driver_started_assignment",
                "tms_driver_photo_creation", "tms_driver_event_photo_sealed", "tms_driver_exception_protected")) {
            assertThat(jdbc.queryForObject("SELECT t.tgenabled='O' FROM pg_trigger t JOIN pg_class r ON r.oid=t.tgrelid JOIN pg_namespace n ON n.oid=r.relnamespace WHERE n.nspname='logistics' AND NOT t.tgisinternal AND t.tgname=?", Boolean.class, name)).as("Enabled V18 safety trigger %s", name).isTrue();
        }
        for (String name : List.of("tms_driver_run_head_proof", "tms_driver_command_proof", "tms_driver_event_proof",
                "tms_driver_photo_proof", "tms_driver_event_photo_proof", "tms_driver_protocol_proof",
                "tms_driver_case_state_proof", "tms_driver_case_event_proof", "tms_driver_dependency_request_proof",
                "tms_driver_submission_proof", "tms_driver_submission_event_proof")) {
            assertThat(jdbc.queryForObject("SELECT t.tgenabled='O' AND t.tgdeferrable AND t.tginitdeferred FROM pg_trigger t JOIN pg_class r ON r.oid=t.tgrelid JOIN pg_namespace n ON n.oid=r.relnamespace WHERE n.nspname='logistics' AND NOT t.tgisinternal AND t.tgname=?", Boolean.class, name)).as("Enabled deferred V18 proof trigger %s", name).isTrue();
        }
    }

    private static void assertRejected(JdbcTemplate jdbc, String sql, UUID assignment) {
        assertThatThrownBy(() -> jdbc.execute((Connection connection) -> {
            try (var statement = connection.prepareStatement(sql)) {
                statement.setObject(1, assignment);
                statement.execute();
            }
            return null;
        })).satisfies(failure -> {
            Throwable cause = failure;
            while (!(cause instanceof SQLException) && cause.getCause() != null) cause = cause.getCause();
            assertThat(cause).isInstanceOf(SQLException.class);
            assertThat(((SQLException) cause).getSQLState()).isEqualTo("23503");
        });
    }

    private static String quote(String identifier) {
        if (!identifier.matches("[a-z][a-z0-9_]*")) throw new IllegalArgumentException("Unexpected owned schema identifier");
        return '"' + identifier + '"';
    }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
    private static String sha256(byte[] value) { return HexFormat.of().formatHex(digest().digest(value)); }
    private record Assignment(UUID id, UUID task, UUID driver, UUID account) {}
    private record Fixture(Assignment legacy, Assignment waiting) {}
    private record TableProof(List<String> columns, long rows, String sha256) {}

    private static final class OwnedDatabase implements AutoCloseable {
        private final String name;
        private final String baseUrl;
        private final String url;
        private final String maintenanceUrl;
        private final String user;
        private final String password;
        private final String dataDirectory;
        private final JdbcTemplate jdbc;
        private boolean created;
        private OwnedDatabase(Map<String, Object> input) throws SQLException {
            name = "xk_logistics_005_upgrade_" + UUID.randomUUID().toString().replace("-", "");
            baseUrl = (String) input.get("spring.datasource.url");
            user = (String) input.get("spring.datasource.username");
            password = (String) input.get("spring.datasource.password");
            if (!baseUrl.endsWith("/" + Driver005Database.DATABASE)) throw new IllegalStateException("Explicit native base database required");
            url = baseUrl.substring(0, baseUrl.length() - Driver005Database.DATABASE.length()) + name;
            maintenanceUrl = baseUrl.substring(0, baseUrl.length() - Driver005Database.DATABASE.length()) + "template1";
            try (Connection admin = Driver005Database.open(); var statement = admin.createStatement();
                    var row = statement.executeQuery("SELECT current_setting('data_directory')")) {
                if (!row.next()) throw new IllegalStateException("Native identity unavailable");
                dataDirectory = row.getString(1);
            }
            try (Connection admin = maintenance(); var statement = admin.createStatement()) {
                statement.setQueryTimeout(15);
                // The fresh owned cluster's unused postgres database is not an implicit dependency.
                statement.execute("CREATE DATABASE " + quote(name) + " TEMPLATE template0");
                created = true;
            }
            var source = new DriverManagerDataSource(url, user, password);
            Properties options = new Properties();
            options.setProperty("connectTimeout", "5");
            options.setProperty("socketTimeout", "30");
            options.setProperty("options", "-c TimeZone=UTC -c DateStyle=ISO -c bytea_output=hex -c statement_timeout=20000 -c lock_timeout=5000");
            source.setConnectionProperties(options);
            jdbc = new JdbcTemplate(source);
            jdbc.setQueryTimeout(20);
            try (Connection check = source.getConnection(); var statement = check.createStatement();
                    var row = statement.executeQuery("SELECT current_database(),current_user,current_setting('server_version_num'),current_setting('data_directory')")) {
                if (!row.next() || !name.equals(row.getString(1)) || !user.equals(row.getString(2))
                        || !"170012".equals(row.getString(3)) || !dataDirectory.equals(row.getString(4))) {
                    throw new IllegalStateException("Owned upgrade database native identity mismatch");
                }
            } catch (SQLException | RuntimeException failure) {
                close();
                throw failure;
            }
        }
        static OwnedDatabase create() throws SQLException {
            // This verifies exact base DB, user, private real PGDATA and native 17.12 before CREATE DATABASE.
            return new OwnedDatabase(Driver005Database.applicationProperties());
        }
        JdbcTemplate jdbc() { return jdbc; }
        private Connection maintenance() throws SQLException {
            var properties = new Properties();
            properties.setProperty("user", user); properties.setProperty("password", password);
            properties.setProperty("connectTimeout", "5"); properties.setProperty("socketTimeout", "30");
            Connection connection = java.sql.DriverManager.getConnection(maintenanceUrl, properties);
            try (var statement = connection.createStatement(); var row = statement.executeQuery(
                    "SELECT current_database(),current_user,current_setting('server_version_num'),current_setting('data_directory')")) {
                if (!row.next() || !"template1".equals(row.getString(1)) || !user.equals(row.getString(2))
                        || !"170012".equals(row.getString(3)) || !dataDirectory.equals(row.getString(4))) {
                    connection.close(); throw new IllegalStateException("Owned native maintenance database identity mismatch");
                }
                return connection;
            } catch (SQLException | RuntimeException failure) {
                if (!connection.isClosed()) connection.close(); throw failure;
            }
        }
        Flyway flyway(String target) {
            return Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration")
                    .schemas("logistics").defaultSchema("logistics").cleanDisabled(true)
                    .validateOnMigrate(true).target(target).load();
        }
        @Override public void close() throws SQLException {
            if (!created) return;
            Driver005Database.applicationProperties();
            if (!name.matches("xk_logistics_005_upgrade_[0-9a-f]{32}")) throw new IllegalStateException("Refusing cleanup outside owned database");
            try (Connection admin = maintenance(); var statement = admin.createStatement()) {
                statement.setQueryTimeout(15);
                statement.execute("DROP DATABASE " + quote(name));
                created = false;
            }
        }
    }
}
