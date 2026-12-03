package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.support.MutableTestClock;
import com.xksystem.logistics.tms.DispatchEligibilityPolicy;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.ResourcePosition;
import com.xksystem.logistics.tms.TmsDtos;
import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.Assessment;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.RuleClass;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.Status;
import com.xksystem.logistics.tms.production.ExceptionApprovals.Approval;
import com.xksystem.logistics.tms.production.ExceptionApprovals.Context;
import com.xksystem.logistics.tms.production.ExceptionApprovals.Issue;
import com.xksystem.logistics.tms.production.ProductionDispatchRules;
import com.xksystem.logistics.tms.production.ProductionDispatches.Action;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter;
import com.xksystem.logistics.tms.production.RecommendationEngine;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import com.xksystem.logistics.upms.security.UpmsSessions;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * D05 transaction engineering only. Every positive provider is constructed by this test,
 * queries the actual isolated database on every use, and is absent from normal beans/JAR.
 * Credentials and legacy receipts used by end-to-end cases are issued by real services.
 */
@Testcontainers
@SpringBootTest
@Import(ProductionDispatchIT.Configuration.class)
class ProductionDispatchIT {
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
        @Bean @Primary MutableTestClock productionDispatchClock() { return new MutableTestClock(); }
    }

    private static final Instant START = Instant.parse("2026-11-25T00:00:00Z");
    private static final String SCOPE = "SINGLE_COMPANY";
    private static final String VERSION = "SYNTHETIC_TEST_ONLY_D05_V1";
    private static final String DIGEST = "d".repeat(64);
    private static final String RULE = "SYNTHETIC_TEST_ONLY_INTERNAL_RULE";
    private static final String REASON = "SYNTHETIC_TEST_ONLY_REASON";
    private static final String COMMAND = "tms_production_dispatch_command";
    private static final String BINDING = "tms_reassignment_approval_binding";
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactions;
    @Autowired UpmsAuthorization authorization;
    @Autowired DriverQueries drivers;
    @Autowired VehicleQueries vehicles;
    @Autowired TaskQueries tasks;
    @Autowired TmsStore store;
    @Autowired ExecutionStore execution;
    @Autowired MutableTestClock clock;
    @Autowired JsonMapper json;
    @Autowired ApplicationContext application;
    private UUID admin;
    private UUID dispatcher;
    private UUID driverAccount;
    private UUID mainType;
    private UUID trailerType;
    private UUID licenseType;
    private UUID task;
    private Selection first;
    private Selection second;
    private FixturePolicies policies;
    private ExceptionApprovalService approvals;
    private ProductionDispatchService service;
    private int sequence;

    record Selection(UUID driver, UUID main, UUID trailer) {}

    final class FixturePolicies {
        Assessment assessment = verified(Set.of());
        ProductionDispatchRules.Snapshot dispatchSnapshot = new ProductionDispatchRules.Snapshot(true, VERSION, DIGEST);
        ExceptionApprovalPolicy.Snapshot approvalSnapshot;
        FixturePolicies() {
            gate();
            approvalSnapshot = new ExceptionApprovalPolicy.Snapshot(true, VERSION, DIGEST,
                    "SYNTHETIC_TEST_ONLY_DESIGNATION", "SYNTHETIC_TEST_ONLY_WHITELIST", Set.of(admin), Map.of(RULE, RuleClass.INTERNAL));
        }
        final ProductionDispatchRules rules = new ProductionDispatchRules() {
            @Override public Snapshot snapshot() { gate(); return dispatchSnapshot; }
            @Override public Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
                    VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) { gate(); return assessment; }
        };
        final ExceptionApprovalPolicy approvalPolicy = new ExceptionApprovalPolicy() {
            @Override public Snapshot snapshot() { gate(); return approvalSnapshot; }
            @Override public Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
                    VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) { gate(); return assessment; }
        };
    }

    @BeforeEach
    void arrangeOnlyDisposableSyntheticFactsOutsideMeasuredOperations() {
        gate();
        var tables = jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' "
                + "AND tablename NOT IN ('flyway_schema_history','upms_lock','adm_dict_category','adm_dict_item') ORDER BY tablename", String.class);
        tables.forEach(table -> assertThat(table).matches("[a-z_]+"));
        jdbc.execute("TRUNCATE TABLE " + String.join(",", tables.stream().map(t -> "logistics." + t).toList()) + " CASCADE");
        jdbc.update("DELETE FROM logistics.adm_dict_item WHERE NOT read_only");
        jdbc.update("UPDATE logistics.adm_dict_category SET enabled=true");
        clock.reset();
        sequence = 0;
        admin = account("ADMIN");
        dispatcher = account("DISPATCHER");
        driverAccount = account("DRIVER");
        mainType = dictionary("VEHICLE_TYPE", "SYNTHETIC_TMS_IT_MAIN");
        trailerType = dictionary("VEHICLE_TYPE", "SYNTHETIC_TMS_IT_TRAILER");
        licenseType = dictionary("DRIVER_LICENSE_TYPE", "SYNTHETIC_TEST_ONLY_D05_LICENSE");
        first = selection();
        second = selection();
        task = task();
        policies = new FixturePolicies();
        approvals = approvalService(policies.approvalPolicy, clock, store);
        service = service(policies.rules, approvals, clock, store);
    }

    @Test void D05_IT01_ordinaryContextHasNoWriterOrAllowProvidersAndDefaultDenies() {
        assertThat(transactions).isInstanceOf(JpaTransactionManager.class);
        assertThat(application.getBeansOfType(ProductionDispatchService.class)).isEmpty();
        assertThat(application.getBeansOfType(ExceptionApprovalService.class)).isEmpty();
        assertThat(application.getBeansOfType(ProductionDispatchRules.class)).isEmpty();
        assertThat(application.getBeansOfType(FixturePolicies.class)).isEmpty();
        var denied = service(ProductionDispatchRules.unconfirmed(), approvals, clock, store);
        assertDenied(() -> denied.write(principal(dispatcher), task, assign(0, first, null), key(), Action.ASSIGN), "POLICY_NOT_CONFIRMED");
        assertDenied(() -> service.write(principal(driverAccount), task, assign(0, first, null), key(), Action.ASSIGN), "E0403");
    }

    @Test void D05_IT02_manualConfirmationCommitsExactlyThreeTypedResourcesAndOneGeneration() {
        var written = assign(task, first);
        var result = written.data();
        assertThat(written.replayed()).isFalse();
        assertThat(result.generation()).isEqualTo(1);
        assertThat(result.assignment().policyMode()).isEqualTo(PolicyMode.SYNTHETIC_TEST_ONLY);
        assertThat(result.assignment().version()).isZero();
        assertThat(result.assignment().driver().id()).isEqualTo(first.driver());
        assertThat(result.assignment().mainVehicle().id()).isEqualTo(first.main());
        assertThat(result.assignment().trailer().id()).isEqualTo(first.trailer());
        assertThat(result.assignment().reservations()).hasSize(3).allSatisfy(r -> assertThat(r.releasedAt()).isNull());
        assertThat(result.assignment().events()).hasSize(1);
        assertThat(count(COMMAND)).isEqualTo(1);
        assertThat(count("tms_dispatch_event")).isEqualTo(1);
        assertThat(count("tms_exception_approval_consumption")).isZero();
        assertThat(generation(task)).isEqualTo(1);
        assertThat(written.originalJson()).isEqualTo(jdbc.queryForObject("SELECT original_data::text FROM logistics." + COMMAND, String.class));
    }

    @Test void D05_IT03_nullableTrailerCommitsTwoReservationsWithoutInventedMandatoryTrailer() {
        var written = assign(task, new Selection(first.driver(), first.main(), null));
        assertThat(written.data().assignment().trailer()).isNull();
        assertThat(written.data().assignment().reservations()).hasSize(2);
        assertThat(count("tms_resource_reservation")).isEqualTo(2);
    }

    @Test void D05_IT04_realReaderAdapterEngineRunsSeparateReadOnlyZeroWriteWindow() {
        var reader = new RecommendationFactsReader(drivers, vehicles, jdbc, transactions);
        var checks = new AtomicInteger();
        RecommendationDataAdapter.Reader measured = new RecommendationDataAdapter.Reader() {
            @Override public java.util.Optional<RecommendationDataAdapter.Facts> read(UUID d, UUID m, UUID t, Instant start, Instant end) {
                return reader.read(d, m, t, start, end);
            }
            @Override public <T> T inSnapshot(Supplier<T> work) {
                return reader.inSnapshot(() -> {
                    var before = transactionTupleWrites();
                    int pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
                    assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
                    T result = work.get();
                    assertThat(transactionTupleWrites()).isEqualTo(before);
                    assertThat(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(pid);
                    checks.incrementAndGet();
                    System.out.printf("SYNTHETIC_TEST_ONLY D05_IT04 backendPid=%d relationCount=%d tupleWriteDelta=0%n", pid, before.size());
                    return result;
                });
            }
        };
        var adapter = new RecommendationDataAdapter(measured);
        var before = mutationCounts();
        var result = adapter.evaluateSynthetic(combinations(first), START, START.plusSeconds(86400), 10,
                f -> { gate(); return new RecommendationDataAdapter.SyntheticAssessment(RecommendationEngine.Qualification.VERIFIED, false); });
        assertThat(result.candidates()).hasSize(1);
        assertThat(adapter.recommend(combinations(first), START, START.plusSeconds(86400), 10).candidates()).isEmpty();
        assertThat(service.recommendations(principal(dispatcher), combinations(first), START, START.plusSeconds(86400), 10).candidates()).isEmpty();
        assertThat(checks.get()).isEqualTo(2);
        assertThat(mutationCounts()).isEqualTo(before);
        assertThat(generation(task)).isZero();
    }

    @Test void D05_IT05_previousRecommendationCannotAuthorizeStaleQualificationAtConfirmation() {
        var adapter = new RecommendationDataAdapter(new RecommendationFactsReader(drivers, vehicles, jdbc, transactions));
        assertThat(adapter.evaluateSynthetic(combinations(first), START, START.plusSeconds(86400), 10,
                f -> { gate(); return new RecommendationDataAdapter.SyntheticAssessment(RecommendationEngine.Qualification.VERIFIED, false); }).candidates()).hasSize(1);
        policies.assessment = new Assessment(Status.VERIFIED, Status.VERIFIED, Status.UNKNOWN, Set.of());
        assertDenied(() -> assign(task, first), "NON_WAIVABLE");
        assertThat(generation(task)).isZero();
    }

    @Test void D05_IT06_eachDriverMainAndTrailerOccupationRecheckedAtConfirmation() {
        for (int position = 0; position < 3; position++) {
            Selection desired = selection(), other = selection();
            Selection borrowed = switch (position) {
                case 0 -> new Selection(desired.driver(), other.main(), other.trailer());
                case 1 -> new Selection(other.driver(), desired.main(), other.trailer());
                default -> new Selection(other.driver(), other.main(), desired.trailer());
            };
            UUID target = task();
            var adapter = new RecommendationDataAdapter(new RecommendationFactsReader(drivers, vehicles, jdbc, transactions));
            assertThat(adapter.inspect(combinations(desired), START, START.plusSeconds(86400))).hasSize(1);
            assign(task(), borrowed);
            assertDenied(() -> assign(target, desired), "RESOURCE_OCCUPIED");
            assertThat(generation(target)).isZero();
        }
    }

    @Test void D05_IT07_staleGenerationDuplicateAssignmentAndNoopReassignNeverAdvance() {
        var original = assign(task, first).data().assignment();
        assertDenied(() -> service.write(principal(dispatcher), original.id(), reassign(0, second, null), key(), Action.REASSIGN), "VERSION_CONFLICT");
        assertDenied(() -> service.write(principal(dispatcher), original.id(), reassign(1, first, null), key(), Action.REASSIGN), "VALIDATION_ERROR");
        assertDenied(() -> service.write(principal(dispatcher), task, assign(1, second, null), key(), Action.ASSIGN), "INVALID_STATE");
        assertThat(generation(task)).isEqualTo(1);
        assertThat(store.assignment(original.id(), false).version()).isZero();
    }

    @Test void D05_IT08_reassignExchangesSharedThenAllNewResourcesInSingleGenerationSteps() {
        var original = assign(task, first).data().assignment();
        Selection shared = new Selection(first.driver(), first.main(), second.trailer());
        var middle = service.write(principal(dispatcher), original.id(), reassign(1, shared, null), key(), Action.REASSIGN).data().assignment();
        assertThat(middle.previousAssignmentId()).isEqualTo(original.id());
        assertTerminal(original.id(), "SUPERSEDED", 2);
        assertThat(activeReservations(middle.id())).isEqualTo(3);
        Selection allNew = selection();
        var last = service.write(principal(dispatcher), middle.id(), reassign(2, allNew, null), key(), Action.REASSIGN).data().assignment();
        assertTerminal(middle.id(), "SUPERSEDED", 3);
        assertThat(last.version()).isZero();
        assertThat(last.assignedGeneration()).isEqualTo(3);
        assertThat(activeReservations(last.id())).isEqualTo(3);
        assertThat(generation(task)).isEqualTo(3);
        assertThat(count(COMMAND)).isEqualTo(3);
        assertThat(count("tms_dispatch_event")).isEqualTo(3);
    }

    @Test void D05_IT09_predepartureRevokeReleasesCompleteSetAndKeepsOneTerminalVersion() {
        var original = assign(task, first).data().assignment();
        var revoked = service.write(principal(dispatcher), original.id(), revoke(1), key(), Action.REVOKE).data();
        assertThat(revoked.generation()).isEqualTo(2);
        assertTerminal(original.id(), "REVOKED", 2);
        assertThat(store.current(task)).isEmpty();
        assertThat(count("tms_assignment")).isEqualTo(1);
        assertDenied(() -> service.write(principal(dispatcher), original.id(), revoke(2), key(), Action.REVOKE), "INVALID_STATE");
    }

    @Test void D05_IT10_realDeparturePreventsReassignAndRevokeWithoutReleasingAnyResource() {
        var original = assign(task, first).data().assignment();
        depart(original.id(), first.driver());
        assertThat(execution.started(original.id())).isTrue();
        assertDenied(() -> service.write(principal(dispatcher), original.id(), reassign(1, second, null), key(), Action.REASSIGN), "INVALID_STATE");
        assertDenied(() -> service.write(principal(dispatcher), original.id(), revoke(1), key(), Action.REVOKE), "INVALID_STATE");
        assertThat(activeReservations(original.id())).isEqualTo(3);
        assertThat(generation(task)).isEqualTo(1);
    }

    @Test void D05_IT11_realOrdinaryD04IssueIsConsumedByActualAssignTransaction() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        assertThat(count("tms_assignment")).isZero();
        var result = service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN);
        assertConsumption(approval, result.data().assignment());
        assertThat(count(COMMAND)).isEqualTo(1);
        assertThat(count(BINDING)).isZero();
    }

    @Test void D05_IT12_realReplacementPreparationWritesOnlyApprovalBindingThenReassignConsumes() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Selection shared = new Selection(second.driver(), first.main(), first.trailer());
        var before = mutationCounts();
        Approval approval = replacement(original.id(), task, 1, shared, Duration.ofHours(1));
        var after = mutationCounts();
        for (String table : before.keySet()) {
            long expected = before.get(table) + (table.equals("tms_exception_approval") || table.equals(BINDING) ? 1 : 0);
            assertThat(after.get(table)).as(table).isEqualTo(expected);
        }
        assertThat(generation(task)).isEqualTo(1);
        assertThat(activeReservations(original.id())).isEqualTo(3);
        assertDenied(() -> issue(task, 1, shared, Duration.ofHours(1)), "RESOURCE_OCCUPIED");
        var result = service.write(principal(dispatcher), original.id(), reassign(1, shared, approval.id()), key(), Action.REASSIGN);
        assertTerminal(original.id(), "SUPERSEDED", 2);
        assertConsumption(approval, result.data().assignment());
        assertThat(result.data().assignment().previousAssignmentId()).isEqualTo(original.id());
    }

    @Test void D05_IT13_oldReleaseCanPrecedeConsumeWhileEveryNewFactUsesConsumeTime() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Clock stepping = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { Instant value = clock.instant(); clock.advance(Duration.ofNanos(10_000)); return value; }
        };
        var steppedApprovals = approvalService(policies.approvalPolicy, stepping, store);
        Approval approval = tx(() -> steppedApprovals.issueForReplacement(principal(admin), original.id(), issueRequest(task, 1, second, Duration.ofHours(1))));
        var steppedWriter = service(policies.rules, steppedApprovals, stepping, store);
        var result = steppedWriter.write(principal(dispatcher), original.id(), reassign(1, second, approval.id()), key(), Action.REASSIGN);
        Instant consumed = jdbc.queryForObject("SELECT consumed_at FROM logistics.tms_exception_approval_consumption WHERE approval_id=?", Timestamp.class, approval.id()).toInstant();
        assertThat(store.assignment(original.id(), false).endedAt()).isBefore(consumed);
        assertThat(result.data().assignment().assignedAt()).isEqualTo(consumed);
        assertThat(result.data().assignment().reservations()).allSatisfy(r -> assertThat(r.acquiredAt()).isEqualTo(consumed));
        assertThat(result.data().assignment().events()).allSatisfy(e -> assertThat(e.occurredAt()).isEqualTo(consumed));
        assertConsumption(approval, result.data().assignment());
    }

    @Test void D05_IT14_exactExpiryAndLaterNeverConsumeOrWrite() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        clock.advance(Duration.ofHours(1));
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), "APPROVAL_EXPIRED");
        clock.advance(Duration.ofNanos(1000));
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), "APPROVAL_EXPIRED");
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test void D05_IT15_exactCredentialTaskResourcesSourceVersionsAndPolicyAreMandatory() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        UUID otherTask = task();
        assertDenied(() -> service.write(principal(dispatcher), otherTask, assign(0, first, approval.id()), key(), Action.ASSIGN), "CONTEXT_MISMATCH");
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, second, approval.id()), key(), Action.ASSIGN), "CONTEXT_MISMATCH");
        jdbc.update("UPDATE logistics.fms_driver SET version=version+1 WHERE id=?", first.driver());
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), "CONTEXT_MISMATCH");
        jdbc.update("UPDATE logistics.fms_driver SET version=version-1 WHERE id=?", first.driver());
        jdbc.update("UPDATE logistics.tom_order SET version=version+1 WHERE order_id=(SELECT order_id FROM logistics.transport_task WHERE id=?)", task);
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), "INVALID_STATE");
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test void D05_IT16_sameConsumedCredentialWithNewKeyIsFreshOperationAndCannotConsumeAgain() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        String originalKey = key();
        byte[] body = assign(0, first, approval.id());
        var original = service.write(principal(dispatcher), task, body, originalKey, Action.ASSIGN);
        assertDenied(() -> service.write(principal(dispatcher), task, body, key(), Action.ASSIGN), "VERSION_CONFLICT");
        UUID otherTask = task();
        assertDenied(() -> service.write(principal(dispatcher), otherTask, assign(0, second, approval.id()), key(), Action.ASSIGN), "CONTEXT_MISMATCH");
        var replay = service.write(principal(dispatcher), task, body, originalKey, Action.ASSIGN);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.originalJson()).isEqualTo(original.originalJson());
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test void D05_IT17_revokedIssuerAuthenticationDesignationAndWhitelistInvalidateUnusedCredential() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        var snapshot = policies.approvalSnapshot;
        jdbc.update("UPDATE logistics.upms_account SET enabled=false WHERE id=?", admin);
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), "E0401");
        jdbc.update("UPDATE logistics.upms_account SET enabled=true,auth_version=1 WHERE id=?", admin);
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), "E0401");
        jdbc.update("UPDATE logistics.upms_account SET auth_version=0 WHERE id=?", admin);
        var changes = List.of(
                new ExceptionApprovalPolicy.Snapshot(true, VERSION, DIGEST, snapshot.designationVersion(), snapshot.whitelistVersion(), Set.of(), snapshot.whitelist()),
                new ExceptionApprovalPolicy.Snapshot(true, VERSION, DIGEST, snapshot.designationVersion(), "SYNTHETIC_CHANGED", Set.of(admin), snapshot.whitelist()),
                new ExceptionApprovalPolicy.Snapshot(true, VERSION, DIGEST, snapshot.designationVersion(), snapshot.whitelistVersion(), Set.of(admin), Map.of(RULE, RuleClass.LEGAL)),
                new ExceptionApprovalPolicy.Snapshot(true, VERSION, "b".repeat(64), snapshot.designationVersion(), snapshot.whitelistVersion(), Set.of(admin), snapshot.whitelist()));
        var expected = List.of("POLICY_NOT_CONFIRMED", "CONTEXT_MISMATCH", "RULE_NOT_APPROVED", "CONTEXT_MISMATCH");
        for (int index = 0; index < changes.size(); index++) {
            policies.approvalSnapshot = changes.get(index);
            assertDenied(() -> service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN), expected.get(index));
        }
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test void D05_IT18_unknownRejectedLegalSafetyOrRequiredQualificationAreNonwaivable() {
        for (Status denied : List.of(Status.UNKNOWN, Status.REJECTED)) {
            for (Assessment assessment : List.of(new Assessment(denied, Status.VERIFIED, Status.VERIFIED, Set.of()),
                    new Assessment(Status.VERIFIED, denied, Status.VERIFIED, Set.of()),
                    new Assessment(Status.VERIFIED, Status.VERIFIED, denied, Set.of()))) {
                policies.assessment = assessment;
                assertDenied(() -> assign(task, first), "NON_WAIVABLE");
            }
        }
        policies.assessment = verified(Set.of(RULE));
        assertDenied(() -> assign(task, first), "APPROVAL_REQUIRED");
        policies.assessment = verified(Set.of("SYNTHETIC_TEST_ONLY_UNKNOWN_RULE"));
        assertDenied(() -> issue(task, 0, first, Duration.ofHours(1)), "RULE_NOT_APPROVED");
    }

    @Test void D05_IT19_matchingReplayAfterApprovalExpiryAndStateChangesReturnsOriginalBytesWriteFree() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        String key = key(); byte[] raw = assign(0, first, approval.id());
        var original = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
        policies.assessment = verified(Set.of());
        service.write(principal(dispatcher), original.data().assignment().id(), revoke(1), key(), Action.REVOKE);
        jdbc.update("UPDATE logistics.fms_driver SET duty_status='OFF_DUTY',version=version+1 WHERE id=?", first.driver());
        clock.advance(Duration.ofHours(2));
        var before = mutationCounts();
        var replay = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.data()).isEqualTo(original.data());
        assertThat(replay.originalJson()).isEqualTo(original.originalJson());
        assertThat(replay.data().assignment().status()).isEqualTo("ASSIGNED");
        assertThat(mutationCounts()).isEqualTo(before);
        assertThat(generation(task)).isEqualTo(2);
    }

    @Test void D05_IT20_matchingReceiptStillRequiresFreshCurrentActorAuthority() {
        String key = key(); byte[] raw = assign(0, first, null);
        service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
        jdbc.update("UPDATE logistics.upms_account SET enabled=false WHERE id=?", dispatcher);
        assertDenied(() -> service.write(principal(dispatcher), task, raw, key, Action.ASSIGN), "E0401");
        jdbc.update("UPDATE logistics.upms_account SET enabled=true,auth_version=1 WHERE id=?", dispatcher);
        assertDenied(() -> service.write(principal(dispatcher), task, raw, key, Action.ASSIGN), "E0401");
        jdbc.update("UPDATE logistics.upms_account SET auth_version=0,must_change_password=true WHERE id=?", dispatcher);
        // UPMS treats required password change without a live temporary credential as unusable authentication.
        assertDenied(() -> service.write(principal(dispatcher), task, raw, key, Action.ASSIGN), "E0401");
    }

    @Test void D05_IT21_bodyPathAndActorKeyScopesAreDistinctAndNeverReturnWrongReceipt() {
        String key = key(); byte[] raw = assign(0, first, null);
        var original = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
        assertDenied(() -> service.write(principal(dispatcher), task, assign(0, second, null), key, Action.ASSIGN), "IDEMPOTENCY_KEY_REUSED");
        UUID otherTask = task();
        var otherPath = service.write(principal(dispatcher), otherTask, assign(0, second, null), key, Action.ASSIGN);
        assertThat(otherPath.replayed()).isFalse();
        assertThat(otherPath.data().taskId()).isEqualTo(otherTask);
        service.write(principal(dispatcher), original.data().assignment().id(), revoke(1), key(), Action.REVOKE);
        var otherActor = service.write(principal(admin), task, assign(2, first, null), key, Action.ASSIGN);
        assertThat(otherActor.replayed()).isFalse();
        assertThat(otherActor.data().assignment().assignedBy()).isEqualTo(admin);
        assertThat(service.write(principal(dispatcher), task, raw, key, Action.ASSIGN).originalJson()).isEqualTo(original.originalJson());
        assertThat(count(COMMAND)).isEqualTo(4);
    }

    @Test void D05_IT22_unconfirmedDeniesEveryFreshActionAndEvenMatchingD05Replay() {
        String key = key(); byte[] raw = assign(0, first, null);
        var original = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
        var denied = service(ProductionDispatchRules.unconfirmed(), approvals, clock, store);
        assertDenied(() -> denied.write(principal(dispatcher), task, raw, key, Action.ASSIGN), "POLICY_NOT_CONFIRMED");
        UUID otherTask = task();
        assertDenied(() -> denied.write(principal(dispatcher), otherTask, assign(0, second, null), key(), Action.ASSIGN), "POLICY_NOT_CONFIRMED");
        assertDenied(() -> denied.write(principal(dispatcher), original.data().assignment().id(), reassign(1, second, null), key(), Action.REASSIGN), "POLICY_NOT_CONFIRMED");
        assertDenied(() -> denied.write(principal(dispatcher), original.data().assignment().id(), revoke(1), key(), Action.REVOKE), "POLICY_NOT_CONFIRMED");
    }

    @Test void D05_IT23_concurrentSameTaskDifferentSelectionsCommitOneCompleteWinner() throws Exception {
        race(List.of(() -> assign(task, first), () -> assign(task, second)), 1);
        assertThat(generation(task)).isEqualTo(1);
        assertThat(count("tms_assignment")).isEqualTo(1);
        assertThat(count("tms_resource_reservation")).isEqualTo(3);
        assertThat(count("tms_dispatch_event")).isEqualTo(1);
        assertThat(count(COMMAND)).isEqualTo(1);
    }

    @Test void D05_IT24_concurrentDifferentTasksSameDriverCommitOneCompleteWinner() throws Exception {
        UUID otherTask = task();
        Selection shared = new Selection(first.driver(), second.main(), second.trailer());
        race(List.of(() -> assign(task, first), () -> assign(otherTask, shared)), 1);
        assertThat(generation(task) + generation(otherTask)).isEqualTo(1);
        assertThat(count("tms_assignment")).isEqualTo(1);
        assertThat(count("tms_resource_reservation")).isEqualTo(3);
        assertThat(count(COMMAND)).isEqualTo(1);
    }

    @Test void D05_IT25_concurrentMainVersusTrailerShareOneVehicleNamespace() throws Exception {
        UUID otherTask = task();
        Selection crossed = new Selection(second.driver(), second.main(), first.main());
        race(List.of(() -> assign(task, first), () -> assign(otherTask, crossed)), 1);
        assertThat(count("tms_assignment")).isEqualTo(1);
        assertThat(count("tms_resource_reservation")).isEqualTo(3);
        assertThat(count(COMMAND)).isEqualTo(1);
    }

    @Test void D05_IT26_concurrentSameRealApprovalDifferentKeysConsumesExactlyOnce() throws Exception {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        byte[] raw = assign(0, first, approval.id());
        race(List.of(() -> service.write(principal(dispatcher), task, raw, key(), Action.ASSIGN),
                () -> service.write(principal(dispatcher), task, raw, key(), Action.ASSIGN)), 1);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(count(COMMAND)).isEqualTo(1);
    }

    @Test void D05_IT27_concurrentSameKeyHasOneFreshCommitAndAtMostOneHistoricalReplay() throws Exception {
        String key = key(); byte[] raw = assign(0, first, null);
        var fresh = new AtomicInteger(); var replayed = new AtomicInteger(); var denied = new AtomicInteger();
        runTogether(List.of(() -> { try { var r = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN); if (r.replayed()) replayed.incrementAndGet(); else fresh.incrementAndGet(); } catch (RuntimeException expected) { denied.incrementAndGet(); } return null; },
                () -> { try { var r = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN); if (r.replayed()) replayed.incrementAndGet(); else fresh.incrementAndGet(); } catch (RuntimeException expected) { denied.incrementAndGet(); } return null; }));
        assertThat(fresh.get()).isEqualTo(1);
        assertThat(replayed.get() + denied.get()).isEqualTo(1);
        assertThat(count(COMMAND)).isEqualTo(1);
        assertThat(count("tms_dispatch_event")).isEqualTo(1);
        assertThat(generation(task)).isEqualTo(1);
    }

    @Test void D05_IT28_outerRollbackRestoresAllAssignFactsAndAllowsExactRetry() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        String key = key(); byte[] raw = assign(0, first, approval.id());
        var before = mutationCounts();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
            assertThat(count("tms_assignment")).isEqualTo(1);
            assertThat(count("tms_resource_reservation")).isEqualTo(3);
            assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
            assertThat(count("tms_dispatch_event")).isEqualTo(1);
            assertThat(count(COMMAND)).isEqualTo(1);
            assertThat(generation(task)).isEqualTo(1);
            status.setRollbackOnly();
        });
        assertThat(mutationCounts()).isEqualTo(before);
        assertThat(generation(task)).isZero();
        assertThat(service.write(principal(dispatcher), task, raw, key, Action.ASSIGN).replayed()).isFalse();
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test void D05_IT29_lateSqlFailureRollsBackOldReleaseAssignmentGenerationConsumeEventAndReceipt() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        String key = "SYNTHETIC_D05_LATE_FAIL"; byte[] raw = reassign(1, second, approval.id());
        var before = mutationCounts();
        jdbc.execute("CREATE FUNCTION logistics.d05_test_late_receipt_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.idempotency_key='SYNTHETIC_D05_LATE_FAIL' THEN RAISE EXCEPTION 'SYNTHETIC_TEST_ONLY_D05_LATE_RECEIPT_PROOF' USING ERRCODE='23514'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE CONSTRAINT TRIGGER d05_test_late_receipt_failure AFTER INSERT ON logistics." + COMMAND
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION logistics.d05_test_late_receipt_failure()");
        try {
            assertSqlFailure(() -> tx(() -> {
                var staged = service.write(principal(dispatcher), original.id(), raw, key, Action.REASSIGN);
                assertTerminal(original.id(), "SUPERSEDED", 2);
                assertThat(activeReservations(staged.data().assignment().id())).isEqualTo(3);
                assertThat(generation(task)).isEqualTo(2);
                assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
                assertThat(count("tms_assignment")).isEqualTo(2);
                assertThat(count("tms_dispatch_event")).isEqualTo(2);
                assertThat(count(COMMAND)).isEqualTo(2);
                return staged;
            }), "SYNTHETIC_TEST_ONLY_D05_LATE_RECEIPT_PROOF", "23514");
        } finally {
            jdbc.execute("DROP TRIGGER d05_test_late_receipt_failure ON logistics." + COMMAND);
            jdbc.execute("DROP FUNCTION logistics.d05_test_late_receipt_failure()");
        }
        assertThat(mutationCounts()).isEqualTo(before);
        assertThat(store.assignment(original.id(), false).status()).isEqualTo("ASSIGNED");
        assertThat(activeReservations(original.id())).isEqualTo(3);
        assertThat(generation(task)).isEqualTo(1);
        assertThat(service.write(principal(dispatcher), original.id(), raw, key, Action.REASSIGN).replayed()).isFalse();
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
    }

    @Test void D05_IT30_commandEventAndReplacementBindingAreImmutable() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        for (String sql : List.of("UPDATE logistics." + COMMAND + " SET idempotency_key='SYNTHETIC_TAMPER'",
                "DELETE FROM logistics." + COMMAND,
                "UPDATE logistics.tms_dispatch_event SET reason='SYNTHETIC_TAMPER'",
                "DELETE FROM logistics.tms_dispatch_event",
                "UPDATE logistics." + BINDING + " SET expected_generation=expected_generation+1",
                "DELETE FROM logistics." + BINDING)) {
            var before = mutationCounts();
            assertThatThrownBy(() -> jdbc.update(sql)).hasStackTraceContaining("immutable");
            assertThat(mutationCounts()).isEqualTo(before);
        }
        assertThat(jdbc.queryForObject("SELECT expected_generation FROM logistics." + BINDING + " WHERE approval_id=?", Long.class, approval.id())).isEqualTo(1);
    }

    @Test void D05_IT31_nulNfdDecimalOffsetSurviveActualAssignmentEventReceiptAndReplayBytes() {
        String pickup = "SYNTHETIC_e\u0301_PICKUP";
        String address = "SYNTHETIC\u0000ADDRESS";
        String contact = "SYNTHETIC_e\u0301\u0000CONTACT";
        String start = "2026-11-25T09:10:11.123400+05:45";
        String end = "2026-11-25T10:10:11.123400+05:45";
        jdbc.update("UPDATE logistics.transport_task SET pickup_name=?,pickup_address=?,contact_present=true,contact_name=?,contact_phone=?,"
                + "planned_start_at=?,planned_start_wire=?,planned_end_at=?,planned_end_wire=? WHERE id=?", utf8(pickup), utf8(address), utf8(contact), utf8("SYNTHETIC\u0000PHONE"),
                timestamp(OffsetDateTime.parse(start).toInstant()), start, timestamp(OffsetDateTime.parse(end).toInstant()), end, task);
        jdbc.update("UPDATE logistics.cargo_item SET gross_weight=10.2501,cbm=2.501 WHERE id=(SELECT item_id FROM logistics.transport_task WHERE id=?)", task);
        var expected = tasks.find(task).orElseThrow().source();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        String key = key(); byte[] raw = assign(0, first, approval.id());
        var original = service.write(principal(dispatcher), task, raw, key, Action.ASSIGN);
        assertThat(original.data().assignment().source()).isEqualTo(expected);
        assertThat(expected.pickupName()).isEqualTo(pickup);
        assertThat(expected.pickupAddress()).isEqualTo(address);
        assertThat(expected.siteContact().name()).isEqualTo(contact);
        assertThat(expected.item().grossWeight()).isEqualTo("10.2501");
        assertThat(expected.item().cbm()).isEqualTo("2.501");
        assertThat(expected.plannedStartAt()).isEqualTo(start);
        assertThat(expected.plannedEndAt()).isEqualTo(end);
        assertThat(jdbc.queryForObject("SELECT source_snapshot::text FROM logistics.tms_assignment", String.class)).contains("\\u0000", "e\u0301", start, "10.2501");
        assertThat(jdbc.queryForObject("SELECT snapshot::text FROM logistics.tms_dispatch_event", String.class)).contains("\\u0000", "e\u0301", start);
        assertThat(original.originalJson()).contains("\\u0000", "e\u0301", start);
        assertThat(jdbc.queryForObject("SELECT source_snapshot_sha256 FROM logistics.tms_exception_approval_consumption WHERE approval_id=?", String.class, approval.id()))
                .isEqualTo(jdbc.queryForObject("SELECT encode(sha256(convert_to(source_snapshot::text,'UTF8')),'hex') FROM logistics.tms_assignment", String.class));
        var before = mutationCounts();
        assertThat(service.write(principal(dispatcher), task, raw, key, Action.ASSIGN).originalJson()).isEqualTo(original.originalJson());
        assertThat(mutationCounts()).isEqualTo(before);
    }

    @Test void D05_IT32_changedWholeSourceBytesWithSameIdentityVersionFailTrustedSealAndRollback() {
        policies.assessment = verified(Set.of(RULE));
        Approval approval = issue(task, 0, first, Duration.ofHours(1));
        TmsStore corruptingStore = new TmsStore(jdbc, json) {
            @Override void createAssignment(UUID id, Anchor anchor, long generation, TmsDtos.DriverSnapshot driver,
                    TmsDtos.VehicleSnapshot main, TmsDtos.VehicleSnapshot trailer, TaskQueries.Source source,
                    PolicyMode mode, UUID actor, Instant at, String reason, UUID previous) {
                var changed = new TaskQueries.Source(source.taskId(), source.taskNo(), source.orderId(), source.orderNo(), source.orderType(),
                        source.orderVersion(), source.item(), source.taskKind(), source.pickupName(), source.pickupAddress() + "_SYNTHETIC_CHANGED_BYTES",
                        source.deliveryName(), source.deliveryAddress(), source.siteContact(), source.plannedStartAt(), source.plannedEndAt(), source.requiredTask());
                super.createAssignment(id, anchor, generation, driver, main, trailer, changed, mode, actor, at, reason, previous);
            }
        };
        var corruptingWriter = service(policies.rules, approvals, clock, corruptingStore);
        var before = mutationCounts();
        assertThatThrownBy(() -> corruptingWriter.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN))
                .hasStackTraceContaining("exact new same-transaction assignment");
        assertThat(mutationCounts()).isEqualTo(before);
        assertThat(generation(task)).isZero();
        assertThat(service.write(principal(dispatcher), task, assign(0, first, approval.id()), key(), Action.ASSIGN).replayed()).isFalse();
    }

    @Test void D05_IT33_realV1SuccessfulReceiptReplaysButFreshV1TaskMutationsAreFenced() {
        var legacy = legacyService();
        String legacyKey = key(); byte[] legacyRaw = legacyAssign(0, first);
        var original = tx(() -> legacy.write(principal(dispatcher), task, legacyRaw, legacyKey, TmsValidation.Action.ASSIGN));
        String originalBytes = jdbc.queryForObject("SELECT original_data::text FROM logistics.tms_idempotency WHERE idempotency_key=?", String.class, legacyKey);
        var formal = service.write(principal(dispatcher), original.data().assignment().id(), reassign(1, second, null), key(), Action.REASSIGN);
        var ordinaryLegacy = new TmsService(store, execution, tasks, drivers, vehicles, authorization,
                new UnconfirmedDispatchEligibilityPolicy(), clock);
        var before = mutationCounts();
        var replay = tx(() -> ordinaryLegacy.write(principal(dispatcher), task, legacyRaw, legacyKey, TmsValidation.Action.ASSIGN));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.data()).isEqualTo(original.data());
        assertThat(jdbc.queryForObject("SELECT original_data::text FROM logistics.tms_idempotency WHERE idempotency_key=?", String.class, legacyKey)).isEqualTo(originalBytes);
        assertThat(mutationCounts()).isEqualTo(before);
        assertDenied(() -> tx(() -> legacy.write(principal(dispatcher), task, legacyAssign(2, first), key(), TmsValidation.Action.ASSIGN)), "PROTECTED_RELATION");
        assertDenied(() -> tx(() -> legacy.write(principal(dispatcher), formal.data().assignment().id(), legacyReassign(2, first), key(), TmsValidation.Action.REASSIGN)), "PROTECTED_RELATION");
        assertDenied(() -> tx(() -> legacy.write(principal(dispatcher), formal.data().assignment().id(), revoke(2), key(), TmsValidation.Action.REVOKE)), "PROTECTED_RELATION");
        service.write(principal(dispatcher), formal.data().assignment().id(), revoke(2), key(), Action.REVOKE);
        assertDenied(() -> tx(() -> legacy.write(principal(dispatcher), task, legacyAssign(3, first), key(), TmsValidation.Action.ASSIGN)), "PROTECTED_RELATION");
        assertThat(tx(() -> ordinaryLegacy.write(principal(dispatcher), task, legacyRaw, legacyKey, TmsValidation.Action.ASSIGN)).data()).isEqualTo(original.data());
    }

    @Test void D05_IT34_replacementPreparationRejectsNoopDepartedAndExternalOccupationWithoutWrites() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        assertDenied(() -> replacement(original.id(), task, 1, first, Duration.ofHours(1)), "INVALID_ASSIGNMENT_WITNESS");
        policies.assessment = verified(Set.of());
        assign(task(), second);
        policies.assessment = verified(Set.of(RULE));
        assertDenied(() -> replacement(original.id(), task, 1, second, Duration.ofHours(1)), "RESOURCE_OCCUPIED");
        depart(original.id(), first.driver());
        Selection free = selection();
        assertDenied(() -> replacement(original.id(), task, 1, free, Duration.ofHours(1)), "INVALID_ASSIGNMENT_WITNESS");
        assertThat(count(BINDING)).isZero();
    }

    @Test void D05_IT35_wrongTransactionManagerCannotSplitJpaAndJdbcCommit() {
        assertThatThrownBy(() -> new ProductionDispatchService(jdbc, new DataSourceTransactionManager(dataSource), authorization,
                drivers, vehicles, tasks, store, execution, approvals, policies.rules, clock)).isInstanceOf(IllegalArgumentException.class);
        var before = mutationCounts();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var foreignJdbc = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
            assertThatThrownBy(() -> new ProductionDispatchService(foreignJdbc, transactions, authorization,
                    drivers, vehicles, tasks, store, execution, approvals, policies.rules, clock)).isInstanceOf(IllegalArgumentException.class);
            status.setRollbackOnly();
        });
        assertThat(mutationCounts()).isEqualTo(before);
    }

    @Test void D05_IT36_committedGenuineLegacyWitnessCannotSealNewProductionReceipt() {
        var legacy = legacyService();
        String legacyKey = key();
        var original = tx(() -> legacy.write(principal(dispatcher), task, legacyAssign(0, first), legacyKey, TmsValidation.Action.ASSIGN));
        var before = mutationState();
        assertSqlFailure(() -> tx(() -> {
            jdbc.update("""
                INSERT INTO logistics.tms_production_dispatch_command
                 (id,company_scope,actor_id,http_method,canonical_path,idempotency_key,request_hash,action,task_id,
                  source_order_version,from_generation,to_generation,new_assignment_id,policy_version,policy_digest,
                  driver_id,main_vehicle_id,trailer_id,event_id,occurred_at,original_status,original_data,original_data_sha256,
                  source_snapshot_sha256,driver_snapshot_sha256,main_vehicle_snapshot_sha256,trailer_snapshot_sha256)
                SELECT ?,i.company_scope,i.actor_id,'POST','/api/v2/tms/tasks/'||i.task_id::text||'/dispatch-confirmations',
                  ?,i.request_hash,'ASSIGN',i.task_id,t.source_order_version,0,1,a.id,?,?,a.driver_id,a.main_vehicle_id,a.trailer_id,
                  e.id,e.occurred_at,200,i.original_data,
                  logistics.production_dispatch_text_sha256(i.original_data::text),
                  logistics.production_dispatch_text_sha256(a.source_snapshot::text),
                  logistics.production_dispatch_text_sha256(a.driver_snapshot::text),
                  logistics.production_dispatch_text_sha256(a.main_vehicle_snapshot::text),
                  logistics.production_dispatch_text_sha256(a.trailer_snapshot::text)
                FROM logistics.tms_idempotency i JOIN logistics.tms_task_dispatch t ON t.task_id=i.task_id
                JOIN logistics.tms_assignment a ON a.task_id=i.task_id
                JOIN logistics.tms_dispatch_event e ON e.assignment_id=a.id
                WHERE i.idempotency_key=?
                """, UUID.randomUUID(), key(), VERSION, DIGEST, legacyKey);
            assertThat(count(COMMAND)).isEqualTo(1);
            return null;
        }), "Production command requires its exact new task, event and original receipt bytes", "23503");
        assertThat(mutationState()).isEqualTo(before);
        assertThat(store.assignment(original.data().assignment().id(), false).status()).isEqualTo("ASSIGNED");
    }

    @Test void D05_IT37_partialReleaseTerminalAndGenerationCannotReuseHistoricalCommand() {
        var original = assign(task, first).data().assignment();
        var before = mutationState();
        for (Supplier<?> mutation : List.<Supplier<?>>of(
                () -> jdbc.update("UPDATE logistics.tms_resource_reservation SET released_at=?,release_reason=? WHERE assignment_id=? AND position='MAIN'",
                        timestamp(clock.instant()), REASON, original.id()),
                () -> jdbc.update("UPDATE logistics.tms_assignment SET status='REVOKED',version=1,ended_generation=2,ended_by=?,ended_at=?,end_reason=? WHERE id=?",
                        dispatcher, timestamp(clock.instant()), REASON, original.id()),
                () -> jdbc.update("UPDATE logistics.tms_task_dispatch SET generation=generation+1 WHERE task_id=?", task))) {
            assertSqlFailure(() -> tx(mutation), "Protected task mutation requires a new same-transaction production command", "23503");
            assertThat(mutationState()).isEqualTo(before);
        }
        assertThat(generation(task)).isEqualTo(1);
        assertThat(activeReservations(original.id())).isEqualTo(3);
    }

    @Test void D05_IT38_eventReceiptFullTextMismatchCannotSealEvenWithValidTypedFacts() {
        TmsStore corruptingEvents = new TmsStore(jdbc, json) {
            @Override void event(UUID target, TmsDtos.Event event, TmsDtos.CommandResult result) {
                super.event(target, event, new TmsDtos.CommandResult(result.taskId(), result.generation() + 1, result.assignment()));
            }
        };
        var corruptingWriter = service(policies.rules, approvals, clock, corruptingEvents);
        var before = mutationState();
        assertSqlFailure(() -> corruptingWriter.write(principal(dispatcher), task, assign(0, first, null), key(), Action.ASSIGN),
                "Production command requires its exact new task, event and original receipt bytes", "23503");
        assertThat(mutationState()).isEqualTo(before);
        assertThat(generation(task)).isZero();
    }

    @Test void D05_IT39_boundCredentialCannotBeConsumedWithAssignmentEventButNoProductionReceipt() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        var before = mutationState();
        assertSqlFailure(() -> tx(() -> {
            var anchor = store.anchor(task, true);
            store.end(store.assignment(original.id(), true), "SUPERSEDED", 2, dispatcher, clock.instant(), REASON);
            UUID created = UUID.randomUUID();
            var used = approvals.consumeWithinTransaction(principal(dispatcher), approval.id(), approval.context(), created);
            var d = drivers.lockCurrentForDispatch(second.driver());
            var m = vehicles.lockCurrentForDispatch(second.main());
            var t = vehicles.lockCurrentForDispatch(second.trailer());
            var source = tasks.lockCurrentForDispatch(task).source();
            store.createAssignment(created, anchor, 2, new TmsDtos.DriverSnapshot(d.id(), d.driverCode(), d.name(), d.version()),
                    vehicleSnapshot(m), vehicleSnapshot(t), source, PolicyMode.SYNTHETIC_TEST_ONLY, dispatcher, used.consumedAt(), REASON, original.id());
            store.advance(anchor);
            var event = new TmsDtos.Event(UUID.randomUUID(), "REASSIGNED", created, original.id(), 1, 2, dispatcher, used.consumedAt(), REASON);
            var result = new TmsDtos.CommandResult(task, 2, store.assignment(created, event));
            store.event(task, event, result);
            assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
            assertThat(count("tms_assignment")).isEqualTo(2);
            assertThat(count(COMMAND)).isEqualTo(1);
            // Force only this actual V17 proof: unrelated queued reverse guards cannot mask it.
            jdbc.execute("SET CONSTRAINTS logistics.tms_reassignment_approval_consumption_proof IMMEDIATE");
            return result;
        }), "Replacement approval requires its new same-transaction reassignment command", "23503");
        assertThat(mutationState()).isEqualTo(before);
        assertThat(generation(task)).isEqualTo(1);
        assertThat(activeReservations(original.id())).isEqualTo(3);
        assertThat(service.write(principal(dispatcher), original.id(), reassign(1, second, approval.id()), key(), Action.REASSIGN).replayed()).isFalse();
    }

    @Test void D05_IT40_replacementOuterRollbackRestoresExactOldStateAndCredentialForRetry() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        String key = key(); byte[] raw = reassign(1, second, approval.id());
        var before = mutationState();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var result = service.write(principal(dispatcher), original.id(), raw, key, Action.REASSIGN);
            assertTerminal(original.id(), "SUPERSEDED", 2);
            assertThat(activeReservations(result.data().assignment().id())).isEqualTo(3);
            assertThat(count(COMMAND)).isEqualTo(2);
            assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
            assertThat(generation(task)).isEqualTo(2);
            status.setRollbackOnly();
        });
        assertThat(mutationState()).isEqualTo(before);
        assertThat(service.write(principal(dispatcher), original.id(), raw, key, Action.REASSIGN).replayed()).isFalse();
    }

    @Test void D05_IT41_concurrentSameReplacementApprovalAndOldAssignmentCommitOneCompleteWinner() throws Exception {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        byte[] raw = reassign(1, second, approval.id());
        race(List.of(() -> service.write(principal(dispatcher), original.id(), raw, key(), Action.REASSIGN),
                () -> service.write(principal(dispatcher), original.id(), raw, key(), Action.REASSIGN)), 1);
        assertThat(count("tms_assignment")).isEqualTo(2);
        assertThat(count("tms_resource_reservation")).isEqualTo(6);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(count(COMMAND)).isEqualTo(2);
        assertThat(generation(task)).isEqualTo(2);
        assertTerminal(original.id(), "SUPERSEDED", 2);
    }

    @Test void D05_IT42_wrongBindingScopeCannotBeForgedBesideRealNewOrdinaryApproval() {
        UUID otherTask = task();
        var other = assign(otherTask, second).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        var before = mutationState();
        assertSqlFailure(() -> tx(() -> {
            Approval realNewApproval = approvals.issue(principal(admin), issueRequest(task, 0, first, Duration.ofHours(1)));
            jdbc.update("INSERT INTO logistics.tms_reassignment_approval_binding "
                    + "(approval_id,old_assignment_id,task_id,expected_generation,old_assignment_version,prepared_by,prepared_at) VALUES (?,?,?,1,0,?,?)",
                    realNewApproval.id(), other.id(), task, admin, timestamp(realNewApproval.approvedAt()));
            return null;
        }), "Replacement binding requires its exact new approval and old allocation scope", "23503");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D05_IT43_policyChangesAndExternalOccupationAfterPrepareRollBackReplacementRelease() {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        policies.dispatchSnapshot = new ProductionDispatchRules.Snapshot(true, VERSION + "_CHANGED", DIGEST);
        assertDenied(() -> service.write(principal(dispatcher), original.id(), reassign(1, second, approval.id()), key(), Action.REASSIGN), "CONTEXT_MISMATCH");
        policies.dispatchSnapshot = new ProductionDispatchRules.Snapshot(true, VERSION, DIGEST);
        policies.assessment = verified(Set.of());
        assign(task(), second);
        policies.assessment = verified(Set.of(RULE));
        assertDenied(() -> service.write(principal(dispatcher), original.id(), reassign(1, second, approval.id()), key(), Action.REASSIGN), "RESOURCE_OCCUPIED");
        assertThat(activeReservations(original.id())).isEqualTo(3);
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    @Test void D05_IT44_expiryAfterObservedApprovalLockWaitRollsBackStagedOldRelease() throws Exception {
        var original = assign(task, first).data().assignment();
        policies.assessment = verified(Set.of(RULE));
        Approval approval = replacement(original.id(), task, 1, second, Duration.ofHours(1));
        var before = mutationState();
        var workerPid = new AtomicInteger();
        try (var blocker = dataSource.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            int blockerPid;
            try (var statement = blocker.prepareStatement("SELECT pg_backend_pid(),id FROM logistics.tms_exception_approval WHERE id=? FOR UPDATE")) {
                statement.setObject(1, approval.id());
                try (var row = statement.executeQuery()) { assertThat(row.next()).isTrue(); blockerPid = row.getInt(1); }
            }
            var future = pool.submit(() -> org.assertj.core.api.Assertions.catchThrowable(() -> tx(() -> {
                workerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                return service.write(principal(dispatcher), original.id(), reassign(1, second, approval.id()), key(), Action.REASSIGN);
            })));
            try {
                boolean observed = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    if (workerPid.get() != 0 && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_stat_activity "
                            + "WHERE pid=? AND wait_event_type='Lock' AND ?=ANY(pg_blocking_pids(pid)))", Boolean.class, workerPid.get(), blockerPid))) {
                        observed = true; break;
                    }
                    Thread.sleep(10);
                }
                assertThat(observed).as("actual PostgreSQL approval row lock wait").isTrue();
                clock.advance(Duration.ofHours(1));
                blocker.rollback();
                assertDomainFailure(future.get(20, TimeUnit.SECONDS), "APPROVAL_EXPIRED");
                System.out.printf("SYNTHETIC_TEST_ONLY D05_IT44 workerPid=%d blockerPid=%d lockWaitObserved=true expiryRechecked=true%n", workerPid.get(), blockerPid);
            } finally { blocker.rollback(); }
        }
        assertThat(mutationState()).isEqualTo(before);
        assertThat(store.assignment(original.id(), false).status()).isEqualTo("ASSIGNED");
        assertThat(activeReservations(original.id())).isEqualTo(3);
        assertThat(generation(task)).isEqualTo(1);
        assertThat(count("tms_exception_approval_consumption")).isZero();
    }

    private ProductionDispatchService service(ProductionDispatchRules rules, ExceptionApprovalService approvalService, Clock sourceClock, TmsStore writer) {
        return new ProductionDispatchService(jdbc, transactions, authorization, drivers, vehicles, tasks, writer, execution, approvalService, rules, sourceClock);
    }
    private ExceptionApprovalService approvalService(ExceptionApprovalPolicy policy, Clock sourceClock, TmsStore writer) {
        return new ExceptionApprovalService(jdbc, transactions, authorization, drivers, vehicles, tasks, policy, sourceClock, writer);
    }
    private ProductionDispatchService.Written assign(UUID target, Selection selection) {
        return service.write(principal(dispatcher), target, assign(0, selection, null), key(), Action.ASSIGN);
    }
    private Approval issue(UUID target, long generation, Selection selected, Duration lifetime) {
        return tx(() -> approvals.issue(principal(admin), issueRequest(target, generation, selected, lifetime)));
    }
    private Approval replacement(UUID old, UUID target, long generation, Selection selected, Duration lifetime) {
        return tx(() -> approvals.issueForReplacement(principal(admin), old, issueRequest(target, generation, selected, lifetime)));
    }
    private Issue issueRequest(UUID target, long generation, Selection selected, Duration lifetime) {
        return new Issue(context(target, generation, selected), Set.of(RULE), REASON, lifetime);
    }
    private Context context(UUID target, long generation, Selection selected) {
        var source = tasks.find(target).orElseThrow().source();
        return new Context(SCOPE, target, generation, source.orderVersion(), selected.driver(), drivers.findCurrent(selected.driver()).orElseThrow().version(),
                selected.main(), vehicles.findCurrent(selected.main()).orElseThrow().version(), selected.trailer(),
                selected.trailer() == null ? null : vehicles.findCurrent(selected.trailer()).orElseThrow().version(), VERSION, DIGEST);
    }
    private byte[] assign(long generation, Selection selection, UUID approval) {
        return bytes(fields("expectedGeneration", generation, "driverId", selection.driver(), "mainVehicleId", selection.main(),
                "trailerId", selection.trailer(), "policyVersion", VERSION, "approvalId", approval));
    }
    private byte[] reassign(long generation, Selection selection, UUID approval) {
        var fields = fields("expectedGeneration", generation, "driverId", selection.driver(), "mainVehicleId", selection.main(),
                "trailerId", selection.trailer(), "policyVersion", VERSION, "approvalId", approval, "reason", REASON);
        return bytes(fields);
    }
    private byte[] revoke(long generation) { return bytes(fields("expectedGeneration", generation, "reason", REASON)); }
    private byte[] legacyAssign(long generation, Selection selection) {
        return bytes(fields("expectedGeneration", generation, "driverId", selection.driver(), "mainVehicleId", selection.main(), "trailerId", selection.trailer()));
    }
    private byte[] legacyReassign(long generation, Selection selection) {
        return bytes(fields("expectedGeneration", generation, "driverId", selection.driver(), "mainVehicleId", selection.main(), "trailerId", selection.trailer(), "reason", REASON));
    }
    private byte[] bytes(Object value) { return utf8(json.writeValueAsString(value)); }
    private static Map<String, Object> fields(Object... values) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }
    private DispatchEligibilityPolicy legacyPolicy() {
        return new DispatchEligibilityPolicy() {
            @Override public PolicyMode mode() { gate(); return PolicyMode.SYNTHETIC_TEST_ONLY; }
            @Override public boolean driverApproved(DriverQueries.Snapshot value) { gate(); return value != null && value.driverCode().startsWith("SYNTHETIC_TMS_IT_D"); }
            @Override public boolean vehicleApproved(VehicleQueries.Snapshot value, ResourcePosition position) { gate(); return value != null && value.vehicleTypeCode().startsWith("SYNTHETIC_TMS_IT_"); }
            @Override public boolean combinationApproved(TaskQueries.Source source, DriverQueries.Snapshot driver, VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
                gate(); return source.taskKind().startsWith("SYNTHETIC_TMS_IT_") && driverApproved(driver) && vehicleApproved(main, ResourcePosition.MAIN)
                        && (trailer == null || vehicleApproved(trailer, ResourcePosition.TRAILER));
            }
        };
    }
    private TmsService legacyService() { return new TmsService(store, execution, tasks, drivers, vehicles, authorization, legacyPolicy(), clock); }
    private void depart(UUID assignmentId, UUID driverId) {
        jdbc.update("UPDATE logistics.fms_driver SET account_id=? WHERE id=?", driverAccount, driverId);
        var principal = principal(driverAccount);
        var session = new MockHttpSession(); session.setAttribute(UpmsSessions.AUTH, principal);
        var executions = new ExecutionService(store, execution, authorization, drivers, vehicles, tasks, legacyPolicy(), clock);
        tx(() -> executions.depart(principal, assignmentId, bytes(fields("expectedVersion", 0)), key(), session));
    }
    private void assertConsumption(Approval approval, TmsDtos.Assignment assignment) {
        assertThat(jdbc.queryForObject("SELECT assignment_id FROM logistics.tms_exception_approval_consumption WHERE approval_id=?", UUID.class, approval.id())).isEqualTo(assignment.id());
        assertThat(jdbc.queryForObject("SELECT actor_id FROM logistics.tms_exception_approval_consumption WHERE approval_id=?", UUID.class, approval.id())).isEqualTo(dispatcher);
        assertThat(activeReservations(assignment.id())).isEqualTo(assignment.trailer() == null ? 2 : 3);
    }
    private void assertTerminal(UUID assignmentId, String status, long generation) {
        var assignment = store.assignment(assignmentId, false);
        assertThat(assignment.status()).isEqualTo(status);
        assertThat(assignment.version()).isEqualTo(1);
        assertThat(assignment.endedGeneration()).isEqualTo(generation);
        assertThat(assignment.reservations()).allSatisfy(r -> assertThat(r.releasedAt()).isNotNull());
        assertThat(activeReservations(assignmentId)).isZero();
    }
    private long activeReservations(UUID assignment) { return jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=? AND released_at IS NULL AND completion_id IS NULL", Long.class, assignment); }
    private long generation(UUID target) { return jdbc.queryForObject("SELECT generation FROM logistics.tms_task_dispatch WHERE task_id=?", Long.class, target); }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM logistics." + table, Long.class); }
    private Map<String, Long> mutationCounts() {
        var result = new LinkedHashMap<String, Long>();
        for (String table : List.of("tms_assignment", "tms_resource_reservation", "tms_dispatch_event", "tms_idempotency", COMMAND,
                "tms_exception_approval", "tms_exception_approval_consumption", BINDING, "tms_execution", "tms_execution_event", "tms_execution_command")) result.put(table, count(table));
        return result;
    }
    private Map<String, List<String>> mutationState() {
        var result = new LinkedHashMap<String, List<String>>();
        var tables = new ArrayList<>(mutationCounts().keySet());
        tables.add("tms_task_dispatch");
        for (String table : tables) result.put(table, jdbc.queryForList("SELECT value::text FROM logistics." + table + " value ORDER BY value::text", String.class));
        return result;
    }
    private Map<String, List<Long>> transactionTupleWrites() {
        var result = new LinkedHashMap<String, List<Long>>();
        jdbc.query("SELECT relname,n_tup_ins,n_tup_upd,n_tup_del FROM pg_stat_xact_user_tables WHERE schemaname='logistics' ORDER BY relname", rs -> {
            result.put(rs.getString(1), List.of(rs.getLong(2), rs.getLong(3), rs.getLong(4)));
        });
        return result;
    }
    private void assertDenied(Supplier<?> denied, String expectedCode) {
        var before = mutationState();
        assertDomainFailure(org.assertj.core.api.Assertions.catchThrowable(denied::get), expectedCode);
        assertThat(mutationState()).isEqualTo(before);
    }
    private void assertDomainFailure(Throwable failure, String expectedCode) {
        assertThat(failure).isNotNull();
        if (failure instanceof ProductionDispatchService.Failure denied) assertThat(denied.code()).isEqualTo(expectedCode);
        else if (failure instanceof ExceptionApprovalService.Failure denied) assertThat(denied.code()).isEqualTo(expectedCode);
        else if (failure instanceof TmsFailure denied) {
            assertThat(denied.data()).isInstanceOf(Map.class);
            assertThat(((Map<?, ?>) denied.data()).get("reason")).isEqualTo(expectedCode);
        } else if (failure instanceof com.xksystem.logistics.upms.UpmsException denied) assertThat(denied.code()).isEqualTo(expectedCode);
        else throw new AssertionError("Expected immediate domain denial " + expectedCode + "; received " + failure, failure);
    }
    private <T> T tx(Supplier<T> work) { return new TransactionTemplate(transactions).execute(status -> work.get()); }
    private void assertSqlFailure(Supplier<?> work, String expectedMessage, String expectedState) {
        Throwable failure = org.assertj.core.api.Assertions.catchThrowable(work::get);
        assertThat(failure).isNotNull().hasStackTraceContaining(expectedMessage);
        boolean matchingSqlState = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && expectedState.equals(sql.getSQLState())) matchingSqlState = true;
        }
        assertThat(matchingSqlState).as("actual SQLException SQLState %s", expectedState).isTrue();
    }
    private void race(List<Supplier<?>> contenders, int winners) throws Exception {
        var success = new AtomicInteger(); var denied = new AtomicInteger();
        var work = contenders.stream().<Supplier<?>>map(contender -> () -> {
            try { contender.get(); success.incrementAndGet(); } catch (RuntimeException expected) { denied.incrementAndGet(); }
            return null;
        }).toList();
        runTogether(work);
        assertThat(success.get()).isEqualTo(winners);
        assertThat(denied.get()).isEqualTo(contenders.size() - winners);
    }
    private void runTogether(List<Supplier<?>> work) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(work.size())) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (var contender : work) futures.add(pool.submit(() -> {
                try { assertThat(start.await(10, TimeUnit.SECONDS)).isTrue(); contender.get(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
            }));
            start.countDown();
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
        }
    }
    private List<List<UUID>> combinations(Selection selection) { return List.of(List.of(selection.driver(), selection.main(), selection.trailer())); }
    private static Assessment verified(Set<String> violated) { return new Assessment(Status.VERIFIED, Status.VERIFIED, Status.VERIFIED, violated); }
    private static TmsDtos.VehicleSnapshot vehicleSnapshot(VehicleQueries.Snapshot value) {
        return new TmsDtos.VehicleSnapshot(value.id(), value.plateNo(), value.vehicleType(), value.vehicleTypeCode(), value.vehicleTypeLabel(), value.version());
    }
    private void gate() { assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("xk_logistics_e2e"); }
    private SessionPrincipal principal(UUID actor) { return new SessionPrincipal(actor, 0, clock.instant(), clock.instant()); }
    private static String key() { return "SYNTHETIC_D05_" + UUID.randomUUID(); }
    private UUID account(String role) {
        gate(); UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.upms_account(id,username,display_name,role,enabled,must_change_password,password_hash,auth_version,version,created_at,updated_at) "
                + "VALUES (?,?,?, ?,true,false,?,0,0,?,?)", id, "syn-d05-" + id.toString().substring(0, 12), "SYNTHETIC_TEST_ONLY", role,
                "SYNTHETIC_TEST_ONLY_NON_LOGIN_PLACEHOLDER", timestamp(START), timestamp(START));
        return id;
    }
    private UUID dictionary(String categoryCode, String code) {
        gate(); UUID id = UUID.randomUUID();
        UUID category = jdbc.queryForObject("SELECT id FROM logistics.adm_dict_category WHERE code=?", UUID.class, categoryCode);
        jdbc.update("INSERT INTO logistics.adm_dict_item(id,category_id,code,label,enabled,sort_order,read_only,version,created_at,updated_at) "
                + "VALUES (?,?,?,'SYNTHETIC_TEST_ONLY',true,1,false,0,?,?)", id, category, code, timestamp(START), timestamp(START));
        return id;
    }
    private Selection selection() {
        gate(); UUID driver = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_driver(id,driver_code,name,employment_status,duty_status,license_type_id,version,created_at,created_by,updated_at,updated_by) "
                + "VALUES (?,?,?,'ACTIVE','ON_DUTY',?,0,?,?,?,?)", driver, "SYNTHETIC_TMS_IT_D" + (++sequence), "SYNTHETIC_TEST_ONLY", licenseType,
                timestamp(START), admin, timestamp(START), admin);
        return new Selection(driver, vehicle(mainType), vehicle(trailerType));
    }
    private UUID vehicle(UUID type) {
        gate(); UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.fms_vehicle(id,plate_no,vehicle_type_id,capacity_ton,administrative_status,version,created_at,created_by,updated_at,updated_by) "
                + "VALUES (?,?,?,10,'AVAILABLE',0,?,?,?,?)", id, "SYN-D05-" + id.toString().substring(0, 12), type, timestamp(START), admin, timestamp(START), admin);
        return id;
    }
    private UUID task() {
        gate(); UUID customer = UUID.randomUUID(), order = UUID.randomUUID(), item = UUID.randomUUID(), id = UUID.randomUUID();
        jdbc.update("INSERT INTO logistics.crm_customer(id,customer_code,name,enabled,version,created_at,updated_at,created_by,updated_by) VALUES (?,?,?,true,0,?,?,?,?)",
                customer, "SYN-D05-" + customer.toString().substring(0, 12).toUpperCase(), "SYNTHETIC_TEST_ONLY", timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.order_core(id,company_scope,order_no,lifecycle_status,created_at,updated_at,created_by,updated_by) VALUES (?,?,?,'OPEN',?,?,?,?)",
                order, SCOPE, "SYN-D05-" + order, timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.tom_order(order_id,order_type,customer_id,customer_name,acceptance_status,version,shipping_present,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,'LOCAL',?,?,'ACCEPTED',0,false,?,?,?,?)", order, customer, "SYNTHETIC_TEST_ONLY", timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.cargo_item(id,order_id,client_ref,input_position,sequence,item_kind,package_qty,gross_weight,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,'synthetic_item',0,1,'CARGO',1,1,?,?,?,?)", item, order, timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.transport_task(id,task_no,order_id,item_id,client_ref,input_position,task_kind,pickup_name,pickup_address,delivery_name,delivery_address,contact_present,required_task,created_at,updated_at,created_by,updated_by) "
                + "VALUES (?,?,?,?,'synthetic_task',0,?,?,?,?,?,false,true,?,?,?,?)", id, "SYN-D05-" + id, order, item,
                utf8("SYNTHETIC_TMS_IT_D05"), utf8("SYNTHETIC_PICKUP"), utf8("SYNTHETIC_ADDRESS"), utf8("SYNTHETIC_DELIVERY"), utf8("SYNTHETIC_ADDRESS"), timestamp(START), timestamp(START), admin, admin);
        jdbc.update("INSERT INTO logistics.tms_task_dispatch(task_id,order_id,company_scope,order_no,task_no,source_order_version,generation) VALUES (?,?,?,?,?,0,0)",
                id, order, SCOPE, "SYN-D05-" + order, "SYN-D05-" + id);
        return id;
    }
    private static Timestamp timestamp(Instant value) { return Timestamp.from(value); }
    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
