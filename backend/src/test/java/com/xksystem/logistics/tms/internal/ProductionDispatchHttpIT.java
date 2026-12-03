package com.xksystem.logistics.tms.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xksystem.acceptance.d06.D06HttpConfiguration;
import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.support.MutableTestClock;
import com.xksystem.logistics.support.SyntheticDispatchPolicyConfiguration;
import com.xksystem.logistics.support.SyntheticEvidencePolicy;
import com.xksystem.logistics.support.SyntheticEvidenceStorage;
import com.xksystem.logistics.support.TlsTestSupport;
import com.xksystem.logistics.support.TomContract;
import com.xksystem.logistics.support.UpmsTestData;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.completion.CompletionPolicy;
import com.xksystem.logistics.tms.evidence.EvidenceStorage;
import com.xksystem.logistics.tms.evidence.ExecutionEvidencePolicy;
import com.xksystem.logistics.tms.execution.ExecutionPhase;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.security.UpmsSessions;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Real TLS/Session/CSRF → isolated bridge → D04/D05 → PostgreSQL integration.
 * Test-only policy and clock are not registered by the normal application.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({D06HttpConfiguration.class, ProductionDispatchHttpIT.Configuration.class,
        SyntheticDispatchPolicyConfiguration.class})
class ProductionDispatchHttpIT {
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse(
            "postgres:17.12-bookworm@sha256:1eff563f6c868b9b433566e9f3cf6e5c79fbd3b95bf70ec7277d376cdbfc50d7")
            .asCompatibleSubstituteFor("postgres")).withStartupAttempts(3).withDatabaseName("xk_logistics_e2e");

    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        TlsTestSupport.register(registry);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean("d06AcceptanceClock") MutableTestClock d06Clock() { return new MutableTestClock(); }

        @Bean @Primary ExecutionEvidencePolicy d06EvidencePolicy(DataSource source) throws SQLException {
            SyntheticEvidencePolicy.requireIsolatedDatabase(source);
            return new ExecutionEvidencePolicy() {
                public PolicyMode mode() { return PolicyMode.SYNTHETIC_TEST_ONLY; }
                public boolean canRead(TaskQueries.Source task, DriverQueries.Snapshot driver) {
                    return d06Scope(task, driver);
                }
                public Optional<Requirements> requirements(TaskQueries.Source task, DriverQueries.Snapshot driver,
                                                          ExecutionPhase phase) {
                    return d06Scope(task, driver) && (phase == ExecutionPhase.DEPARTED || phase == ExecutionPhase.IN_PROGRESS)
                            ? Optional.of(new Requirements(1, List.of("image/png"), 65536, 4096)) : Optional.empty();
                }
            };
        }

        @Bean @Primary EvidenceStorage d06EvidenceStorage(DataSource source) throws SQLException {
            return SyntheticEvidenceStorage.create(source);
        }

        @Bean @Primary CompletionPolicy d06CompletionPolicy(DataSource source) throws SQLException {
            SyntheticEvidencePolicy.requireIsolatedDatabase(source);
            return new CompletionPolicy() {
                public PolicyMode mode() { return PolicyMode.SYNTHETIC_TEST_ONLY; }
                public Optional<Requirements> requirements(TaskQueries.Source task, DriverQueries.Snapshot driver) {
                    return d06Scope(task, driver)
                            ? Optional.of(new Requirements("LATEST_AWAITING_TRANSITION", 1, List.of("image/png"), 65536, 4096, true))
                            : Optional.empty();
                }
            };
        }
        private static boolean d06Scope(TaskQueries.Source task, DriverQueries.Snapshot driver) {
            return task != null && task.pickupName() != null && task.pickupName().startsWith("D06")
                    && driver != null && driver.driverCode() != null && driver.driverCode().startsWith("D06-");
        }
    }

    private static final String VERSION = "SYNTHETIC_D06_V1";
    private static final String RULE = "SYNTHETIC_D06_INTERNAL_RULE";
    private static final List<String> RESULT_FIELDS = List.of("assignmentId", "taskId", "generation", "status", "policyVersion");
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource source;
    @Autowired PasswordEncoder encoder;
    @Autowired D06ProductionBridge bridge;
    @Autowired UpmsSessions sessions;
    @Autowired ApplicationContext context;
    @Autowired @Qualifier("d06AcceptanceClock") MutableTestClock acceptanceClock;
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<Browser> browsers = new ArrayList<>();
    private Account issuerAccount, ordinaryAccount, dispatcherAccount, driverAccount;
    private Browser issuer, ordinary, dispatcher, driverBrowser;
    private JsonNode driverA, driverB, driverC, mainA, mainB, trailerA, trailerB;
    private UUID mainType, trailerType, licenseType;
    private int sequence;

    @BeforeEach void realAccountsSourcesAndSeparateSyntheticPolicyClock() throws Exception {
        jdbc.execute("TRUNCATE TABLE d06_harness.issue_receipt");
        List<String> tables = jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' "
                + "AND tablename NOT IN ('flyway_schema_history','upms_lock','adm_dict_category','adm_dict_item') ORDER BY tablename", String.class);
        jdbc.execute("TRUNCATE TABLE " + String.join(",", tables.stream().map(name -> "logistics." + name).toList()));
        jdbc.update("DELETE FROM logistics.adm_dict_item WHERE NOT read_only");
        jdbc.update("UPDATE logistics.adm_dict_category SET enabled=true,version=0 WHERE NOT read_only");
        acceptanceClock.reset(); acceptanceClock.advance(Duration.between(acceptanceClock.instant(), Instant.now()));
        bridge.policies().setConfirmed(true); bridge.policies().setVersion(VERSION);
        bridge.policies().setWhitelistEnabled(true); bridge.policies().setRuleClass(ExceptionApprovalPolicy.RuleClass.INTERNAL);
        bridge.policies().setAssessmentOverride(null); bridge.policies().setFixedPairs(Set.of());
        bridge.setSnapshotObserver(null); bridge.setFailureObserver(null);
        sequence = 0;
        issuerAccount = account("d06-designated-", "ADMIN"); issuer = login(issuerAccount);
        ordinaryAccount = account("d06-admin-", "ADMIN"); ordinary = login(ordinaryAccount);
        dispatcherAccount = account("d06-dispatcher-", "DISPATCHER"); dispatcher = login(dispatcherAccount);
        driverAccount = account("d06-driver-", "DRIVER"); driverBrowser = login(driverAccount);
        mainType = dictionary("D06_IT_MAIN"); trailerType = dictionary("D06_IT_TRAILER");
        licenseType = dictionary("DRIVER_LICENSE_TYPE", "D06_IT_LICENSE");
        driverA = driver("D06-IT-A", driverAccount); driverB = driver("D06-IT-EX-B", null); driverC = driver("D06-IT-C", null);
        mainA = vehicle("D06-IT-MAIN-A", mainType); mainB = vehicle("D06-IT-MAIN-B", mainType);
        trailerA = vehicle("D06-IT-TRAILER-A", trailerType); trailerB = vehicle("D06-IT-TRAILER-B", trailerType);
        // These are explicit administratively enabled synthetic dictionary facts, never a legal qualification grant.
        assertThat(context.getBean(DriverQueries.class).findCurrent(uuid(driverA)).orElseThrow().licenseTypeEnabled()).isTrue();
    }

    @AfterEach void closeOnlyOwnedClientsAndRestoreTestCallbacks() throws Exception {
        bridge.setSnapshotObserver(null); bridge.setFailureObserver(null);
        for (Browser browser : browsers) browser.client.shutdownNow();
        for (Browser browser : browsers) assertThat(browser.client.awaitTermination(Duration.ofSeconds(5))).isTrue();
        browsers.clear();
    }

    @ParameterizedTest @ValueSource(strings = {"IMPORT", "EXPORT", "LOCAL"})
    void D06_HTTP01_realThreeOrderKindsUseNarrowProjectionThroughAssignReplacementAndRevoke(String type) throws Exception {
        UUID task = task(type);
        bridge.policies().setFixedPairs(Set.of(List.of(uuid(driverB), uuid(mainB), uuid(trailerB))));
        JsonNode recommendations = company(issuer.get(recommendations(task)), 200, "0000");
        shape(recommendations, List.of("generation", "policyVersion", "evaluatedAt", "truncated", "candidates"));
        assertThat(recommendations.get("generation").asLong()).isZero();
        assertThat(recommendations.get("policyVersion").asString()).isEqualTo(VERSION);
        assertThat(recommendations.get("candidates").size()).isGreaterThan(0);
        JsonNode firstRank = recommendations.get("candidates").get(0);
        assertThat(firstRank.get("driverId").asString()).isEqualTo(id(driverB));
        assertThat(firstRank.get("mainVehicleId").asString()).isEqualTo(id(mainB));
        assertThat(firstRank.get("trailerId").asString()).isEqualTo(id(trailerB));
        for (JsonNode candidate : recommendations.get("candidates")) {
            shape(candidate, List.of("driverId", "mainVehicleId", "trailerId", "driverVersion", "mainVersion", "trailerVersion", "rank", "reasons"));
            assertThat(candidate.get("rank").asInt()).isBetween(1, 100);
        }
        JsonNode assigned = confirm(dispatcher, task, 0, driverA, mainA, trailerA, null, key());
        result(assigned, task, 1, "ASSIGNED");
        assertThat(effectiveReservations()).isEqualTo(3);
        JsonNode approval = issue(task, 1, driverB, mainB, trailerB, key());
        assertThat(count("tms_reassignment_approval_binding")).isEqualTo(1);
        JsonNode reassigned = company(dispatcher.write("POST", reassignPath(assignment(assigned)),
                reassign(1, driverB, mainB, trailerB, approvalId(approval)), key()), 200, "0000");
        result(reassigned, task, 2, "ASSIGNED");
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(effectiveReservations()).isEqualTo(3);
        JsonNode revoked = company(dispatcher.write("POST", revokePath(assignment(reassigned)),
                fields("expectedGeneration", 2, "reason", "D06 synthetic revoke"), key()), 200, "0000");
        result(revoked, task, 3, "REVOKED");
        assertThat(effectiveReservations()).isZero();
        assertThat(count("tms_production_dispatch_command")).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_dispatch_event WHERE task_id=?", Long.class, task)).isEqualTo(3);
    }

    @Test void D06_HTTP02_realRolesSessionAndHeaderOnlyCsrfRejectWithoutAnyBusinessWrites() throws Exception {
        UUID task = task("LOCAL"); Browser anonymous = browser();
        var before = mutationState();
        company(anonymous.get(recommendations(task)), 401, "E0401");
        company(driverBrowser.get(recommendations(task)), 403, "E0403");
        for (Browser forbidden : List.of(driverBrowser, ordinary, dispatcher)) {
            var response = forbidden.write("POST", issuePath(task), issueBody(0, driverB, mainA, trailerA), key());
            if (forbidden == driverBrowser || forbidden == dispatcher) company(response, 403, "E0403");
            else error(response, 403, "NOT_DESIGNATED_ADMIN");
        }
        company(issuer.send("POST", confirmPath(task), json.writeValueAsString(confirmBody(0, driverA, mainA, trailerA, null)), key(), null), 403, "E0403");
        String token = issuer.csrf();
        company(issuer.send("POST", confirmPath(task), json.writeValueAsString(confirmBody(0, driverA, mainA, trailerA, null)), key(), token + "invalid"), 403, "E0403");
        assertThat(mutationState()).isEqualTo(before);
        assertThat(context.getBean("clock", Clock.class)).isNotSameAs(acceptanceClock);
    }

    @Test void D06_HTTP03_strictBodyAndQueryGrammarCannotSupplyClientQualificationOrApproverGrants() throws Exception {
        UUID task = task("LOCAL"); var before = mutationState();
        for (String field : List.of("qualified", "actorId", "policyDigest", "sourceVersion", "lifetime", "recommended")) {
            var body = confirmBody(0, driverA, mainA, trailerA, null); body.put(field, true);
            company(issuer.write("POST", confirmPath(task), body, key()), 400, "E0400");
        }
        for (String limit : List.of("0", "101", "1.5", "bad"))
            company(issuer.get(recommendations(task) + "?limit=" + limit), 400, "E0400");
        company(issuer.get(recommendations(task) + "?actorId=" + issuerAccount.id()), 400, "E0400");
        for (String raw : List.of("{}", "[]", "null", "{\"expectedGeneration\":0,\"expectedGeneration\":1}"))
            company(issuer.send("POST", confirmPath(task), raw, key(), issuer.csrf()), 400, "E0400");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP04_recommendationIsZeroDmlAndDoesNotMintAnyApprovalOrCommand() throws Exception {
        UUID task = task("LOCAL"); var before = mutationState();
        company(issuer.get(recommendations(task)), 200, "0000");
        assertThat(mutationState()).isEqualTo(before);
        assertThat(count("tms_exception_approval")).isZero(); assertThat(count("tms_production_dispatch_command")).isZero();
    }

    @Test void D06_HTTP05_generationAndMasterVersionsBelongToOneActualReadOnlyRepeatableReadSnapshot() throws Exception {
        UUID task = task("LOCAL"); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var readOnly = new AtomicReference<String>(); var isolation = new AtomicReference<String>();
        bridge.setSnapshotObserver(() -> {
            readOnly.set(jdbc.queryForObject("SELECT current_setting('transaction_read_only')", String.class));
            isolation.set(jdbc.queryForObject("SELECT current_setting('transaction_isolation')", String.class));
            entered.countDown(); await(release);
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = pool.submit(() -> issuer.get(recommendations(task)));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            jdbc.update("UPDATE logistics.fms_vehicle SET version=version+1 WHERE id=?", uuid(mainA));
            release.countDown();
            JsonNode result = company(pending.get(20, TimeUnit.SECONDS), 200, "0000");
            assertThat(readOnly.get()).isEqualTo("on"); assertThat(isolation.get()).isEqualTo("repeatable read");
            boolean observedMain = false;
            for (JsonNode candidate : result.get("candidates")) if (candidate.get("mainVehicleId").asString().equals(id(mainA))) {
                observedMain = true; assertThat(candidate.get("mainVersion").asLong()).isZero();
            }
            assertThat(observedMain).isTrue();
            assertThat(jdbc.queryForObject("SELECT version FROM logistics.fms_vehicle WHERE id=?", Long.class, uuid(mainA))).isEqualTo(1);
            assertThat(result.get("generation").asLong()).isZero();
        } finally { release.countDown(); bridge.setSnapshotObserver(null); }
    }

    @Test void D06_HTTP06_issueReplaysItsOriginalDurableApprovalWithoutRenewingExpiredCredential() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = issueBody(0, driverB, mainA, trailerA);
        var first = issuer.write("POST", issuePath(task), body, requestKey); JsonNode issued = company(first, 200, "0000");
        acceptanceClock.advance(Duration.ofHours(25)); bridge.policies().setVersion("SYNTHETIC_D06_V2");
        var before = mutationState();
        var replay = issuer.write("POST", issuePath(task), body, requestKey);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(replay.headers().firstValue("Idempotency-Replayed")).contains("true");
        assertThat(company(replay, 200, "0000")).isEqualTo(issued);
        assertThat(issued.get("policyVersion").asString()).isEqualTo(VERSION);
        assertThat(mutationState()).isEqualTo(before);
        bridge.policies().setVersion(VERSION);
        error(dispatcher.write("POST", confirmPath(task), confirmBody(0, driverB, mainA, trailerA, approvalId(issued)), key()), 409, "APPROVAL_EXPIRED");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP07_issueKeyBodyActorAndCanonicalPathScopesNeverReturnAnotherGrant() throws Exception {
        UUID firstTask = task("LOCAL"), secondTask = task("LOCAL"); String requestKey = key();
        var body = issueBody(0, driverB, mainA, trailerA); issue(firstTask, 0, driverB, mainA, trailerA, requestKey);
        var changed = new LinkedHashMap<>(body); changed.put("reason", "D06 genuinely different reason"); var before = mutationState();
        error(issuer.write("POST", issuePath(firstTask), changed, requestKey), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(mutationState()).isEqualTo(before);
        JsonNode otherPath = company(issuer.write("POST", issuePath(secondTask), body, requestKey), 200, "0000");
        assertThat(otherPath.get("taskId").asString()).isEqualTo(secondTask.toString());
        Browser otherIssuer = login(account("d06-designated-", "ADMIN"));
        JsonNode otherActor = company(otherIssuer.write("POST", issuePath(firstTask), body, requestKey), 200, "0000");
        assertThat(otherActor.get("approvalId")).isNotEqualTo(otherPath.get("approvalId"));
        assertThat(harnessReceipts()).isEqualTo(3);
    }

    @Test void D06_HTTP08_cachedIssueStillNeedsFreshDesignationWhitelistAndCurrentSession() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = issueBody(0, driverB, mainA, trailerA);
        JsonNode issued = company(issuer.write("POST", issuePath(task), body, requestKey), 200, "0000"); var before = mutationState();
        // Exercise removal from the typed INTERNAL whitelist while the policy remains confirmed and nonempty.
        // This is adverse fixture data, not an approved customer policy revision or an added exception grant.
        bridge.policies().setRuleClass(ExceptionApprovalPolicy.RuleClass.UNKNOWN);
        var revokedRuleSnapshot = bridge.policies().approvalSnapshot();
        assertThat(revokedRuleSnapshot.confirmed()).isTrue();
        assertThat(revokedRuleSnapshot.whitelist()).containsEntry(RULE, ExceptionApprovalPolicy.RuleClass.UNKNOWN);
        error(issuer.write("POST", issuePath(task), body, requestKey), 409, "RULE_NOT_APPROVED");
        error(dispatcher.write("POST", confirmPath(task), confirmBody(0, driverB, mainA, trailerA, approvalId(issued)), key()), 409, "RULE_NOT_APPROVED");
        bridge.policies().setRuleClass(ExceptionApprovalPolicy.RuleClass.INTERNAL);
        jdbc.update("UPDATE logistics.upms_account SET username=? WHERE id=?", "d06-admin-now-undesignated-" + key().substring(0, 8), issuerAccount.id());
        error(issuer.write("POST", issuePath(task), body, requestKey), 403, "NOT_DESIGNATED_ADMIN");
        assertThat(mutationState()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings = {"LEGAL", "SAFETY", "UNKNOWN"})
    void D06_HTTP09_legalSafetyAndUnknownQualificationsCannotBeWaivedOrConfirmed(String failure) throws Exception {
        UUID task = task("LOCAL"); JsonNode invalidDriver = driver("D06-IT-" + failure + "-D", null); var before = mutationState();
        error(dispatcher.write("POST", confirmPath(task), confirmBody(0, invalidDriver, mainA, trailerA, null), key()), 409, "NON_WAIVABLE");
        error(issuer.write("POST", issuePath(task), issueBody(0, invalidDriver, mainA, trailerA), key()), 409, "NON_WAIVABLE");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP10_unconfirmedPolicyRefusesFreshCommandsAndEvenMatchingSuccessfulReceipt() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = confirmBody(0, driverA, mainA, trailerA, null);
        company(dispatcher.write("POST", confirmPath(task), body, requestKey), 200, "0000"); var before = mutationState();
        bridge.policies().setConfirmed(false);
        error(dispatcher.write("POST", confirmPath(task), body, requestKey), 409, "POLICY_NOT_CONFIRMED");
        error(issuer.write("POST", issuePath(task), issueBody(1, driverB, mainB, trailerB), key()), 409, "POLICY_NOT_CONFIRMED");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP11_qualificationPolicyAndSourceVersionsAreRecheckedAtManualConfirmation() throws Exception {
        UUID task = task("LOCAL"); company(issuer.get(recommendations(task)), 200, "0000");
        var body = confirmBody(0, driverA, mainA, trailerA, null);
        bridge.policies().setAssessmentOverride(new ExceptionApprovalPolicy.Assessment(ExceptionApprovalPolicy.Status.VERIFIED,
                ExceptionApprovalPolicy.Status.VERIFIED, ExceptionApprovalPolicy.Status.UNKNOWN, Set.of()));
        error(dispatcher.write("POST", confirmPath(task), body, key()), 409, "NON_WAIVABLE");
        bridge.policies().setAssessmentOverride(null); bridge.policies().setVersion("SYNTHETIC_D06_V2");
        error(dispatcher.write("POST", confirmPath(task), body, key()), 409, "CONTEXT_MISMATCH");
        bridge.policies().setVersion(VERSION);
        jdbc.update("UPDATE logistics.tom_order SET version=version+1 WHERE order_id=(SELECT order_id FROM logistics.tms_task_dispatch WHERE task_id=?)", task);
        var changedSource = mutationState();
        error(issuer.get(recommendations(task)), 409, "INVALID_STATE");
        error(dispatcher.write("POST", confirmPath(task), body, key()), 409, "INVALID_STATE");
        assertThat(mutationState()).isEqualTo(changedSource);
        // The only earlier deliberate mutation was the source-version fixture above.
        assertThat(count("tms_production_dispatch_command")).isZero();
    }

    @Test void D06_HTTP12_approvalCannotSurviveChangedResourceVersionOrCrossTaskResourceContext() throws Exception {
        UUID task = task("LOCAL"), otherTask = task("LOCAL"); JsonNode approved = issue(task, 0, driverB, mainA, trailerA, key());
        var before = mutationState();
        error(dispatcher.write("POST", confirmPath(otherTask), confirmBody(0, driverB, mainA, trailerA, approvalId(approved)), key()), 409, "CONTEXT_MISMATCH");
        error(dispatcher.write("POST", confirmPath(task), confirmBody(0, driverB, mainB, trailerA, approvalId(approved)), key()), 409, "CONTEXT_MISMATCH");
        assertThat(mutationState()).isEqualTo(before);
        jdbc.update("UPDATE logistics.fms_vehicle SET version=version+1 WHERE id=?", uuid(mainA)); before = mutationState();
        error(dispatcher.write("POST", confirmPath(task), confirmBody(0, driverB, mainA, trailerA, approvalId(approved)), key()), 409, "CONTEXT_MISMATCH");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP13_externalOccupationAndStaleGenerationNeverChangeExistingAllocation() throws Exception {
        UUID task = task("LOCAL"), competing = task("LOCAL");
        JsonNode first = confirm(dispatcher, task, 0, driverA, mainA, trailerA, null, key()); var before = mutationState();
        error(dispatcher.write("POST", confirmPath(competing), confirmBody(0, driverA, mainB, trailerB, null), key()), 409, "RESOURCE_OCCUPIED");
        error(dispatcher.write("POST", revokePath(assignment(first)), fields("expectedGeneration", 0, "reason", "D06 stale"), key()), 409, "VERSION_CONFLICT");
        company(dispatcher.write("POST", reassignPath(assignment(first)), reassign(1, driverA, mainA, trailerA, null), key()), 400, "E0400");
        assertThat(mutationState()).isEqualTo(before); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void D06_HTTP14_concurrentSameCommandKeyCommitsOnceAndReplaysOriginalBody() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = confirmBody(0, driverA, mainA, trailerA, null);
        List<HttpResponse<String>> replies = race(() -> dispatcher.write("POST", confirmPath(task), body, requestKey),
                () -> dispatcher.write("POST", confirmPath(task), body, requestKey));
        assertThat(replies).allSatisfy(reply -> company(reply, 200, "0000"));
        assertThat(replies.get(0).body()).isEqualTo(replies.get(1).body());
        assertThat(replies.stream().filter(reply -> reply.headers().firstValue("Idempotency-Replayed").orElseThrow().equals("false")).count()).isEqualTo(1);
        assertThat(count("tms_production_dispatch_command")).isEqualTo(1); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void D06_HTTP15_concurrentTasksCannotShareDriverOrVehicleNamespace() throws Exception {
        UUID one = task("LOCAL"), two = task("LOCAL");
        List<HttpResponse<String>> replies = race(() -> dispatcher.write("POST", confirmPath(one), confirmBody(0, driverA, mainA, trailerA, null), key()),
                () -> dispatcher.write("POST", confirmPath(two), confirmBody(0, driverA, mainB, trailerB, null), key()));
        assertOneSuccessAndReason(replies, "RESOURCE_OCCUPIED");
        assertThat(count("tms_production_dispatch_command")).isEqualTo(1); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void D06_HTTP16_concurrentIssueSameKeyPersistsExactlyOneApprovalAndHarnessReceipt() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = issueBody(0, driverB, mainA, trailerA);
        List<HttpResponse<String>> replies = race(() -> issuer.write("POST", issuePath(task), body, requestKey),
                () -> issuer.write("POST", issuePath(task), body, requestKey));
        assertThat(replies).allSatisfy(reply -> company(reply, 200, "0000"));
        assertThat(replies.get(0).body()).isEqualTo(replies.get(1).body());
        assertThat(count("tms_exception_approval")).isEqualTo(1); assertThat(harnessReceipts()).isEqualTo(1);
    }

    @Test void D06_HTTP17_concurrentConsumersCommitOneAssignmentAndNeverConsumeTwice() throws Exception {
        UUID task = task("LOCAL"); JsonNode approval = issue(task, 0, driverB, mainA, trailerA, key());
        var body = confirmBody(0, driverB, mainA, trailerA, approvalId(approval));
        List<HttpResponse<String>> replies = race(() -> dispatcher.write("POST", confirmPath(task), body, key()),
                () -> issuer.write("POST", confirmPath(task), body, key()));
        assertOneSuccessAndReason(replies, "VERSION_CONFLICT");
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(count("tms_production_dispatch_command")).isEqualTo(1); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void D06_HTTP18_concurrentReplacementOfSameOldAssignmentHasOneAtomicWinner() throws Exception {
        UUID task = task("LOCAL"); JsonNode first = confirm(dispatcher, task, 0, driverA, mainA, trailerA, null, key());
        JsonNode approval = issue(task, 1, driverB, mainB, trailerB, key()); var body = reassign(1, driverB, mainB, trailerB, approvalId(approval));
        List<HttpResponse<String>> replies = race(() -> dispatcher.write("POST", reassignPath(assignment(first)), body, key()),
                () -> issuer.write("POST", reassignPath(assignment(first)), body, key()));
        assertOneSuccessAndReason(replies, "VERSION_CONFLICT");
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1);
        assertThat(count("tms_production_dispatch_command")).isEqualTo(2); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void D06_HTTP19_lateHarnessReceiptFailureRollsBackRealReplacementApprovalAndBinding() throws Exception {
        UUID task = task("LOCAL"); confirm(dispatcher, task, 0, driverA, mainA, trailerA, null, key());
        String requestKey = key(); var body = issueBody(1, driverB, mainB, trailerB); var before = mutationState();
        var observed = new AtomicReference<Throwable>(); bridge.setFailureObserver(observed::set);
        lateFailure("d06_harness", "issue_receipt");
        try { error(issuer.write("POST", issuePath(task), body, requestKey), 500, "WRITE_FAILED"); }
        finally { dropLateFailure("d06_harness", "issue_receipt"); }
        assertSQLException(observed.get(), "23514", "D06_SYNTHETIC_LATE_RECEIPT_FAILURE");
        assertThat(mutationState()).isEqualTo(before);
        company(issuer.write("POST", issuePath(task), body, requestKey), 200, "0000");
        assertThat(count("tms_exception_approval")).isEqualTo(1);
        assertThat(count("tms_reassignment_approval_binding")).isEqualTo(1); assertThat(harnessReceipts()).isEqualTo(1);
    }

    @Test void D06_HTTP20_lateD05ReceiptFailureRestoresOldReleaseConsumptionAndExactRetry() throws Exception {
        UUID task = task("LOCAL"); JsonNode first = confirm(dispatcher, task, 0, driverA, mainA, trailerA, null, key());
        JsonNode approval = issue(task, 1, driverB, mainB, trailerB, key()); String requestKey = key();
        var body = reassign(1, driverB, mainB, trailerB, approvalId(approval)); var before = mutationState();
        var observed = new AtomicReference<Throwable>(); bridge.setFailureObserver(observed::set);
        lateFailure("logistics", "tms_production_dispatch_command");
        try { error(dispatcher.write("POST", reassignPath(assignment(first)), body, requestKey), 500, "WRITE_FAILED"); }
        finally { dropLateFailure("logistics", "tms_production_dispatch_command"); }
        assertSQLException(observed.get(), "23514", "D06_SYNTHETIC_LATE_RECEIPT_FAILURE");
        assertThat(mutationState()).isEqualTo(before); assertThat(effectiveReservations()).isEqualTo(3);
        company(dispatcher.write("POST", reassignPath(assignment(first)), body, requestKey), 200, "0000");
        assertThat(count("tms_production_dispatch_command")).isEqualTo(2);
        assertThat(count("tms_exception_approval_consumption")).isEqualTo(1); assertThat(effectiveReservations()).isEqualTo(3);
    }

    @Test void D06_HTTP21_realApprovalLockWaitReadsExpiryAfterWaitingAndRollsBackOldRelease() throws Exception {
        UUID task = task("LOCAL"); JsonNode first = confirm(dispatcher, task, 0, driverA, mainA, trailerA, null, key());
        JsonNode approval = issue(task, 1, driverB, mainB, trailerB, key()); var before = mutationState();
        String token = dispatcher.csrf(); String raw = json.writeValueAsString(reassign(1, driverB, mainB, trailerB, approvalId(approval)));
        try (Connection blocker = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.prepareStatement("SELECT id FROM logistics.tms_exception_approval WHERE id=? FOR UPDATE")) {
                statement.setObject(1, UUID.fromString(approvalId(approval))); statement.executeQuery().close();
            }
            var pending = pool.submit(() -> dispatcher.send("POST", reassignPath(assignment(first)), raw, key(), token));
            try { awaitLock("tms_exception_approval"); acceptanceClock.advance(Duration.ofHours(25)); }
            finally { blocker.rollback(); }
            error(pending.get(20, TimeUnit.SECONDS), 409, "APPROVAL_EXPIRED");
        }
        assertThat(mutationState()).isEqualTo(before); assertThat(effectiveReservations()).isEqualTo(3);
        company(dispatcher.get("/auth/me"), 200, "0000");
    }

    @Test void D06_HTTP22_inflightOriginalSessionRevocationCannotBeRevivedAfterCanonicalLockWait() throws Exception {
        UUID task = task("LOCAL"); var before = mutationState(); String token = dispatcher.csrf();
        String raw = json.writeValueAsString(confirmBody(0, driverA, mainA, trailerA, null));
        try (Connection blocker = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) { statement.executeQuery("SELECT id FROM logistics.upms_lock WHERE id=1 FOR UPDATE").close(); }
            var pending = pool.submit(() -> dispatcher.send("POST", confirmPath(task), raw, key(), token));
            try { awaitLock("upms_lock"); sessions.revoke(dispatcherAccount.id()); }
            finally { blocker.rollback(); }
            company(pending.get(20, TimeUnit.SECONDS), 401, "E0401");
        }
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP23_originalCommandBytesStayHistoricalAndFreshRoleIsRequiredForReplay() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = confirmBody(0, driverA, mainA, trailerA, null);
        var first = dispatcher.write("POST", confirmPath(task), body, requestKey); JsonNode original = company(first, 200, "0000");
        company(issuer.write("POST", revokePath(assignment(original)), fields("expectedGeneration", 1, "reason", "D06 revoke before historical replay"), key()), 200, "0000");
        bridge.policies().setVersion("SYNTHETIC_D06_V2"); var before = mutationState();
        var replay = dispatcher.write("POST", confirmPath(task), body, requestKey);
        assertThat(replay.body()).isEqualTo(first.body()); result(company(replay, 200, "0000"), task, 1, "ASSIGNED");
        assertThat(mutationState()).isEqualTo(before);
        String currentToken = dispatcher.csrf();
        // Keep authentication/CSRF valid: this refusal must come from the current persisted role.
        jdbc.update("UPDATE logistics.upms_account SET role='DRIVER',version=version+1 WHERE id=?", dispatcherAccount.id());
        company(dispatcher.send("POST", confirmPath(task), json.writeValueAsString(body), requestKey, currentToken), 403, "E0403");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP24_immutableHarnessReceiptAndProductionLedgerRejectUpdateDelete() throws Exception {
        UUID task = task("LOCAL"); JsonNode approval = issue(task, 0, driverB, mainA, trailerA, key());
        confirm(dispatcher, task, 0, driverB, mainA, trailerA, approvalId(approval), key()); var before = mutationState();
        assertSqlState(() -> jdbc.update("DELETE FROM d06_harness.issue_receipt"), "55000");
        assertSqlState(() -> jdbc.update("DELETE FROM logistics.tms_production_dispatch_command"), "23503");
        assertSqlState(() -> jdbc.update("DELETE FROM logistics.tms_dispatch_event"), "P0001");
        assertSqlState(() -> jdbc.update("UPDATE d06_harness.issue_receipt SET request_hash=repeat('0',64)"), "55000");
        assertThat(mutationState()).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void D06_HTTP25_realV13CompletionReleasesD05ResourcesWithoutRewritingDispatchLedger(boolean withTrailer) throws Exception {
        UUID task = task("LOCAL"); JsonNode selectedTrailer = withTrailer ? trailerA : null; String managerKey = key();
        var managerBody = confirmBody(0, driverA, mainA, selectedTrailer, null);
        var managerResponse = dispatcher.write("POST", confirmPath(task), managerBody, managerKey);
        JsonNode assigned = company(managerResponse, 200, "0000"); String assignment = assignment(assigned);
        Map<String, String> dispatchBefore = immutableDispatchState();
        String path = "/tms/my-tasks/" + assignment;
        company(driverBrowser.write("POST", path + "/depart", fields("expectedVersion", 0), key()), 200, "0000");
        JsonNode departurePhoto = company(driverBrowser.upload(path + "/evidence", png(0xff123456), 1, key()), 200, "0000");
        company(driverBrowser.write("POST", path + "/progress", fields("expectedVersion", 1, "targetPhase", "IN_PROGRESS", "evidenceIds", List.of(id(departurePhoto))), key()), 200, "0000");
        JsonNode arrivalPhoto = company(driverBrowser.upload(path + "/evidence", png(0xff654321), 2, key()), 200, "0000");
        company(driverBrowser.write("POST", path + "/progress", fields("expectedVersion", 2, "targetPhase", "AWAITING_COMPLETION", "evidenceIds", List.of(id(arrivalPhoto))), key()), 200, "0000");
        String completionKey = key(); var completeBody = fields("expectedVersion", 3, "evidenceIds", List.of(id(arrivalPhoto)), "confirmSafeRelease", true);
        var completeResponse = driverBrowser.write("POST", path + "/complete", completeBody, completionKey);
        JsonNode completed = company(completeResponse, 200, "0000");
        assertThat(completed.get("execution").get("phase").asString()).isEqualTo("COMPLETED");
        assertThat(effectiveReservations()).isZero(); assertThat(count("tms_completion")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE assignment_id=? "
                + "AND completion_id IS NOT NULL AND released_at IS NULL AND release_reason IS NULL", Long.class, UUID.fromString(assignment))).isEqualTo(withTrailer ? 3 : 2);
        assertThat(immutableDispatchState()).isEqualTo(dispatchBefore);
        var historicDispatch = dispatcher.write("POST", confirmPath(task), managerBody, managerKey);
        assertThat(historicDispatch.body()).isEqualTo(managerResponse.body());
        assertThat(company(driverBrowser.write("POST", path + "/complete", completeBody, completionKey), 200, "0000")).isEqualTo(completed);
        // Completion's effective release really permits another D05 assignment.
        UUID reuse = task("LOCAL"); confirm(dispatcher, reuse, 0, driverA, mainA, selectedTrailer, null, key());
        assertThat(effectiveReservations()).isEqualTo(withTrailer ? 3 : 2);
        assertThat(company(driverBrowser.get(path + "/completion"), 200, "0000").get("completion")).isEqualTo(completed.get("completion"));
        company(driverBrowser.get(path), 404, "E0404");
        assertThat(immutableDispatchState().get("tms_production_dispatch_command")).isNotEqualTo(dispatchBefore.get("tms_production_dispatch_command"));
    }

    @Test void D06_HTTP26_genuineV1HistoricalReceiptRemainsReplayableButNewV1WritesAreFenced() throws Exception {
        JsonNode legacyDriver = driver("SYNTHETIC_TMS_IT_D99", null);
        UUID legacyType = dictionary("SYNTHETIC_TMS_IT_MAIN"); JsonNode legacyVehicle = vehicle("SYN-V1-" + sequence++, legacyType);
        UUID task = task("LOCAL"); String legacyKey = key();
        var legacyBody = fields("expectedGeneration", 0, "driverId", id(legacyDriver), "mainVehicleId", id(legacyVehicle), "trailerId", null);
        var original = issuer.write("POST", "/tms/tasks/" + task + "/dispatch", legacyBody, legacyKey);
        JsonNode legacy = company(original, 200, "0000");
        company(issuer.write("POST", "/tms/dispatches/" + legacy.get("assignment").get("id").asString() + "/revoke",
                fields("expectedGeneration", 1, "reason", "D06 genuine legacy release"), key()), 200, "0000");
        confirm(dispatcher, task, 2, driverA, mainA, trailerA, null, key()); var before = mutationState();
        assertThat(company(issuer.write("POST", "/tms/tasks/" + task + "/dispatch", legacyBody, legacyKey), 200, "0000")).isEqualTo(legacy);
        error(issuer.write("POST", "/tms/tasks/" + task + "/dispatch", fields("expectedGeneration", 3,
                "driverId", id(legacyDriver), "mainVehicleId", id(legacyVehicle), "trailerId", null), key()), 409, "PROTECTED_RELATION");
        assertThat(mutationState()).isEqualTo(before);
    }

    @Test void D06_HTTP27_cachedIssueRechecksOriginalSessionAfterActualCanonicalLockWait() throws Exception {
        UUID task = task("LOCAL"); String requestKey = key(); var body = issueBody(0, driverB, mainA, trailerA);
        company(issuer.write("POST", issuePath(task), body, requestKey), 200, "0000");
        var before = mutationState(); String savedToken = issuer.csrf(); String originalBody = json.writeValueAsString(body);
        try (Connection blocker = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) { statement.executeQuery("SELECT id FROM logistics.upms_lock WHERE id=1 FOR UPDATE").close(); }
            var pending = pool.submit(() -> issuer.send("POST", issuePath(task), originalBody, requestKey, savedToken));
            try { awaitLock("upms_lock"); sessions.revoke(issuerAccount.id()); }
            finally { blocker.rollback(); }
            company(pending.get(20, TimeUnit.SECONDS), 401, "E0401");
        }
        assertThat(mutationState()).isEqualTo(before); assertThat(harnessReceipts()).isEqualTo(1);
    }

    @Test void D06_HTTP28_wrongActualDatabaseRefusesSyntheticPolicyBeforeAnyHarnessSchemaWrite() throws Exception {
        String database = "d06_wrong_" + key().replace("-", "");
        try (Connection connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
        try {
            String alternateUrl = postgres.getJdbcUrl().replace("/xk_logistics_e2e", "/" + database);
            var alternateSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(alternateUrl,
                    postgres.getUsername(), postgres.getPassword());
            var alternateJdbc = new JdbcTemplate(alternateSource);
            assertThatThrownBy(() -> new D06SyntheticPolicies(alternateJdbc)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("D06 synthetic acceptance requires the actual isolated database");
            assertThat(alternateJdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname='d06_harness'", Long.class)).isZero();
            assertThat(alternateJdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname='logistics'", Long.class)).isZero();
        } finally {
            try (Connection connection = source.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database + " WITH (FORCE)");
            }
        }
    }

    private Account account(String prefix, String role) throws Exception {
        String username = prefix + key().substring(0, 10), password = UpmsTestData.password();
        try (Connection connection = source.getConnection()) {
            return new Account(UpmsTestData.insert(connection, encoder, username, role, password, false, Instant.now()), username, password);
        }
    }
    private Browser browser() { var browser = new Browser(); browsers.add(browser); return browser; }
    private Browser login(Account account) throws Exception {
        Browser browser = browser(); company(browser.write("POST", "/auth/login", fields("username", account.username(), "password", account.password()), null), 200, "0000"); return browser;
    }
    private UUID dictionary(String code) throws Exception { return dictionary("VEHICLE_TYPE", code); }
    private UUID dictionary(String categoryCode, String code) throws Exception {
        UUID category = null;
        for (JsonNode item : company(issuer.get("/adm/categories?size=100"), 200, "0000").get("content"))
            if (item.get("code").asString().equals(categoryCode)) category = uuid(item);
        assertThat(category).isNotNull();
        return uuid(company(issuer.write("POST", "/adm/categories/" + category + "/items", fields("code", code,
                "label", "D06 synthetic category", "enabled", true, "sortOrder", ++sequence), null), 201, "0000"));
    }
    private JsonNode driver(String code, Account account) throws Exception {
        return company(issuer.write("POST", "/fms/drivers", fields("driverCode", code, "name", "D06 synthetic driver",
                "dutyStatus", "ON_DUTY", "licenseType", licenseType.toString(), "accountId", account == null ? null : account.id().toString()), null), 201, "0000");
    }
    private JsonNode vehicle(String plate, UUID type) throws Exception {
        return company(issuer.write("POST", "/fms/vehicles", fields("plateNo", plate, "vehicleType", type.toString(), "capacityTon", "12.3400"), null), 201, "0000");
    }
    private UUID task(String type) throws Exception {
        JsonNode customer = company(issuer.write("POST", "/crm/customers", fields("customerCode", "D06-IT-" + key().toUpperCase(java.util.Locale.ROOT),
                "name", "D06 synthetic customer"), null), 201, "0000");
        ObjectNode draft = (ObjectNode) TomContract.example("graphCases", "DEMO-" + type + "-CONTRACT").get("draft").deepCopy();
        draft.put("customerId", id(customer));
        draft.put("remark", "D06 internal full source must never enter the narrow v2 result");
        for (JsonNode raw : draft.get("tasks")) ((ObjectNode) raw).put("taskKind", "SYNTHETIC_TMS_IT_" + raw.get("clientRef").asString()).put("pickupName", "D06 synthetic pickup");
        JsonNode created = tom(issuer.write("POST", "/orders", draft, key()), 201);
        JsonNode accepted = tom(issuer.write("POST", "/orders/" + id(created) + "/accept", fields("expectedVersion", 0), key()), 200);
        for (JsonNode item : accepted.get("tasks")) if (item.get("predecessorRefs").isEmpty()) return uuid(item);
        throw new AssertionError("D06 synthetic order requires a first task");
    }
    private JsonNode issue(UUID task, long generation, JsonNode driver, JsonNode main, JsonNode trailer, String requestKey) throws Exception {
        JsonNode result = company(issuer.write("POST", issuePath(task), issueBody(generation, driver, main, trailer), requestKey), 200, "0000");
        shape(result, List.of("approvalId", "taskId", "generation", "policyVersion", "expiresAt")); return result;
    }
    private JsonNode confirm(Browser browser, UUID task, long generation, JsonNode driver, JsonNode main, JsonNode trailer, String approval, String requestKey) throws Exception {
        return company(browser.write("POST", confirmPath(task), confirmBody(generation, driver, main, trailer, approval), requestKey), 200, "0000");
    }
    private Map<String, Object> confirmBody(long generation, JsonNode driver, JsonNode main, JsonNode trailer, String approval) {
        return fields("expectedGeneration", generation, "driverId", id(driver), "mainVehicleId", id(main), "trailerId", trailer == null ? null : id(trailer), "policyVersion", VERSION, "approvalId", approval);
    }
    private Map<String, Object> issueBody(long generation, JsonNode driver, JsonNode main, JsonNode trailer) {
        var result = confirmBody(generation, driver, main, trailer, null); result.remove("approvalId");
        result.put("ruleCodes", List.of(RULE)); result.put("reason", "D06 synthetic internal-rule approval"); return result;
    }
    private Map<String, Object> reassign(long generation, JsonNode driver, JsonNode main, JsonNode trailer, String approval) {
        var result = confirmBody(generation, driver, main, trailer, approval); result.put("reason", "D06 synthetic manual replacement"); return result;
    }
    private String issuePath(UUID task) { return "/api/v2/tms/tasks/" + task + "/dispatch-exceptions"; }
    private String confirmPath(UUID task) { return "/api/v2/tms/tasks/" + task + "/dispatch-confirmations"; }
    private String recommendations(UUID task) { return "/api/v2/tms/tasks/" + task + "/recommendations"; }
    private String reassignPath(String assignment) { return "/api/v2/tms/dispatches/" + assignment + "/reassign"; }
    private String revokePath(String assignment) { return "/api/v2/tms/dispatches/" + assignment + "/revoke"; }
    private String assignment(JsonNode result) { return result.get("assignmentId").asString(); }
    private String approvalId(JsonNode result) { return result.get("approvalId").asString(); }
    private String id(JsonNode value) { return value.get("id").asString(); }
    private UUID uuid(JsonNode value) { return UUID.fromString(id(value)); }
    private String key() { return UUID.randomUUID().toString(); }
    private static Map<String, Object> fields(Object... pairs) {
        var result = new LinkedHashMap<String, Object>();
        for (int index = 0; index < pairs.length; index += 2) result.put((String) pairs[index], pairs[index + 1]);
        return result;
    }
    private void result(JsonNode result, UUID task, long generation, String status) {
        shape(result, RESULT_FIELDS); assertThat(result.get("taskId").asString()).isEqualTo(task.toString());
        assertThat(result.get("generation").asLong()).isEqualTo(generation); assertThat(result.get("status").asString()).isEqualTo(status);
        assertThat(result.get("policyVersion").asString()).isEqualTo(VERSION);
    }
    private JsonNode company(HttpResponse<String> response, int status, String code) {
        JsonNode body = json.readTree(response.body());
        assertThat(response.statusCode()).as("HTTP status (code %s)", body.path("code").asString()).isEqualTo(status);
        shape(body, List.of("code", "message", "data", "timestamp"));
        assertThat(body.get("code").asString()).isEqualTo(code); assertThat(body.get("message").asString()).isNotBlank();
        OffsetDateTime.parse(body.get("timestamp").asString()); return body.get("data");
    }
    private JsonNode error(HttpResponse<String> response, int status, String reason) {
        JsonNode body = json.readTree(response.body());
        assertThat(response.statusCode()).as("Domain HTTP reason %s", body.path("data").path("reason").asString()).isEqualTo(status);
        assertThat(body.get("data").get("reason").asString()).isEqualTo(reason);
        // This is the isolated adapter's explicit protocol mapping, not a new formal v2 registry.
        String expectedCode = switch (reason) {
            case "VERSION_CONFLICT" -> "E1601";
            case "RESOURCE_OCCUPIED" -> "E1602";
            case "INVALID_STATE" -> "E1603";
            case "PREREQUISITE_NOT_READY" -> "E1604";
            case "POLICY_NOT_CONFIRMED" -> "E1605";
            case "MASTER_UNAVAILABLE" -> "E1606";
            case "IDEMPOTENCY_KEY_REUSED" -> "E1607";
            case "IDEMPOTENCY_IN_PROGRESS" -> "E1608";
            case "PROTECTED_RELATION" -> "E1609";
            case "NOT_DESIGNATED_ADMIN" -> "HARNESS_FORBIDDEN";
            case "WRITE_FAILED" -> "HARNESS_INTERNAL";
            default -> "HARNESS_CONFLICT";
        };
        assertThat(body.get("code").asString()).isEqualTo(expectedCode);
        shape(body, List.of("code", "message", "data", "timestamp"));
        OffsetDateTime.parse(body.get("timestamp").asString()); return body.get("data");
    }
    private JsonNode tom(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status); JsonNode body = json.readTree(response.body());
        TomContract.assertSchema("OrderEnvelope", body); return body.get("data");
    }
    private void shape(JsonNode value, List<String> fields) { assertThat(value.propertyNames()).containsExactlyInAnyOrderElementsOf(fields); }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM logistics." + table, Long.class); }
    private long harnessReceipts() { return jdbc.queryForObject("SELECT count(*) FROM d06_harness.issue_receipt", Long.class); }
    private long effectiveReservations() { return jdbc.queryForObject("SELECT count(*) FROM logistics.tms_resource_reservation WHERE released_at IS NULL AND completion_id IS NULL", Long.class); }
    private Map<String, String> mutationState() {
        var result = new LinkedHashMap<String, String>();
        for (String table : jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='logistics' AND tablename NOT IN ('flyway_schema_history','upms_lock','upms_account','upms_audit') ORDER BY tablename", String.class))
            result.put(table, tableDigest("logistics." + table));
        result.put("d06_harness.issue_receipt", tableDigest("d06_harness.issue_receipt")); return result;
    }
    private Map<String, String> immutableDispatchState() {
        var result = new LinkedHashMap<String, String>();
        for (String table : List.of("tms_production_dispatch_command", "tms_reassignment_approval_binding", "tms_exception_approval",
                "tms_exception_approval_consumption", "tms_task_dispatch", "tms_assignment", "tms_dispatch_event")) result.put(table, tableDigest("logistics." + table));
        result.put("reservationLegacyFields", jdbc.queryForObject("SELECT md5(coalesce(string_agg(row_to_json(t)::text,',' ORDER BY id),'')) "
                + "FROM (SELECT id,assignment_id,driver_id,vehicle_id,resource_kind,resource_id,position,acquired_at,released_at,release_reason FROM logistics.tms_resource_reservation) t", String.class));
        return result;
    }
    private String tableDigest(String table) {
        return jdbc.queryForObject("SELECT md5(coalesce(string_agg(row_to_json(t)::text,',' ORDER BY row_to_json(t)::text),'')) FROM " + table + " t", String.class);
    }
    private void lateFailure(String schema, String table) {
        jdbc.execute("CREATE FUNCTION " + schema + ".d06_it_late_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'D06_SYNTHETIC_LATE_RECEIPT_FAILURE' USING ERRCODE='23514'; END $$");
        jdbc.execute("CREATE CONSTRAINT TRIGGER d06_it_late_failure AFTER INSERT ON " + schema + "." + table
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION " + schema + ".d06_it_late_failure()");
    }
    private void dropLateFailure(String schema, String table) {
        jdbc.execute("DROP TRIGGER d06_it_late_failure ON " + schema + "." + table);
        jdbc.execute("DROP FUNCTION " + schema + ".d06_it_late_failure()");
    }
    private void awaitLock(String fragment) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (Connection observer = source.getConnection(); var statement = observer.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query ILIKE ?")) {
            statement.setString(1, "%" + fragment + "%"); statement.setQueryTimeout(2);
            while (System.nanoTime() < deadline) {
                try (var result = statement.executeQuery()) { result.next(); if (result.getLong(1) > 0) return; }
                Thread.sleep(20);
            }
        }
        throw new AssertionError("Expected actual PostgreSQL lock wait for " + fragment);
    }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("D06 fixture latch timed out"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }
    private List<HttpResponse<String>> race(HttpCall first, HttpCall second) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { await(start); return first.execute(); });
            var two = pool.submit(() -> { await(start); return second.execute(); });
            start.countDown(); return List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
        }
    }
    private void assertOneSuccessAndReason(List<HttpResponse<String>> replies, String reason) {
        assertThat(replies.stream().filter(reply -> reply.statusCode() == 200).count()).isEqualTo(1);
        for (var reply : replies) if (reply.statusCode() != 200) error(reply, 409, reason);
    }
    private void assertSqlState(Runnable action, String state) {
        assertThatThrownBy(action::run).satisfies(failure -> {
            Throwable cursor = failure; while (cursor != null && !(cursor instanceof SQLException)) cursor = cursor.getCause();
            assertThat(cursor).isInstanceOf(SQLException.class); assertThat(((SQLException) cursor).getSQLState()).isEqualTo(state);
        });
    }
    private void assertSQLException(Throwable failure, String state, String marker) {
        Throwable cursor = failure;
        while (cursor != null && !(cursor instanceof SQLException)) cursor = cursor.getCause();
        assertThat(cursor).as("Actual deferred PostgreSQL failure, not an unrelated HTTP 500").isInstanceOf(SQLException.class);
        assertThat(((SQLException) cursor).getSQLState()).isEqualTo(state);
        assertThat(cursor.getMessage()).contains(marker);
    }
    private byte[] png(int color) throws Exception {
        var image = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB); image.setRGB(0, 0, color);
        try (var stream = new java.io.ByteArrayOutputStream()) { assertThat(javax.imageio.ImageIO.write(image, "png", stream)).isTrue(); return stream.toByteArray(); }
    }
    private record Account(UUID id, String username, String password) {}
    @FunctionalInterface private interface HttpCall { HttpResponse<String> execute() throws Exception; }
    private final class Browser {
        final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .sslContext(TlsTestSupport.trustedContext()).connectTimeout(Duration.ofSeconds(10)).build();
        HttpResponse<String> get(String path) throws Exception { return send("GET", path, null, null, null); }
        String csrf() throws Exception { return company(get("/auth/csrf"), 200, "0000").get("token").asString(); }
        HttpResponse<String> write(String method, String path, Object payload, String requestKey) throws Exception {
            return send(method, path, json.writeValueAsString(payload), requestKey, csrf());
        }
        HttpResponse<String> send(String method, String path, String raw, String requestKey, String token) throws Exception {
            var request = request(method, path, raw == null ? null : raw.getBytes(StandardCharsets.UTF_8), raw == null ? null : "application/json", token);
            if (requestKey != null) request.header("Idempotency-Key", requestKey);
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
        HttpResponse<String> upload(String path, byte[] bytes, long version, String requestKey) throws Exception {
            return client.send(request("POST", path, bytes, "image/png", csrf()).header("X-Execution-Version", Long.toString(version))
                    .header("Idempotency-Key", requestKey).build(), HttpResponse.BodyHandlers.ofString());
        }
        HttpRequest.Builder request(String method, String path, byte[] body, String contentType, String token) {
            String route = path.startsWith("/api/") ? path : "/api/v1" + path;
            var request = HttpRequest.newBuilder(URI.create("https://localhost:" + port + route)).timeout(Duration.ofSeconds(30)).header("Accept", "application/json");
            if (contentType != null) request.header("Content-Type", contentType);
            if (token != null) request.header("X-CSRF-TOKEN", token);
            return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        }
    }
}
