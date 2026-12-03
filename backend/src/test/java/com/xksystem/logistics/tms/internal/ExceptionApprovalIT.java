package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.support.MutableTestClock;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.TmsDtos;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.Assessment;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.RuleClass;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.Snapshot;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.Status;
import com.xksystem.logistics.tms.production.ExceptionApprovals.Approval;
import com.xksystem.logistics.tms.production.ExceptionApprovals.Context;
import com.xksystem.logistics.tms.production.ExceptionApprovals.Issue;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * D04 engineering tests use a disposable database and explicit synthetic policy only.
 * No policy, supervisor, whitelist, route or formal dispatch is activated.
 */
@Testcontainers
@SpringBootTest
@Import(ExceptionApprovalIT.Configuration.class)
class ExceptionApprovalIT {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(
            "postgres:17.12-bookworm@sha256:1eff563f6c868b9b433566e9f3cf6e5c79fbd3b95bf70ec7277d376cdbfc50d7")
            .asCompatibleSubstituteFor("postgres")).withStartupAttempts(3).withDatabaseName("xk_logistics_e2e");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @TestConfiguration
    static class Configuration {
        @Bean @Primary MutableTestClock exceptionApprovalClock() { return new MutableTestClock(); }
    }

    private static final Instant START = Instant.parse("2026-11-25T00:00:00Z");
    private static final String SCOPE = "SINGLE_COMPANY";
    private static final String RULE = "SYNTHETIC_TEST_ONLY_INTERNAL_RULE";
    private static final String VERSION = "SYNTHETIC_TEST_ONLY_POLICY_V1";
    private static final String DIGEST = "a".repeat(64);
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactions;
    @Autowired UpmsAuthorization authorization;
    @Autowired DriverQueries drivers;
    @Autowired VehicleQueries vehicles;
    @Autowired TaskQueries tasks;
    @Autowired TmsStore store;
    @Autowired MutableTestClock clock;
    @Autowired ApplicationContext application;
    private UUID admin;
    private UUID dispatcher;
    private UUID driverAccount;
    private UUID task;
    private UUID driver;
    private UUID main;
    private UUID trailer;
    private UUID mainType;
    private UUID trailerType;
    private UUID licenseType;
    private SyntheticPolicy policy;
    private ExceptionApprovalService service;

    /** No allow implementation exists in src/main or the Spring application context. */
    final class SyntheticPolicy implements ExceptionApprovalPolicy {
        Snapshot current;
        Assessment assessment = new Assessment(Status.VERIFIED, Status.VERIFIED, Status.VERIFIED, Set.of(RULE));
        SyntheticPolicy() {
            gate();
            current = new Snapshot(true, VERSION, DIGEST, "SYNTHETIC_TEST_ONLY_DESIGNATION_V1",
                    "SYNTHETIC_TEST_ONLY_WHITELIST_V1", Set.of(admin), Map.of(RULE, RuleClass.INTERNAL));
        }
        private void gate() {
            assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("xk_logistics_e2e");
        }
        @Override public Snapshot snapshot() { gate(); return current; }
        @Override public Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot d,
                VehicleQueries.Snapshot m, VehicleQueries.Snapshot t) { gate(); return assessment; }
    }

    @BeforeEach
    void arrangeSyntheticDataOutsideMeasuredApprovalOperations() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("xk_logistics_e2e");
        var tables = jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' "
                + "AND tablename NOT IN ('flyway_schema_history','upms_lock','adm_dict_category','adm_dict_item') ORDER BY tablename",
                String.class);
        for (String table : tables) assertThat(table).matches("[a-z_]+");
        jdbc.execute("TRUNCATE TABLE " + String.join(",", tables.stream().map(t -> "logistics." + t).toList()) + " CASCADE");
        jdbc.update("DELETE FROM logistics.adm_dict_item WHERE NOT read_only");
        jdbc.update("UPDATE logistics.adm_dict_category SET enabled=true");
        clock.reset();
        admin = account("ADMIN");
        dispatcher = account("DISPATCHER");
        driverAccount = account("DRIVER");
        mainType = dictionary("VEHICLE_TYPE", "SYNTHETIC_TMS_IT_MAIN");
        trailerType = dictionary("VEHICLE_TYPE", "SYNTHETIC_TMS_IT_TRAILER");
        licenseType = dictionary("DRIVER_LICENSE_TYPE", "SYNTHETIC_TEST_ONLY_APPROVAL_LICENSE");
        driver = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_driver(id,driver_code,name,employment_status,duty_status,license_type_id,version,created_at,created_by,updated_at,updated_by) "
                + "VALUES (?,?,?,'ACTIVE','ON_DUTY',?,0,?,?,?,?)", driver, "SYN-D04-" + driver.toString().substring(0, 12),
                "SYNTHETIC_TEST_ONLY", licenseType, timestamp(START), admin, timestamp(START), admin);
        main = vehicle(mainType);
        trailer = vehicle(trailerType);
        task = task();
        policy = new SyntheticPolicy();
        service = service(policy);
    }

    @Test
    void D04_IT01_designatedAdminIssuesImmutableContextAndServerDerivedAudit() {
        var approval = issue(Duration.ofHours(24));
        assertThat(approval.id()).isNotNull();
        assertThat(approval.context()).isEqualTo(context());
        assertThat(approval.approverId()).isEqualTo(admin);
        assertThat(approval.approverAuthVersion()).isZero();
        assertThat(approval.approvedAt()).isEqualTo(clock.instant());
        assertThat(approval.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofHours(24)));
        assertThat(approval.rules()).containsExactly(RULE);
        assertThat(approval.reason()).isEqualTo("SYNTHETIC_TEST_ONLY_REASON");
        assertThat(approval.payloadDigest()).matches("[0-9a-f]{64}");
        assertThat(count("tms_exception_approval")).isEqualTo(1);
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(application.getBeansOfType(ExceptionApprovalService.class)).isEmpty();
        assertThat(application.getBeansOfType(SyntheticPolicy.class)).isEmpty();
    }

    @Test
    void D04_IT02_adminRoleAloneAndOtherRolesCannotApprove() {
        UUID unlistedAdmin = account("ADMIN");
        for (UUID actor : List.of(unlistedAdmin, dispatcher, driverAccount)) {
            assertThatThrownBy(() -> inTransaction(() -> service.issue(principal(actor), request(context(), Duration.ofHours(1)))))
                    .isInstanceOf(RuntimeException.class);
        }
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT03_unconfirmedOrAbsentDesignationsAndWhitelistDenyEveryFormalRequest() {
        var confirmed = policy.current;
        var denied = List.of(
                new Snapshot(false, VERSION, DIGEST, confirmed.designationVersion(), confirmed.whitelistVersion(), Set.of(admin), Map.of(RULE, RuleClass.INTERNAL)),
                new Snapshot(true, VERSION, DIGEST, confirmed.designationVersion(), confirmed.whitelistVersion(), Set.of(), Map.of(RULE, RuleClass.INTERNAL)),
                new Snapshot(true, VERSION, DIGEST, confirmed.designationVersion(), confirmed.whitelistVersion(), Set.of(admin), Map.of()));
        for (Snapshot snapshot : denied) {
            policy.current = snapshot;
            assertIssueDenied();
        }
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT04_nonInternalWhitelistClassesCannotWaiveLegalSafetyQualificationOrOccupation() {
        var current = policy.current;
        for (RuleClass category : List.of(RuleClass.LEGAL, RuleClass.SAFETY, RuleClass.QUALIFICATION, RuleClass.OCCUPATION, RuleClass.UNKNOWN)) {
            policy.current = new Snapshot(true, VERSION, DIGEST, current.designationVersion(), current.whitelistVersion(),
                    Set.of(admin), Map.of(RULE, category));
            assertIssueDenied();
        }
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT05_legalSafetyAndRequiredQualificationUnknownOrRejectedAreHardBlockers() {
        for (Status denied : List.of(Status.UNKNOWN, Status.REJECTED)) {
            policy.assessment = new Assessment(denied, Status.VERIFIED, Status.VERIFIED, Set.of(RULE));
            assertIssueDenied();
            policy.assessment = new Assessment(Status.VERIFIED, denied, Status.VERIFIED, Set.of(RULE));
            assertIssueDenied();
            policy.assessment = new Assessment(Status.VERIFIED, Status.VERIFIED, denied, Set.of(RULE));
            assertIssueDenied();
        }
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT06_actualViolationSetMustExactlyMatchApprovedInternalRules() {
        for (Set<String> violated : List.of(Set.<String>of(), Set.of("SYNTHETIC_TEST_ONLY_UNKNOWN"), Set.of(RULE, "SYNTHETIC_TEST_ONLY_OTHER"))) {
            policy.assessment = new Assessment(Status.VERIFIED, Status.VERIFIED, Status.VERIFIED, violated);
            assertIssueDenied();
        }
        assertThatThrownBy(() -> inTransaction(() -> service.issue(principal(admin), new Issue(context(), Set.of(),
                "SYNTHETIC_TEST_ONLY_REASON", Duration.ofHours(1))))).isInstanceOf(RuntimeException.class);
    }

    @Test
    void D04_IT07_zeroNegativeAndOver24HourLifetimeCannotBeRoundedIntoValidity() {
        for (Duration lifetime : List.of(Duration.ZERO, Duration.ofNanos(-1), Duration.ofHours(24).plusNanos(1))) {
            assertThatThrownBy(() -> issue(lifetime)).isInstanceOf(RuntimeException.class);
        }
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT08_beforeExpiryConsumesOnceWithBoundAssignmentAndDispatcherAudit() {
        var approval = issue(Duration.ofHours(24));
        clock.advance(Duration.ofHours(24).minusNanos(1000));
        UUID assignment = consumeAndAssign(approval, dispatcher);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT assignment_id FROM logistics.tms_exception_approval_consumption WHERE approval_id=?",
                UUID.class, approval.id())).isEqualTo(assignment);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM logistics.tms_exception_approval_consumption WHERE approval_id=?",
                UUID.class, approval.id())).isEqualTo(dispatcher);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=? AND released_at IS NULL AND completion_id IS NULL",
                Long.class, assignment)).isEqualTo(3);
    }

    @Test
    void D04_IT09_exactExpiryAndAfterExpiryDenyWithoutConsumption() {
        var approval = issue(Duration.ofHours(1));
        clock.advance(Duration.ofHours(1));
        assertConsumeDenied(approval, context());
        clock.advance(Duration.ofNanos(1000));
        assertConsumeDenied(approval, context());
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT10_duplicateConsumptionIsRejectedAndOriginalAuditIsUnchanged() {
        var approval = issue(Duration.ofHours(1));
        UUID assignment = consumeAndAssign(approval, dispatcher);
        var before = jdbc.queryForMap("SELECT * FROM logistics.tms_exception_approval_consumption WHERE approval_id=?", approval.id());
        assertConsumeDenied(approval, context());
        assertThat(jdbc.queryForMap("SELECT * FROM logistics.tms_exception_approval_consumption WHERE approval_id=?", approval.id())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_assignment WHERE id=?", Long.class, assignment)).isEqualTo(1);
    }

    @Test
    void D04_IT11_concurrentConsumptionCommitsExactlyOneCompleteAssignment() throws Exception {
        var approval = issue(Duration.ofHours(1));
        var start = new CountDownLatch(1);
        var succeeded = new AtomicInteger();
        var rejected = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int index = 0; index < 2; index++) futures.add(pool.submit(() -> {
                try {
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    consumeAndAssign(approval, dispatcher);
                    succeeded.incrementAndGet();
                } catch (RuntimeException expectedRejection) { rejected.incrementAndGet(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
            }));
            start.countDown();
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        }
        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(1);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(count("tms_assignment")).isEqualTo(1);
        assertThat(count("tms_resource_reservation")).isEqualTo(3);
        assertThat(count("tms_dispatch_event")).isEqualTo(1);
    }

    @Test
    void D04_IT12_everyTaskGenerationResourceVersionAndPolicyBindingMismatchRejects() {
        var approval = issue(Duration.ofHours(1));
        Context original = context();
        for (Context changed : mismatches(original)) assertConsumeDenied(approval, changed);
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT13_currentSourceVersionChangesInvalidateUnusedApproval() {
        var approval = issue(Duration.ofHours(1));
        for (String table : List.of("fms_driver", "fms_vehicle")) {
            UUID resource = table.equals("fms_driver") ? driver : main;
            jdbc.update("UPDATE logistics." + table + " SET version=version+1 WHERE id=?", resource);
            assertConsumeDenied(approval, context());
            jdbc.update("UPDATE logistics." + table + " SET version=version-1 WHERE id=?", resource);
        }
        jdbc.update("UPDATE logistics.tom_order SET version=version+1 WHERE order_id=(SELECT order_id FROM logistics.transport_task WHERE id=?)", task);
        assertConsumeDenied(approval, context());
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT14_approverRevocationAuthenticationChangeAndForcedPasswordChangeInvalidateApproval() {
        var approval = issue(Duration.ofHours(1));
        jdbc.update("UPDATE logistics.upms_account SET enabled=false WHERE id=?", admin);
        assertConsumeDenied(approval, context());
        jdbc.update("UPDATE logistics.upms_account SET enabled=true,auth_version=1 WHERE id=?", admin);
        assertConsumeDenied(approval, context());
        jdbc.update("UPDATE logistics.upms_account SET auth_version=0,must_change_password=true WHERE id=?", admin);
        assertConsumeDenied(approval, context());
        jdbc.update("UPDATE logistics.upms_account SET must_change_password=false,role='DISPATCHER' WHERE id=?", admin);
        assertConsumeDenied(approval, context());
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT15_designationWhitelistOrPolicyChangeInvalidatesUnusedApproval() {
        var approval = issue(Duration.ofHours(1));
        var original = policy.current;
        var snapshots = List.of(
                new Snapshot(true, VERSION, DIGEST, "SYNTHETIC_TEST_ONLY_CHANGED", original.whitelistVersion(), Set.of(admin), original.whitelist()),
                new Snapshot(true, VERSION, DIGEST, original.designationVersion(), "SYNTHETIC_TEST_ONLY_CHANGED", Set.of(admin), original.whitelist()),
                new Snapshot(true, VERSION, DIGEST, original.designationVersion(), original.whitelistVersion(), Set.of(), original.whitelist()),
                new Snapshot(true, VERSION, DIGEST, original.designationVersion(), original.whitelistVersion(), Set.of(admin), Map.of()),
                new Snapshot(true, VERSION + "_CHANGED", DIGEST, original.designationVersion(), original.whitelistVersion(), Set.of(admin), original.whitelist()),
                new Snapshot(true, VERSION, "b".repeat(64), original.designationVersion(), original.whitelistVersion(), Set.of(admin), original.whitelist()));
        for (Snapshot snapshot : snapshots) {
            policy.current = snapshot;
            assertConsumeDenied(approval, context());
        }
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT16_outerTransactionRollbackLeavesNoPartialConsumptionAssignmentReservationOrAudit() {
        var approval = issue(Duration.ofHours(1));
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            writeSyntheticAssignment(approval, dispatcher);
            status.setRollbackOnly();
        });
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(count("tms_assignment")).isZero();
        assertThat(count("tms_resource_reservation")).isZero();
        assertThat(count("tms_dispatch_event")).isZero();
        assertThat(jdbc.queryForObject("SELECT generation FROM logistics.tms_task_dispatch WHERE task_id=?", Long.class, task)).isZero();
        consumeAndAssign(approval, dispatcher);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test
    void D04_IT17_deferredSealRejectsUnattachedConsumptionAtCommitAndAllowsRetry() {
        var approval = issue(Duration.ofHours(1));
        assertThatThrownBy(() -> inTransaction(() -> service.consumeWithinTransaction(principal(dispatcher), approval.id(), context(), UUID.randomUUID())))
                .isInstanceOf(RuntimeException.class);
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(count("tms_assignment")).isZero();
        consumeAndAssign(approval, dispatcher);
    }

    @Test
    void D04_IT18_approvalAndConsumptionUpdateDeleteAreRejectedByDatabase() {
        var approval = issue(Duration.ofHours(1));
        consumeAndAssign(approval, dispatcher);
        for (String table : List.of("tms_exception_approval", "tms_exception_approval_consumption")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE logistics." + table + " SET "
                    + (table.endsWith("consumption") ? "consumed_at=consumed_at" : "reason=reason")))
                    .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> jdbc.update("DELETE FROM logistics." + table)).isInstanceOf(RuntimeException.class);
        }
        assertThat(count("tms_exception_approval")).isEqualTo(1);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test
    void D04_IT19_absentReadOnlyAndForeignTransactionManagersAreRejected() {
        var approval = issue(Duration.ofHours(1));
        assertThatThrownBy(() -> service.issue(principal(admin), request(context(), Duration.ofHours(1))))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.consumeWithinTransaction(principal(dispatcher), approval.id(), context(), UUID.randomUUID()))
                .isInstanceOf(RuntimeException.class);
        var readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);
        assertThatThrownBy(() -> readOnly.execute(status -> service.consumeWithinTransaction(principal(dispatcher), approval.id(), context(), UUID.randomUUID())))
                .isInstanceOf(RuntimeException.class);
        var foreign = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        assertThatThrownBy(() -> foreign.execute(status -> service.consumeWithinTransaction(principal(dispatcher), approval.id(), context(), UUID.randomUUID())))
                .isInstanceOf(RuntimeException.class);
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT20_nullableTrailerIsExactBindingAndValidTwoResourceWitness() {
        Context withoutTrailer = new Context(SCOPE, task, 0, 0, driver, 0, main, 0, null, null, VERSION, DIGEST);
        var approval = inTransaction(() -> service.issue(principal(admin), request(withoutTrailer, Duration.ofHours(1))));
        assertConsumeDenied(approval, context());
        UUID assignment = inTransaction(() -> writeSyntheticAssignment(approval, dispatcher));
        assertThat(jdbc.queryForObject("SELECT trailer_id FROM logistics.tms_assignment WHERE id=?", UUID.class, assignment)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=?", Long.class, assignment)).isEqualTo(2);
    }

    @Test
    void D04_IT21_driverCannotConsumeAndFreshConsumerRevocationIsRespected() {
        var approval = issue(Duration.ofHours(1));
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThatThrownBy(() -> service.consumeWithinTransaction(principal(driverAccount), approval.id(), context(), UUID.randomUUID()))
                    .isInstanceOf(RuntimeException.class);
            status.setRollbackOnly();
        });
        jdbc.update("UPDATE logistics.upms_account SET enabled=false WHERE id=?", dispatcher);
        assertConsumeDenied(approval, context());
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT22_hardQualificationIsRecheckedAtConsumption() {
        var approval = issue(Duration.ofHours(1));
        policy.assessment = new Assessment(Status.VERIFIED, Status.UNKNOWN, Status.VERIFIED, Set.of(RULE));
        assertConsumeDenied(approval, context());
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT23_resourceOccupationCannotBeBypassedByAnotherTaskApproval() {
        var approval = issue(Duration.ofHours(1));
        UUID otherTask = task();
        var c = new Context(SCOPE, otherTask, 0, 0, driver, 0, main, 0, trailer, 0L, VERSION, DIGEST);
        var other = inTransaction(() -> service.issue(principal(admin), request(c, Duration.ofHours(1))));
        consumeAndAssign(other, dispatcher);
        assertConsumeDenied(approval, context());
        assertIssueDenied();
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test
    void D04_IT24_unacceptedAndAdministrativelyUnavailableFactsNeverIssue() {
        jdbc.update("UPDATE logistics.order_core SET lifecycle_status='CANCELLED' WHERE id=(SELECT order_id FROM logistics.transport_task WHERE id=?)", task);
        assertIssueDenied();
        jdbc.update("UPDATE logistics.order_core SET lifecycle_status='OPEN' WHERE id=(SELECT order_id FROM logistics.transport_task WHERE id=?)", task);
        jdbc.update("UPDATE logistics.fms_driver SET duty_status='OFF_DUTY' WHERE id=?", driver);
        assertIssueDenied();
        jdbc.update("UPDATE logistics.fms_driver SET duty_status='ON_DUTY' WHERE id=?", driver);
        jdbc.update("UPDATE logistics.fms_vehicle SET administrative_status='MAINTENANCE' WHERE id=?", main);
        assertIssueDenied();
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT25_zeroOrChangedReasonAndSameMainTrailerCannotCreateApproval() {
        assertThatThrownBy(() -> inTransaction(() -> service.issue(principal(admin), new Issue(context(), Set.of(RULE), " ", Duration.ofHours(1)))))
                .isInstanceOf(RuntimeException.class);
        var same = new Context(SCOPE, task, 0, 0, driver, 0, main, 0, main, 0L, VERSION, DIGEST);
        assertThatThrownBy(() -> inTransaction(() -> service.issue(principal(admin), request(same, Duration.ofHours(1)))))
                .isInstanceOf(RuntimeException.class);
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT26_clockBeforeApprovalTimeRejectsFutureCredential() {
        var approval = issue(Duration.ofHours(1));
        clock.advance(Duration.ofNanos(-1000));
        assertConsumeDenied(approval, context());
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT27_realDefaultPolicyRejectsIssueAndConsumeEvenWithStoredSyntheticApproval() {
        var approval = issue(Duration.ofHours(1));
        var formal = service(ExceptionApprovalPolicy.unconfirmed());
        inTransaction(() -> {
            assertThatThrownBy(() -> formal.issue(principal(admin), request(context(), Duration.ofHours(1))))
                    .isInstanceOf(ExceptionApprovalService.Failure.class)
                    .hasMessage("POLICY_NOT_CONFIRMED");
            assertThatThrownBy(() -> formal.consumeWithinTransaction(principal(dispatcher), approval.id(), context(), UUID.randomUUID()))
                    .isInstanceOf(ExceptionApprovalService.Failure.class)
                    .hasMessage("POLICY_NOT_CONFIRMED");
            return null;
        });
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT28_databaseRejectsDirectOver24HourAndDuplicateRuleInserts() {
        var approval = issue(Duration.ofHours(1));
        for (String rules : List.of("'[\"SYNTHETIC_TEST_ONLY_INTERNAL_RULE\",\"SYNTHETIC_TEST_ONLY_INTERNAL_RULE\"]'::jsonb", "rules_json")) {
            String expiry = rules.equals("rules_json") ? "approved_at + interval '24 hours 1 microsecond'" : "expires_at";
            assertThatThrownBy(() -> jdbc.update("INSERT INTO logistics.tms_exception_approval (id,company_scope,task_id,expected_generation,"
                    + "source_order_version,driver_id,driver_version,main_vehicle_id,main_vehicle_version,trailer_id,trailer_version,"
                    + "policy_version,policy_digest,rules_json,reason,approver_id,approver_auth_version,designation_version,whitelist_version,approved_at,expires_at,payload_digest) "
                    + "SELECT ?,company_scope,task_id,expected_generation,source_order_version,driver_id,driver_version,main_vehicle_id,main_vehicle_version,"
                    + "trailer_id,trailer_version,policy_version,policy_digest," + rules + ",reason,approver_id,approver_auth_version,designation_version,"
                    + "whitelist_version,approved_at," + expiry + ",payload_digest FROM logistics.tms_exception_approval WHERE id=?", UUID.randomUUID(), approval.id()))
                    .isInstanceOf(RuntimeException.class);
        }
        assertThat(count("tms_exception_approval")).isEqualTo(1);
    }

    @Test
    void D04_IT29_deferredSealRejectsLateWitnessCorruptionAndRollsBackAllRows() {
        var approval = issue(Duration.ofHours(1));
        assertThatThrownBy(() -> inTransaction(() -> writeSyntheticAssignment(approval, dispatcher, false)))
                .isInstanceOf(RuntimeException.class).hasStackTraceContaining("same-transaction dispatch event");
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(count("tms_assignment")).isZero();
        assertThat(count("tms_resource_reservation")).isZero();
        assertThat(count("tms_dispatch_event")).isZero();
        consumeAndAssign(approval, dispatcher);
    }

    @Test
    void D04_IT30_expiryIsRecheckedAfterObservedPostgresResourceRowLockWait() throws Exception {
        var approval = issue(Duration.ofHours(1));
        var beforeDriverLock = new CountDownLatch(1);
        var workerPid = new AtomicInteger();
        var observed = org.mockito.Mockito.mock(DriverQueries.class, org.mockito.AdditionalAnswers.delegatesTo(drivers));
        org.mockito.Mockito.doAnswer(call -> {
            workerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            beforeDriverLock.countDown();
            return drivers.lockCurrentForDispatch(call.getArgument(0));
        }).when(observed).lockCurrentForDispatch(org.mockito.ArgumentMatchers.any(UUID.class));
        var waiting = new ExceptionApprovalService(jdbc, transactions, authorization, observed, vehicles, tasks, policy, clock, store);
        try (var connection = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var pool = Executors.newSingleThreadExecutor()) {
            connection.setAutoCommit(false);
            int blockerPid;
            try (var query = connection.createStatement(); var result = query.executeQuery("SELECT pg_backend_pid()")) {
                assertThat(result.next()).isTrue();
                blockerPid = result.getInt(1);
            }
            try (var lock = connection.prepareStatement("SELECT id FROM logistics.fms_driver WHERE id=? FOR UPDATE")) {
                lock.setObject(1, driver);
                assertThat(lock.executeQuery().next()).isTrue();
            }
            var result = pool.submit(() -> {
                assertThatThrownBy(() -> inTransaction(() -> waiting.consumeWithinTransaction(principal(dispatcher), approval.id(), context(), UUID.randomUUID())))
                        .isInstanceOf(ExceptionApprovalService.Failure.class).hasMessage("APPROVAL_EXPIRED");
            });
            try {
                assertThat(beforeDriverLock.await(10, TimeUnit.SECONDS)).isTrue();
                boolean lockWaitObserved = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    lockWaitObserved = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_stat_activity "
                            + "WHERE pid=? AND wait_event_type='Lock' AND ?=ANY(pg_blocking_pids(pid)))",
                            Boolean.class, workerPid.get(), blockerPid));
                    if (lockWaitObserved) break;
                    Thread.sleep(10);
                }
                assertThat(lockWaitObserved).as("PostgreSQL must report the worker actually blocked by the held driver row").isTrue();
                clock.advance(Duration.ofHours(1));
                connection.commit();
                result.get(20, TimeUnit.SECONDS);
                System.out.printf("SYNTHETIC_TEST_ONLY D04_IT30 workerPid=%d blockerPid=%d "
                        + "lockWaitObserved=true expiryRechecked=true%n", workerPid.get(), blockerPid);
            } finally {
                // Release the row before ExecutorService.close waits, including assertion failures.
                connection.rollback();
            }
        }
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT31_microsecondPrecisionNeverExtendsRequestedLifetime() {
        clock.advance(Duration.ofNanos(999));
        var approval = issue(Duration.ofHours(24));
        assertThat(approval.approvedAt()).isEqualTo(START);
        assertThat(approval.expiresAt()).isEqualTo(START.plus(Duration.ofHours(24)));
        assertThat(approval.expiresAt()).isBefore(clock.instant().plus(Duration.ofHours(24)));
    }

    @Test
    void D04_IT32_realUncompletedTaskDependencyCannotBeWaived() {
        UUID predecessor = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.transport_task(id,task_no,order_id,item_id,client_ref,input_position,task_kind,pickup_name,pickup_address,delivery_name,delivery_address,contact_present,required_task,created_at,updated_at,created_by,updated_by) "
                + "SELECT ?,?,order_id,item_id,'synthetic_predecessor',1,task_kind,pickup_name,pickup_address,delivery_name,delivery_address,false,true,created_at,updated_at,created_by,updated_by "
                + "FROM logistics.transport_task WHERE id=?", predecessor, "SYN-D04-" + predecessor, task);
        jdbc.update("INSERT INTO logistics.task_dependency(order_id,task_id,predecessor_task_id,input_position,created_at,updated_at,created_by,updated_by) "
                + "SELECT order_id,id,?,0,created_at,updated_at,created_by,updated_by FROM logistics.transport_task WHERE id=?", predecessor, task);
        assertIssueDenied();
        assertThat(count("tms_exception_approval")).isZero();
    }

    @Test
    void D04_IT33_eachDriverMainAndTrailerOccupationIndependentlyBlocksConsumption() {
        var original = issue(Duration.ofHours(1));
        UUID otherDriver = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_driver(id,driver_code,name,employment_status,duty_status,license_type_id,version,created_at,created_by,updated_at,updated_by) "
                + "VALUES (?,?,?,'ACTIVE','ON_DUTY',?,0,?,?,?,?)", otherDriver, "SYN-D04-" + otherDriver.toString().substring(0, 12),
                "SYNTHETIC_TEST_ONLY", licenseType, timestamp(START), admin, timestamp(START), admin);
        UUID otherMain = vehicle(mainType), otherTrailer = vehicle(trailerType);
        var borrowed = List.of(
                new Context(SCOPE, task(), 0, 0, driver, 0, otherMain, 0, otherTrailer, 0L, VERSION, DIGEST),
                new Context(SCOPE, task(), 0, 0, otherDriver, 0, main, 0, otherTrailer, 0L, VERSION, DIGEST),
                new Context(SCOPE, task(), 0, 0, otherDriver, 0, otherMain, 0, trailer, 0L, VERSION, DIGEST));
        var approvals = borrowed.stream().map(c -> inTransaction(() -> service.issue(principal(admin), request(c, Duration.ofHours(1))))).toList();
        consumeAndAssign(original, dispatcher);
        for (var approval : approvals) {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                assertThatThrownBy(() -> service.consumeWithinTransaction(principal(dispatcher), approval.id(), approval.context(), UUID.randomUUID()))
                        .isInstanceOf(ExceptionApprovalService.Failure.class).hasMessage("RESOURCE_OCCUPIED");
                status.setRollbackOnly();
            });
        }
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test
    void D04_IT34_directInsertedPayloadDigestTamperingCannotBeConsumed() {
        var original = issue(Duration.ofHours(1));
        UUID tampered = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.tms_exception_approval (id,company_scope,task_id,expected_generation,source_order_version,driver_id,driver_version,"
                + "main_vehicle_id,main_vehicle_version,trailer_id,trailer_version,policy_version,policy_digest,rules_json,reason,approver_id,approver_auth_version,"
                + "designation_version,whitelist_version,approved_at,expires_at,payload_digest) "
                + "SELECT ?,company_scope,task_id,expected_generation,source_order_version,driver_id,driver_version,main_vehicle_id,main_vehicle_version,trailer_id,"
                + "trailer_version,policy_version,policy_digest,rules_json,reason,approver_id,approver_auth_version,designation_version,whitelist_version,approved_at,"
                + "expires_at,? FROM logistics.tms_exception_approval WHERE id=?", tampered, "b".repeat(64), original.id());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThatThrownBy(() -> service.consumeWithinTransaction(principal(dispatcher), tampered, context(), UUID.randomUUID()))
                    .isInstanceOf(ExceptionApprovalService.Failure.class).hasMessage("APPROVAL_TAMPERED");
            status.setRollbackOnly();
        });
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test
    void D04_IT35_acceptedTomNulNfdDecimalAndOffsetSourceSurvivesAtomicConsumption() {
        String pickupName = "SYNTHETIC_e\u0301_PICKUP";
        String pickupAddress = "SYNTHETIC\u0000ADDRESS";
        String contactName = "SYNTHETIC_e\u0301\u0000CONTACT";
        String plannedStart = "2026-11-25T09:10:11.123400+05:45";
        String plannedEnd = "2026-11-25T10:10:11.123400+05:45";
        jdbc.update("UPDATE logistics.transport_task SET pickup_name=?,pickup_address=?,contact_present=true,contact_name=?,contact_phone=?,"
                + "planned_start_at=?,planned_start_wire=?,planned_end_at=?,planned_end_wire=? WHERE id=?",
                utf8(pickupName), utf8(pickupAddress), utf8(contactName), utf8("SYNTHETIC\u0000PHONE"),
                timestamp(java.time.OffsetDateTime.parse(plannedStart).toInstant()), plannedStart,
                timestamp(java.time.OffsetDateTime.parse(plannedEnd).toInstant()), plannedEnd, task);
        jdbc.update("UPDATE logistics.cargo_item SET gross_weight=10.2501,cbm=2.501 WHERE id="
                + "(SELECT item_id FROM logistics.transport_task WHERE id=?)", task);
        var expected = tasks.find(task).orElseThrow().source();
        assertThat(expected.pickupName()).isEqualTo(pickupName);
        assertThat(expected.pickupAddress()).isEqualTo(pickupAddress);
        assertThat(expected.siteContact().name()).isEqualTo(contactName);
        assertThat(expected.item().grossWeight()).isEqualTo("10.2501");
        assertThat(expected.item().cbm()).isEqualTo("2.501");
        assertThat(expected.plannedStartAt()).isEqualTo(plannedStart);
        assertThat(expected.plannedEndAt()).isEqualTo(plannedEnd);

        var approval = issue(Duration.ofHours(1));
        UUID assignment = consumeAndAssign(approval, dispatcher);

        assertThat(store.assignment(assignment, false).source()).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT source_snapshot::text FROM logistics.tms_assignment WHERE id=?",
                String.class, assignment)).contains("\\u0000");
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(count("tms_resource_reservation")).isEqualTo(3);
        assertThat(count("tms_dispatch_event")).isEqualTo(1);
    }

    @Test
    void D04_IT36_changedWholeSourceBytesCannotPassWithMatchingIdentityAndVersionFields() {
        var approval = issue(Duration.ofHours(1));
        assertThatThrownBy(() -> inTransaction(() -> writeSyntheticAssignment(approval, dispatcher, true, false)))
                .isInstanceOf(RuntimeException.class).hasStackTraceContaining("exact new same-transaction assignment");
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(count("tms_assignment")).isZero();
        assertThat(count("tms_resource_reservation")).isZero();
        assertThat(count("tms_dispatch_event")).isZero();
        assertThat(jdbc.queryForObject("SELECT generation FROM logistics.tms_task_dispatch WHERE task_id=?", Long.class, task)).isZero();
        consumeAndAssign(approval, dispatcher);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test
    void D04_IT37_newConsumptionWithoutTrustedSourceDigestIsRejectedBeforeItsWitness() {
        var approval = issue(Duration.ofHours(1));
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThatThrownBy(() -> jdbc.update("INSERT INTO logistics.tms_exception_approval_consumption "
                    + "(approval_id,assignment_id,actor_id,consumed_at) VALUES (?,?,?,?)",
                    approval.id(), UUID.randomUUID(), dispatcher, timestamp(clock.instant())))
                    .isInstanceOf(RuntimeException.class).hasStackTraceContaining("trusted source fingerprint");
            status.setRollbackOnly();
        });
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(count("tms_assignment")).isZero();
        consumeAndAssign(approval, dispatcher);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    private ExceptionApprovalService service(ExceptionApprovalPolicy p) {
        return new ExceptionApprovalService(jdbc, transactions, authorization, drivers, vehicles, tasks, p, clock, store);
    }
    private Context context() { return new Context(SCOPE, task, 0, 0, driver, 0, main, 0, trailer, 0L, VERSION, DIGEST); }
    private Issue request(Context context, Duration lifetime) { return new Issue(context, Set.of(RULE), "SYNTHETIC_TEST_ONLY_REASON", lifetime); }
    private Approval issue(Duration lifetime) { return inTransaction(() -> service.issue(principal(admin), request(context(), lifetime))); }
    private void assertIssueDenied() { assertThatThrownBy(() -> issue(Duration.ofHours(1))).isInstanceOf(ExceptionApprovalService.Failure.class); }
    private void assertConsumeDenied(Approval approval, Context c) {
        // Require an immediate authorization/domain denial. A deferred missing-witness failure
        // would otherwise let a wrongly accepted consume produce a false positive here.
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThatThrownBy(() -> service.consumeWithinTransaction(principal(dispatcher), approval.id(), c, UUID.randomUUID()))
                    .isInstanceOf(RuntimeException.class);
            status.setRollbackOnly();
        });
    }
    private <T> T inTransaction(Supplier<T> work) { return new TransactionTemplate(transactions).execute(status -> work.get()); }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM logistics." + table, Long.class); }
    private UUID consumeAndAssign(Approval approval, UUID actor) { return inTransaction(() -> writeSyntheticAssignment(approval, actor)); }

    /** Represents only the future caller's atomic witness contract; no formal dispatcher is installed. */
    private UUID writeSyntheticAssignment(Approval approval, UUID actor) {
        return writeSyntheticAssignment(approval, actor, true);
    }
    private UUID writeSyntheticAssignment(Approval approval, UUID actor, boolean matchingEventActor) {
        return writeSyntheticAssignment(approval, actor, matchingEventActor, true);
    }
    private UUID writeSyntheticAssignment(Approval approval, UUID actor, boolean matchingEventActor, boolean matchingSourceBytes) {
        var c = approval.context();
        UUID assignmentId = UUID.randomUUID();
        var consumed = service.consumeWithinTransaction(principal(actor), approval.id(), c, assignmentId);
        var anchor = store.anchor(c.taskId(), true);
        var d = drivers.lockCurrentForDispatch(c.driverId());
        var m = vehicles.lockCurrentForDispatch(c.mainVehicleId());
        var t = c.trailerId() == null ? null : vehicles.lockCurrentForDispatch(c.trailerId());
        var source = tasks.lockCurrentForDispatch(c.taskId());
        var snapshot = source.source();
        if (!matchingSourceBytes) snapshot = new TaskQueries.Source(snapshot.taskId(), snapshot.taskNo(), snapshot.orderId(),
                snapshot.orderNo(), snapshot.orderType(), snapshot.orderVersion(), snapshot.item(), snapshot.taskKind(),
                snapshot.pickupName(), snapshot.pickupAddress() + "_SYNTHETIC_CHANGED", snapshot.deliveryName(),
                snapshot.deliveryAddress(), snapshot.siteContact(), snapshot.plannedStartAt(), snapshot.plannedEndAt(), snapshot.requiredTask());
        store.createAssignment(assignmentId, anchor, anchor.generation() + 1,
                new TmsDtos.DriverSnapshot(d.id(), d.driverCode(), d.name(), d.version()),
                vehicleSnapshot(m), t == null ? null : vehicleSnapshot(t), snapshot, PolicyMode.SYNTHETIC_TEST_ONLY,
                actor, consumed.consumedAt(), "SYNTHETIC_TEST_ONLY_REASON", null);
        store.advance(anchor);
        var event = new TmsDtos.Event(UUID.randomUUID(), "ASSIGNED", assignmentId, null, anchor.generation(), anchor.generation() + 1,
                matchingEventActor ? actor : admin, consumed.consumedAt(), null);
        var result = new TmsDtos.CommandResult(c.taskId(), anchor.generation() + 1, store.assignment(assignmentId, event));
        store.event(c.taskId(), event, result);
        return assignmentId;
    }

    private static TmsDtos.VehicleSnapshot vehicleSnapshot(VehicleQueries.Snapshot value) {
        return new TmsDtos.VehicleSnapshot(value.id(), value.plateNo(), value.vehicleType(), value.vehicleTypeCode(), value.vehicleTypeLabel(), value.version());
    }
    private List<Context> mismatches(Context c) {
        var values = new ArrayList<Context>();
        values.add(new Context("OTHER_COMPANY", task, 0, 0, driver, 0, main, 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, UUID.randomUUID(), 0, 0, driver, 0, main, 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 1, 0, driver, 0, main, 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 1, driver, 0, main, 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, UUID.randomUUID(), 0, main, 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 1, main, 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, UUID.randomUUID(), 0, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, main, 1, trailer, 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, main, 0, UUID.randomUUID(), 0L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, main, 0, trailer, 1L, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, main, 0, null, null, VERSION, DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, main, 0, trailer, 0L, VERSION + "_CHANGED", DIGEST));
        values.add(new Context(SCOPE, task, 0, 0, driver, 0, main, 0, trailer, 0L, VERSION, "b".repeat(64)));
        return values;
    }
    private UUID account(String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.upms_account(id,username,display_name,role,enabled,must_change_password,password_hash,auth_version,version,created_at,updated_at) "
                + "VALUES (?,?,?, ?,true,false,?,0,0,?,?)", id, "syn-d04-" + id.toString().substring(0, 12), "SYNTHETIC_TEST_ONLY", role,
                "SYNTHETIC_TEST_ONLY_NON_LOGIN_PLACEHOLDER", timestamp(START), timestamp(START));
        return id;
    }
    private UUID dictionary(String categoryCode, String code) {
        UUID category = jdbc.queryForObject("SELECT id FROM logistics.adm_dict_category WHERE code=?", UUID.class, categoryCode);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.adm_dict_item(id,category_id,code,label,enabled,sort_order,read_only,version,created_at,updated_at) "
                + "VALUES (?,?,?,'SYNTHETIC_TEST_ONLY',true,1,false,0,?,?)", id, category, code, timestamp(START), timestamp(START));
        return id;
    }
    private UUID vehicle(UUID type) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_vehicle(id,plate_no,vehicle_type_id,capacity_ton,administrative_status,version,created_at,created_by,updated_at,updated_by) "
                + "VALUES (?,?,?,10,'AVAILABLE',0,?,?,?,?)", id, "SYN-D04-" + id.toString().substring(0, 12), type, timestamp(START), admin, timestamp(START), admin);
        return id;
    }
    private UUID task() {
        UUID customer = UUID.randomUUID(), order = UUID.randomUUID(), item = UUID.randomUUID(), id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.crm_customer(id,customer_code,name,enabled,version,created_at,updated_at,created_by,updated_by) VALUES (?,?,?,true,0,?,?,?,?)",
                customer, "SYN-D04-" + customer.toString().substring(0, 12).toUpperCase(), "SYNTHETIC_TEST_ONLY", timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.order_core(id,company_scope,order_no,lifecycle_status,created_at,updated_at,created_by,updated_by) VALUES (?,?,?,'OPEN',?,?,?,?)",
                order, SCOPE, "SYN-D04-" + order, timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.tom_order(order_id,order_type,customer_id,customer_name,acceptance_status,version,shipping_present,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,'LOCAL',?,?,'ACCEPTED',0,false,?,?,?,?)", order, customer, "SYNTHETIC_TEST_ONLY", timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.cargo_item(id,order_id,client_ref,input_position,sequence,item_kind,package_qty,gross_weight,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,'synthetic_item',0,1,'CARGO',1,1,?,?,?,?)", item, order, timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.transport_task(id,task_no,order_id,item_id,client_ref,input_position,task_kind,pickup_name,pickup_address,delivery_name,delivery_address,contact_present,required_task,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,?,?,'synthetic_task',0,?,?,?,?,?,false,true,?,?,?,?)", id, "SYN-D04-" + id, order, item,
                utf8("SYNTHETIC_TMS_IT_APPROVAL"), utf8("SYNTHETIC_PICKUP"), utf8("SYNTHETIC_ADDRESS"), utf8("SYNTHETIC_DELIVERY"), utf8("SYNTHETIC_ADDRESS"),
                timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.tms_task_dispatch(task_id,order_id,company_scope,order_no,task_no,source_order_version,generation) VALUES (?,?,?,?,?,0,0)",
                id, order, SCOPE, "SYN-D04-" + order, "SYN-D04-" + id);
        return id;
    }
    private SessionPrincipal principal(UUID id) { return new SessionPrincipal(id, 0, clock.instant(), clock.instant()); }
    private static Timestamp timestamp(Instant instant) { return Timestamp.from(instant); }
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
