package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.support.MutableTestClock;
import com.xksystem.logistics.support.SyntheticCompletionConfiguration;
import com.xksystem.logistics.support.SyntheticDispatchPolicyConfiguration;
import com.xksystem.logistics.support.SyntheticEvidenceConfiguration;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter.Facts;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter.History;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter.SyntheticAssessment;
import com.xksystem.logistics.tms.production.RecommendationEngine;
import com.xksystem.logistics.tms.production.RecommendationEngine.Qualification;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import com.xksystem.logistics.upms.security.UpmsSessions;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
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
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * IT01-IT15 are this round's engineering coverage, not a customer policy approval.
 * The reader is constructed manually, never registered or exposed as an endpoint.
 * Arrangement writes use only this class's disposable, DB-gated synthetic container.
 */
@Testcontainers
@SpringBootTest
@Import({RecommendationIntegrationIT.Configuration.class, SyntheticDispatchPolicyConfiguration.class,
        SyntheticEvidenceConfiguration.class, SyntheticCompletionConfiguration.class})
class RecommendationIntegrationIT {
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
        @Bean @Primary MutableTestClock recommendationClock() { return new MutableTestClock(); }
    }

    private static final Instant START = Instant.parse("2026-11-25T00:00:00Z");
    private static final Instant END = START.plusSeconds(86_400);
    private static final String SCOPE = "SINGLE_COMPANY";
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired DriverQueries drivers;
    @Autowired VehicleQueries vehicles;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MutableTestClock clock;
    @Autowired ApplicationContext context;
    @Autowired TmsService dispatch;
    @Autowired ExecutionService executions;
    @Autowired EvidenceService evidence;
    @Autowired CompletionService completions;
    private final JsonMapper json = JsonMapper.builder().build();
    private UUID actor;
    private UUID mainType;
    private UUID trailerType;
    private UUID licenseType;
    private Combination first;
    private Combination second;
    private int sequence;

    @BeforeEach
    void arrangeDisposableSyntheticDataOutsideRecommendationMeasurement() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("xk_logistics_e2e");
        var tables = jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' "
                + "AND tablename NOT IN ('flyway_schema_history','upms_lock','adm_dict_category','adm_dict_item') "
                + "ORDER BY tablename", String.class);
        for (String table : tables) assertThat(table).matches("[a-z_]+");
        jdbc.execute("TRUNCATE TABLE " + String.join(",", tables.stream().map(t -> "logistics." + t).toList()) + " CASCADE");
        jdbc.update("DELETE FROM logistics.adm_dict_item WHERE NOT read_only");
        jdbc.update("UPDATE logistics.adm_dict_category SET enabled=true");
        clock.reset();
        sequence = 0;
        actor = account("ADMIN");
        mainType = dictionary("VEHICLE_TYPE", "SYNTHETIC_TMS_IT_MAIN");
        trailerType = dictionary("VEHICLE_TYPE", "SYNTHETIC_TMS_IT_TRAILER");
        licenseType = dictionary("DRIVER_LICENSE_TYPE", "SYNTHETIC_RECOMMENDATION_LICENSE");
        first = combination();
        second = combination();
    }

    @Test
    void IT01_realReaderAdapterEngineOrdersSyntheticFixedPairCountAndOldestHistory() {
        Combination third = combination();
        Combination fourth = combination();
        history(first, START.plusSeconds(60), "REVOKED", SCOPE);
        history(second, START.plusSeconds(120), "REVOKED", SCOPE);
        history(third, START.plusSeconds(30), "REVOKED", SCOPE);
        history(third, START.plusSeconds(40), "SUPERSEDED", SCOPE);
        var input = combinations(third, second, fourth, first);
        var result = adapter().evaluateSynthetic(input, START, END, 3,
                f -> new SyntheticAssessment(Qualification.VERIFIED, f.driver().equals(third.driver())));
        assertThat(result.candidates()).extracting(RecommendationEngine.Candidate::driver)
                .containsExactly(third.driver(), fourth.driver(), first.driver());
        assertThat(result.truncated()).isTrue();
        var all = adapter().evaluateSynthetic(input, START, END, 100, verified(false));
        assertThat(all.candidates()).extracting(RecommendationEngine.Candidate::driver)
                .containsExactly(fourth.driver(), first.driver(), second.driver(), third.driver());
        assertThat(all.candidates()).extracting(RecommendationEngine.Candidate::dailyAssignments)
                .containsExactly(0, 1, 1, 2);
    }

    @Test
    void IT02_unknownRejectedAndAbsentAssessmentNeverGrantProductionRecommendations() {
        for (Qualification state : new Qualification[] {Qualification.UNKNOWN, Qualification.REJECTED, null}) {
            assertThat(adapter().evaluateSynthetic(combinations(first), START, END, 10,
                    f -> new SyntheticAssessment(state, true)).candidates()).isEmpty();
        }
        assertThat(adapter().evaluateSynthetic(combinations(first), START, END, 10, f -> null).candidates()).isEmpty();
        assertThat(adapter().productionApproved()).isFalse();
        assertThat(adapter().recommend(combinations(first), START, END, 10).candidates()).isEmpty();
        assertThat(context.getBeansOfType(RecommendationFactsReader.class)).isEmpty();
        assertThat(context.getBeansOfType(RecommendationDataAdapter.class)).isEmpty();
        assertThat(context.getBeansOfType(RecommendationEngine.class)).isEmpty();
    }

    @Test
    void IT03_realFmsDriverAdministrativeAndLicenseUnknownsFailClosed() {
        for (String employment : List.of("INACTIVE", "LEFT")) {
            jdbc.update("UPDATE logistics.fms_driver SET employment_status=? WHERE id=?", employment, first.driver());
            assertThat(inspect(first)).isEmpty();
        }
        jdbc.update("UPDATE logistics.fms_driver SET employment_status='ACTIVE',duty_status='OFF_DUTY' WHERE id=?", first.driver());
        assertThat(inspect(first)).isEmpty();
        jdbc.update("UPDATE logistics.fms_driver SET duty_status='ON_DUTY',license_type_id=NULL WHERE id=?", first.driver());
        assertThat(inspect(first)).isEmpty();
        jdbc.update("UPDATE logistics.fms_driver SET license_type_id=? WHERE id=?", licenseType, first.driver());
        jdbc.update("UPDATE logistics.adm_dict_item SET enabled=false WHERE id=?", licenseType);
        assertThat(inspect(first)).isEmpty();
        jdbc.update("UPDATE logistics.adm_dict_item SET enabled=true WHERE id=?", licenseType);
        jdbc.update("UPDATE logistics.adm_dict_category SET enabled=false WHERE code='DRIVER_LICENSE_TYPE'");
        assertThat(inspect(first)).isEmpty();
    }

    @Test
    void IT04_realFmsVehicleStatusAndDictionaryAvailabilityFailClosed() {
        for (UUID id : List.of(first.tractor(), first.trailer())) {
            for (String status : List.of("MAINTENANCE", "INACTIVE")) {
                jdbc.update("UPDATE logistics.fms_vehicle SET administrative_status=? WHERE id=?", status, id);
                assertThat(inspect(first)).isEmpty();
            }
            jdbc.update("UPDATE logistics.fms_vehicle SET administrative_status='AVAILABLE' WHERE id=?", id);
        }
        jdbc.update("UPDATE logistics.adm_dict_item SET enabled=false WHERE id=?", mainType);
        assertThat(inspect(first)).isEmpty();
        jdbc.update("UPDATE logistics.adm_dict_item SET enabled=true WHERE id=?", mainType);
        jdbc.update("UPDATE logistics.adm_dict_item SET enabled=false WHERE id=?", trailerType);
        assertThat(inspect(first)).isEmpty();
        jdbc.update("UPDATE logistics.adm_dict_item SET enabled=true WHERE id=?", trailerType);
        jdbc.update("UPDATE logistics.adm_dict_category SET enabled=false WHERE code='VEHICLE_TYPE'");
        assertThat(inspect(first)).isEmpty();
    }

    @Test
    void IT05_missingDriverTractorOrTrailerProducesNoCandidate() {
        var ids = first.ids();
        for (int position = 0; position < 3; position++) {
            var missing = new ArrayList<>(ids);
            missing.set(position, UUID.randomUUID());
            assertThat(adapter().inspect(List.of(missing), START, END)).isEmpty();
        }
        assertThat(inspect(first)).hasSize(1);
    }

    @Test
    void IT06_anyTypedLiveReservationBlocksAndRevocationReleaseRestoresAvailability() {
        UUID assignment = dispatch.write(principal(actor), task(SCOPE), bytes(fields("expectedGeneration", 0,
                "driverId", first.driver().toString(), "mainVehicleId", first.tractor().toString(),
                "trailerId", first.trailer().toString())), key(), TmsValidation.Action.ASSIGN).data().assignment().id();
        var heldDriver = new Combination(first.driver(), second.tractor(), second.trailer());
        var heldMain = new Combination(second.driver(), first.tractor(), second.trailer());
        var heldTrailer = new Combination(second.driver(), second.tractor(), first.trailer());
        for (Combination heldResource : List.of(heldDriver, heldMain, heldTrailer)) assertThat(inspect(heldResource)).isEmpty();
        assertThat(inspect(second)).hasSize(1);
        dispatch.write(principal(actor), assignment, bytes(fields("expectedGeneration", 1,
                "reason", "SYNTHETIC_TEST_ONLY_REVOKE")), key(), TmsValidation.Action.REVOKE);
        for (Combination released : List.of(first, heldDriver, heldMain, heldTrailer)) assertThat(inspect(released)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=? "
                + "AND released_at IS NOT NULL AND completion_id IS NULL", Long.class, assignment)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT status FROM logistics.tms_assignment WHERE id=?", String.class, assignment)).isEqualTo("REVOKED");
    }

    @Test
    void IT07_validV13CompletionWitnessReleasesOccupancyWithoutRewritingLegacyRelease() throws Exception {
        UUID driverAccount = account("DRIVER");
        jdbc.update("UPDATE logistics.fms_driver SET account_id=? WHERE id=?", driverAccount, first.driver());
        UUID task = task(SCOPE);
        var admin = principal(actor);
        UUID assignment = dispatch.write(admin, task, bytes(fields("expectedGeneration", 0,
                "driverId", first.driver().toString(), "mainVehicleId", first.tractor().toString(),
                "trailerId", first.trailer().toString())), key(), TmsValidation.Action.ASSIGN).data().assignment().id();
        assertThat(inspect(first)).isEmpty();
        var driver = principal(driverAccount);
        var session = new MockHttpSession();
        session.setAttribute(UpmsSessions.AUTH, driver);
        executions.depart(driver, assignment, bytes(fields("expectedVersion", 0)), key(), session);
        UUID departurePhoto = evidence.upload(driver, assignment, 1, "image/png", png(0xff223344), key(), session).data().id();
        evidence.progress(driver, assignment, bytes(fields("expectedVersion", 1, "targetPhase", "IN_PROGRESS",
                "evidenceIds", List.of(departurePhoto.toString()))), key(), session);
        UUID arrivalPhoto = evidence.upload(driver, assignment, 2, "image/png", png(0xff445566), key(), session).data().id();
        evidence.progress(driver, assignment, bytes(fields("expectedVersion", 2, "targetPhase", "AWAITING_COMPLETION",
                "evidenceIds", List.of(arrivalPhoto.toString()))), key(), session);
        var done = completions.complete(driver, assignment, bytes(fields("expectedVersion", 3,
                "evidenceIds", List.of(arrivalPhoto.toString()), "confirmSafeRelease", true)), key(), session).data();
        assertThat(done.completion().safeReleaseConfirmed()).isTrue();
        jdbc.queryForObject("SELECT logistics.validate_tms_completion(?) IS NULL", Boolean.class, done.completion().id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=? "
                + "AND completion_id=? AND released_at IS NULL AND release_reason IS NULL", Long.class,
                assignment, done.completion().id())).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_completion_confirmation", Long.class)).isZero();
        assertThat(inspect(first)).hasSize(1);
    }

    @Test
    void IT08_historyUsesExactCallerInstantsInclusiveStartExclusiveEndAtMicrosecondStorage() {
        history(first, START.minusNanos(1_000), "REVOKED", SCOPE);
        history(first, START, "REVOKED", SCOPE);
        history(first, END.minusNanos(1_000), "SUPERSEDED", SCOPE);
        history(first, END, "REVOKED", SCOPE);
        Facts exact = inspect(first).getFirst();
        assertThat(exact.history().count()).isEqualTo(2);
        assertThat(exact.history().last()).isEqualTo(END.minusNanos(1_000));
        Facts submicroStart = adapter().inspect(combinations(first), START.plusNanos(1), END).getFirst();
        assertThat(submicroStart.history().count()).isEqualTo(1);
        Facts submicroEnd = adapter().inspect(combinations(first), START.minusSeconds(1), START.plusNanos(1)).getFirst();
        assertThat(submicroEnd.history().count()).isEqualTo(2);
        assertThat(submicroEnd.history().last()).isEqualTo(START);
        Instant equivalent = OffsetDateTime.parse("2026-11-25T08:00:00+08:00").toInstant();
        assertThat(adapter().inspect(combinations(first), equivalent, END)).isEqualTo(inspect(first));
    }

    @Test
    void IT09_historyScopesCompanyAndDriverAndRetainsDiagnosticRevokedSupersededEvents() {
        history(first, START.plusSeconds(10), "REVOKED", SCOPE);
        history(first, START.plusSeconds(20), "SUPERSEDED", SCOPE);
        history(first, START.plusSeconds(30), "ASSIGNED", SCOPE);
        history(first, START.plusSeconds(40), "REVOKED", "SYNTHETIC_OTHER_COMPANY");
        history(second, START.plusSeconds(50), "REVOKED", SCOPE);
        var facts = inspect(first).getFirst();
        assertThat(facts.history().count()).isEqualTo(3);
        assertThat(facts.history().last()).isEqualTo(START.plusSeconds(30));
        assertThat(inspect(second).getFirst().history().count()).isEqualTo(1);
        // Diagnostic event count is not an approved workload/qualification policy.
        assertThat(adapter().recommend(combinations(first), START, END, 10).candidates()).isEmpty();
    }

    @Test
    void IT10_inputIdentityAndHistoryIntegrityBoundariesRejectWithoutInventingFacts() {
        assertThatThrownBy(() -> adapter().inspect(Collections.nCopies(101, first.ids()), START, END)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter().inspect(List.of(first.ids(), first.ids()), START, END)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter().inspect(List.of(List.of(first.driver(), first.tractor(), first.tractor())), START, END)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter().inspect(combinations(first), END, START)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter().evaluateSynthetic(combinations(first), START, END, 0, verified(false))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter().evaluateSynthetic(combinations(first), START, END, 101, verified(false))).isInstanceOf(IllegalArgumentException.class);
        var wrong = new RecommendationDataAdapter((d, m, t, s, e) -> java.util.Optional.of(
                new Facts(second.driver(), m, t, true, false, new History(0, null))));
        assertThatThrownBy(() -> wrong.inspect(combinations(first), START, END)).isInstanceOf(IllegalStateException.class);
        for (History malformed : List.of(new History(-1, null), new History((long) Integer.MAX_VALUE + 1, START),
                new History(1, END), new History(1, null), new History(1, START.minusSeconds(1)), new History(0, START))) {
            var stub = new RecommendationDataAdapter((d, m, t, s, e) -> java.util.Optional.of(new Facts(d, m, t, true, false, malformed)));
            assertThat(stub.evaluateSynthetic(combinations(first), START, END, 10, verified(false)).candidates()).isEmpty();
        }
        assertThatThrownBy(() -> reader(drivers).read(first.driver(), first.tractor(), first.trailer(), START, END))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new RecommendationFactsReader(drivers, vehicles, jdbc, new DataSourceTransactionManager(dataSource)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void IT11_actualPostgresTransactionIsReadOnlyRepeatableReadAndRejectsCallbackWrites() {
        var result = adapter().evaluateSynthetic(combinations(first), START, END, 10, facts -> {
            assertSnapshot();
            assertThat(drivers.findCurrent(first.driver())).isPresent();
            assertThat(vehicles.findCurrent(first.tractor())).isPresent();
            return new SyntheticAssessment(Qualification.VERIFIED, false);
        });
        assertThat(result.candidates()).hasSize(1);
        var before = allTableDigests();
        assertThatThrownBy(() -> adapter().evaluateSynthetic(combinations(first), START, END, 10, facts -> {
            jdbc.update("INSERT INTO logistics.upms_audit(id,actor,action,reason,occurred_at) VALUES (?,?,?,?,?)",
                    UUID.randomUUID(), "SYNTHETIC_TEST_ONLY", "FORBIDDEN_WRITE_PROBE", "READONLY_PROBE", timestamp(START));
            return new SyntheticAssessment(Qualification.VERIFIED, false);
        })).isInstanceOf(DataAccessException.class).hasMessageContaining("read-only");
        assertThat(allTableDigests()).isEqualTo(before);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }

    @Test
    void IT12_concurrentCommittedMasterChangeCannotMixDriverAndVehicleInstants() {
        AtomicBoolean once = new AtomicBoolean();
        DriverQueries observed = observedDrivers(id -> {
            if (once.compareAndSet(false, true)) concurrentWrite(() -> jdbc.update(
                    "UPDATE logistics.fms_vehicle SET administrative_status='MAINTENANCE' WHERE id=?", first.tractor()));
        });
        var result = new RecommendationDataAdapter(reader(observed)).inspect(combinations(first), START, END);
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().administrativelyAvailable()).isTrue();
        assertThat(once).isTrue();
        assertThat(inspect(first)).isEmpty();
    }

    @Test
    void IT13_oneSnapshotCoversEveryCandidateHistoryAndReservationReadInTheBatch() {
        AtomicBoolean once = new AtomicBoolean();
        DriverQueries observed = observedDrivers(id -> {
            if (once.compareAndSet(false, true)) concurrentWrite(() -> {
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    UUID assignment = history(second, START.plusSeconds(10), "ASSIGNED", SCOPE);
                    reserve(assignment, second, "TRAILER");
                    jdbc.update("UPDATE logistics.fms_vehicle SET administrative_status='MAINTENANCE' WHERE id=?", second.tractor());
                });
            });
        });
        var facts = new RecommendationDataAdapter(reader(observed)).inspect(combinations(first, second), START, END);
        assertThat(facts).hasSize(2);
        assertThat(facts).allSatisfy(f -> {
            assertThat(f.administrativelyAvailable()).isTrue();
            assertThat(f.occupied()).isFalse();
            assertThat(f.history().count()).isZero();
        });
        assertThat(inspect(second)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_assignment WHERE driver_id=?", Long.class, second.driver())).isEqualTo(1);
    }

    @Test
    void IT14_readWriteAmbientTransactionIsSuspendedAndRestoredInsteadOfDowngradingSnapshot() {
        var outer = new TransactionTemplate(transactions);
        outer.executeWithoutResult(status -> {
            jdbc.update("UPDATE logistics.fms_vehicle SET administrative_status='MAINTENANCE' WHERE id=?", first.tractor());
            assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("off");
            assertThat(adapter().inspect(combinations(first), START, END)).hasSize(1);
            assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("off");
            assertThat(jdbc.queryForObject("SELECT administrative_status FROM logistics.fms_vehicle WHERE id=?", String.class,
                    first.tractor())).isEqualTo("MAINTENANCE");
            status.setRollbackOnly();
        });
        assertThat(inspect(first)).hasSize(1);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        var owned = reader(drivers);
        owned.inSnapshot(() -> {
            var foreign = new TransactionTemplate(transactions);
            foreign.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            foreign.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            foreign.setReadOnly(true);
            foreign.executeWithoutResult(status -> {
                jdbc.execute("SET TRANSACTION READ ONLY");
                assertSnapshot(); // Matching flags still do not prove this is the owned snapshot.
                assertThatThrownBy(() -> owned.read(first.driver(), first.tractor(), first.trailer(), START, END))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> new RecommendationDataAdapter(owned).inspect(combinations(first), START, END))
                        .isInstanceOf(IllegalStateException.class);
            });
            assertThat(owned.read(first.driver(), first.tractor(), first.trailer(), START, END)).isPresent();
            return null;
        });
    }

    @Test
    void IT15_allDatabaseTablesAndAuditReservationRowsRemainUnchangedByRecommendationWindow() {
        history(first, START.plusSeconds(10), "REVOKED", SCOPE); // Arrangement ends here.
        Map<String, TableDigest> before = allTableDigests();
        AtomicInteger snapshotsMeasured = new AtomicInteger();
        AtomicLong tupleWritesMeasured = new AtomicLong();
        var owned = reader(drivers);
        var measured = new RecommendationDataAdapter(owned);
        owned.inSnapshot(() -> {
            assertSnapshot();
            // Measure the full read/assembly/core window against its own baseline.
            // A raw counter value can include prior connection/setup accounting;
            // it must not be relabelled as writes performed by a recommendation.
            int backendBefore = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            Map<String, TupleWrites> relationWritesBefore = transactionTupleWriteVector();
            assertThat(relationWritesBefore.keySet()).containsExactlyInAnyOrderElementsOf(before.keySet());
            long writesBefore = relationWritesBefore.values().stream().mapToLong(TupleWrites::total).sum();
            for (int i = 0; i < 5; i++) {
                var result = measured.evaluateSynthetic(combinations(first, second), START, END, 10, facts -> {
                    assertSnapshot();
                    snapshotsMeasured.incrementAndGet();
                    return new SyntheticAssessment(Qualification.VERIFIED, false);
                });
                assertThat(result.candidates()).hasSize(2);
                assertThat(measured.recommend(combinations(first, second), START, END, 10).candidates()).isEmpty();
            }
            int backendAfter = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            Map<String, TupleWrites> relationWritesAfter = transactionTupleWriteVector();
            assertThat(backendAfter).isEqualTo(backendBefore);
            assertThat(relationWritesAfter).isEqualTo(relationWritesBefore);
            long writesAfter = relationWritesAfter.values().stream().mapToLong(TupleWrites::total).sum();
            long delta = writesAfter - writesBefore;
            assertThat(delta).isZero();
            tupleWritesMeasured.set(delta);
            relationWritesBefore.forEach((table, counts) -> {
                TupleWrites observed = relationWritesAfter.get(table);
                System.out.printf("SYNTHETIC_TEST_ONLY IT15 transactionCounterTable=%s "
                        + "beforeInsert=%d afterInsert=%d beforeUpdate=%d afterUpdate=%d beforeDelete=%d afterDelete=%d "
                        + "insertDelta=%d updateDelta=%d deleteDelta=%d%n", table,
                        counts.inserted(), observed.inserted(), counts.updated(), observed.updated(), counts.deleted(), observed.deleted(),
                        observed.inserted() - counts.inserted(), observed.updated() - counts.updated(), observed.deleted() - counts.deleted());
            });
            System.out.printf("SYNTHETIC_TEST_ONLY IT15 transactionTupleWritesBefore=%d "
                    + "transactionTupleWritesAfter=%d delta=%d backendPidBefore=%d backendPidAfter=%d "
                    + "counterRelations=%d sameOwnedReadOnlySnapshot=true%n",
                    writesBefore, writesAfter, delta, backendBefore, backendAfter, relationWritesBefore.size());
            return null;
        });
        Map<String, TableDigest> after = allTableDigests();
        assertThat(after).isEqualTo(before);
        assertThat(before).containsKeys("upms_audit", "adm_change_log", "tms_resource_reservation", "flyway_schema_history");
        assertThat(before).isNotEmpty(); // Enumerate the actual schema, never silently omit an added table.
        assertThat(snapshotsMeasured.get()).isEqualTo(10);
        before.forEach((table, digest) -> System.out.printf("SYNTHETIC_TEST_ONLY IT15 table=%s beforeRows=%d afterRows=%d "
                + "beforeSHA256=%s afterSHA256=%s%n", table, digest.count(), after.get(table).count(),
                digest.digest(), after.get(table).digest()));
        System.out.printf("SYNTHETIC_TEST_ONLY IT15 PostgreSQL=%s tables=%d stableTableDigests=%d "
                + "measuredCandidateReads=%d transactionTupleWrites=%d setupOutsideMeasurement=true%n",
                jdbc.queryForObject("SHOW server_version", String.class), before.size(), after.size(), snapshotsMeasured.get(),
                tupleWritesMeasured.get());
    }

    private RecommendationFactsReader reader(DriverQueries source) {
        return new RecommendationFactsReader(source, vehicles, jdbc, transactions);
    }

    private RecommendationDataAdapter adapter() { return new RecommendationDataAdapter(reader(drivers)); }
    private List<Facts> inspect(Combination combination) { return adapter().inspect(combinations(combination), START, END); }
    private Function<Facts, SyntheticAssessment> verified(boolean fixedPair) {
        return facts -> new SyntheticAssessment(Qualification.VERIFIED, fixedPair);
    }

    private void assertSnapshot() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
        assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
        assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
    }

    private record TupleWrites(long inserted, long updated, long deleted) {
        long total() { return inserted + updated + deleted; }
    }

    private Map<String, TupleWrites> transactionTupleWriteVector() {
        var result = new LinkedHashMap<String, TupleWrites>();
        jdbc.query("SELECT relname,n_tup_ins,n_tup_upd,n_tup_del FROM pg_stat_xact_user_tables "
                + "WHERE schemaname='logistics' ORDER BY relname", row -> {
                    result.put(row.getString(1), new TupleWrites(row.getLong(2), row.getLong(3), row.getLong(4)));
                });
        return result;
    }

    private DriverQueries observedDrivers(java.util.function.Consumer<UUID> afterRealDriverRead) {
        var observed = mock(DriverQueries.class);
        doAnswer(call -> {
            UUID id = call.getArgument(0);
            var current = drivers.findCurrent(id); // Actual proxied FMS/JPA and ADM reads establish the snapshot.
            assertSnapshot();
            afterRealDriverRead.accept(id);
            return current;
        }).when(observed).findCurrent(any(UUID.class));
        return observed;
    }

    private void concurrentWrite(Runnable writer) {
        try (var pool = Executors.newSingleThreadExecutor()) {
            pool.submit(writer).get(10, TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new AssertionError("Independent synthetic writer did not commit", error);
        }
    }

    private record Combination(UUID driver, UUID tractor, UUID trailer) {
        List<UUID> ids() { return List.of(driver, tractor, trailer); }
    }

    private List<List<UUID>> combinations(Combination... values) {
        return java.util.Arrays.stream(values).map(Combination::ids).toList();
    }

    private Combination combination() {
        UUID driver = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_driver(id,driver_code,name,employment_status,duty_status,license_type_id,"
                + "version,created_at,created_by,updated_at,updated_by) VALUES (?,?,?,'ACTIVE','ON_DUTY',?,0,?,?,?,?)",
                driver, "SYNTHETIC_TMS_IT_D" + ++sequence, "SYNTHETIC_TEST_ONLY", licenseType,
                timestamp(START), actor, timestamp(START), actor);
        return new Combination(driver, vehicle(mainType), vehicle(trailerType));
    }

    private UUID vehicle(UUID type) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_vehicle(id,plate_no,vehicle_type_id,capacity_ton,administrative_status,"
                + "version,created_at,created_by,updated_at,updated_by) VALUES (?,?,?,10,'AVAILABLE',0,?,?,?,?)",
                id, "SYN-R-" + id.toString().substring(0, 12), type, timestamp(START), actor, timestamp(START), actor);
        return id;
    }

    private UUID dictionary(String categoryCode, String code) {
        UUID category = jdbc.queryForObject("SELECT id FROM logistics.adm_dict_category WHERE code=?", UUID.class, categoryCode);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.adm_dict_item(id,category_id,code,label,enabled,sort_order,read_only,version,created_at,updated_at) "
                + "VALUES (?,?,?,'SYNTHETIC_TEST_ONLY',true,1,false,0,?,?)", id, category, code, timestamp(START), timestamp(START));
        return id;
    }

    private UUID account(String role) {
        UUID id = UUID.randomUUID();
        // Not a login credential: these tests invoke authenticated service boundaries directly.
        jdbc.update("INSERT INTO logistics.upms_account(id,username,display_name,role,enabled,must_change_password,"
                + "password_hash,auth_version,version,created_at,updated_at) VALUES (?,?,?, ?,true,false,?,0,0,?,?)",
                id, "syn-r-" + id.toString().substring(0, 12), "SYNTHETIC_TEST_ONLY", role,
                "SYNTHETIC_TEST_ONLY_NON_LOGIN_PLACEHOLDER", timestamp(START), timestamp(START));
        return id;
    }

    private UUID task(String scope) {
        UUID customer = UUID.randomUUID(), order = UUID.randomUUID(), item = UUID.randomUUID(), task = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.crm_customer(id,customer_code,name,enabled,version,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,?,true,0,?,?,?,?)", customer, "SYN-R-" + customer.toString().substring(0, 12).toUpperCase(),
                "SYNTHETIC_TEST_ONLY", timestamp(START), timestamp(START), actor, actor);
        jdbc.update("INSERT INTO logistics.order_core(id,company_scope,order_no,lifecycle_status,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,?,'OPEN',?,?,?,?)", order, scope, "SYN-R-" + order, timestamp(START), timestamp(START), actor, actor);
        jdbc.update("INSERT INTO logistics.tom_order(order_id,order_type,customer_id,customer_name,acceptance_status,version,shipping_present,"
                + "created_at,updated_at,created_by,updated_by) VALUES (?,'LOCAL',?,?,'ACCEPTED',0,false,?,?,?,?)",
                order, customer, "SYNTHETIC_TEST_ONLY", timestamp(START), timestamp(START), actor, actor);
        jdbc.update("INSERT INTO logistics.cargo_item(id,order_id,client_ref,input_position,sequence,item_kind,package_qty,gross_weight,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,'synthetic_item',0,1,'CARGO',1,1,?,?,?,?)", item, order, timestamp(START), timestamp(START), actor, actor);
        jdbc.update("INSERT INTO logistics.transport_task(id,task_no,order_id,item_id,client_ref,input_position,task_kind,pickup_name,pickup_address,"
                + "delivery_name,delivery_address,contact_present,required_task,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,?,?,'synthetic_task',0,?,?,?,?,?,false,true,?,?,?,?)",
                task, "SYN-R-" + task, order, item, utf8("SYNTHETIC_TMS_IT_RECOMMENDATION"), utf8("SYNTHETIC_PICKUP"),
                utf8("SYNTHETIC_ADDRESS"), utf8("SYNTHETIC_DELIVERY"), utf8("SYNTHETIC_ADDRESS"), timestamp(START), timestamp(START), actor, actor);
        jdbc.update("INSERT INTO logistics.tms_task_dispatch(task_id,order_id,company_scope,order_no,task_no,source_order_version,generation) "
                + "VALUES (?,?,?,?,?,0,0)", task, order, scope, "SYN-R-" + order, "SYN-R-" + task);
        return task;
    }

    private UUID history(Combination combination, Instant at, String status, String scope) {
        UUID task = task(scope);
        UUID order = jdbc.queryForObject("SELECT order_id FROM logistics.tms_task_dispatch WHERE task_id=?", UUID.class, task);
        UUID id = UUID.randomUUID();
        boolean ended = !status.equals("ASSIGNED");
        jdbc.update("INSERT INTO logistics.tms_assignment(id,task_id,order_id,status,version,assigned_generation,ended_generation,"
                + "driver_id,main_vehicle_id,trailer_id,driver_snapshot,main_vehicle_snapshot,trailer_snapshot,source_snapshot,"
                + "policy_mode,assigned_by,assigned_at,ended_by,ended_at,end_reason) "
                + "VALUES (?,?,?,?,?,1,?,?,?,?,'{}'::json,'{}'::json,'{}'::json,'{}'::json,'SYNTHETIC_TEST_ONLY',?,?,?,?,?)",
                id, task, order, status, ended ? 1 : 0, ended ? 2L : null, combination.driver(), combination.tractor(), combination.trailer(),
                actor, timestamp(at), ended ? actor : null, ended ? timestamp(at.plusSeconds(1)) : null, ended ? "SYNTHETIC_TEST_ONLY" : null);
        return id;
    }

    private UUID reserve(UUID assignment, Combination combination, String position) {
        UUID id = UUID.randomUUID();
        UUID driver = position.equals("DRIVER") ? combination.driver() : null;
        UUID vehicle = position.equals("MAIN") ? combination.tractor() : position.equals("TRAILER") ? combination.trailer() : null;
        jdbc.update("INSERT INTO logistics.tms_resource_reservation(id,assignment_id,driver_id,vehicle_id,position,acquired_at) VALUES (?,?,?,?,?,?)",
                id, assignment, driver, vehicle, position, timestamp(START));
        return id;
    }

    private record TableDigest(long count, String digest) {}
    private Map<String, TableDigest> allTableDigests() {
        var result = new LinkedHashMap<String, TableDigest>();
        for (String table : jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' ORDER BY tablename", String.class)) {
            assertThat(table).matches("[a-z_]+");
            result.put(table, jdbc.queryForObject("SELECT count(*),encode(sha256(convert_to(coalesce(string_agg(payload,E'\\n' ORDER BY payload),''),'UTF8')),'hex') "
                    + "FROM (SELECT row_to_json(t)::text AS payload FROM logistics." + table + " t) rows",
                    (row, index) -> new TableDigest(row.getLong(1), row.getString(2))));
        }
        return result;
    }

    private SessionPrincipal principal(UUID account) { return new SessionPrincipal(account, 0, clock.instant(), clock.instant()); }
    private static Timestamp timestamp(Instant value) { return Timestamp.from(value); }
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private String key() { return UUID.randomUUID().toString(); }
    private byte[] bytes(Object value) { return json.writeValueAsBytes(value); }
    private static Map<String, Object> fields(Object... values) {
        var result = new LinkedHashMap<String, Object>();
        for (int index = 0; index < values.length; index += 2) result.put((String) values[index], values[index + 1]);
        return result;
    }
    private static byte[] png(int argb) throws Exception {
        var image = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, argb);
        try (var output = new ByteArrayOutputStream()) {
            assertThat(javax.imageio.ImageIO.write(image, "png", output)).isTrue();
            return output.toByteArray();
        }
    }
}
