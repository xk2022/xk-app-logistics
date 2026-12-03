package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy;
import com.xksystem.logistics.tms.production.ExceptionApprovals;
import com.xksystem.logistics.tms.production.ProductionDispatches.Action;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter;
import com.xksystem.logistics.tms.production.RecommendationEngine;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.AccountDto;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.UpmsException;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import com.xksystem.logistics.upms.security.UpmsSessions;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * D06 isolated HTTP adapter, explicitly installed from a test-only external package.
 * None of this class, its schema or its fixture policy is packaged in the normal JAR.
 * Its harness issuance receipt is not an implementation of production issue persistence.
 */
public final class D06ProductionBridge {
    public record Reply(int status, String body, boolean replayed) {}
    public record Candidate(UUID driverId, UUID mainVehicleId, UUID trailerId, long driverVersion,
                            long mainVersion, Long trailerVersion, int rank, List<String> reasons) {}
    public record Recommendations(long generation, String policyVersion, String evaluatedAt,
                                  boolean truncated, List<Candidate> candidates) {}
    public record Approval(UUID approvalId, UUID taskId, long generation, String policyVersion, String expiresAt) {}
    public record DispatchResult(UUID assignmentId, UUID taskId, long generation, String status, String policyVersion) {}
    private record Envelope(String code, String message, String timestamp, Object data) {}
    private record IssueInput(long generation, UUID driver, UUID main, UUID trailer,
                              String policyVersion, Set<String> rules, String reason) {}
    private final JdbcTemplate jdbc;
    private final UpmsAuthorization authorization;
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final TaskQueries tasks;
    private final TmsStore store;
    private final TransactionTemplate transaction;
    private final Clock acceptanceClock;
    private final Clock authenticationClock;
    private final JsonMapper json;
    private final D06SyntheticPolicies policies;
    private final ExceptionApprovalService approvals;
    private final ProductionDispatchService writer;
    private final RecommendationFactsReader reader;
    private final RecommendationDataAdapter adapter;
    private final AtomicReference<Runnable> snapshotObserver = new AtomicReference<>();
    private final AtomicReference<Consumer<Throwable>> failureObserver = new AtomicReference<>();
    public static final Duration SYNTHETIC_APPROVAL_LIFETIME = Duration.ofHours(1);

    public static D06ProductionBridge create(ApplicationContext context) {
        return create(context, Clock.systemUTC());
    }

    public static D06ProductionBridge create(ApplicationContext context, Clock acceptanceClock) {
        return new D06ProductionBridge(context.getBean(JdbcTemplate.class),
                context.getBean(PlatformTransactionManager.class), context.getBean(UpmsAuthorization.class),
                context.getBean(DriverQueries.class), context.getBean(VehicleQueries.class),
                context.getBean(TaskQueries.class), context.getBean(TmsStore.class),
                context.getBean(ExecutionStore.class), context.getBean(JsonMapper.class),
                acceptanceClock, context.getBean("clock", Clock.class));
    }

    private D06ProductionBridge(JdbcTemplate jdbc, PlatformTransactionManager manager,
            UpmsAuthorization authorization, DriverQueries drivers, VehicleQueries vehicles,
            TaskQueries tasks, TmsStore store, ExecutionStore execution, JsonMapper json,
            Clock acceptanceClock, Clock authenticationClock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        if (!(manager instanceof JpaTransactionManager jpa) || jpa.getDataSource() == null
                || jpa.getDataSource() != jdbc.getDataSource()) {
            throw new IllegalArgumentException("D06 acceptance must use the same application JPA/JDBC transaction");
        }
        this.authorization = authorization;
        this.drivers = drivers;
        this.vehicles = vehicles;
        this.tasks = tasks;
        this.store = store;
        this.json = json;
        this.acceptanceClock = Objects.requireNonNull(acceptanceClock);
        this.authenticationClock = Objects.requireNonNull(authenticationClock);
        policies = new D06SyntheticPolicies(jdbc); // Actual DB guard precedes every harness DDL write.
        transaction = new TransactionTemplate(manager);
        approvals = new ExceptionApprovalService(jdbc, manager, authorization, drivers, vehicles, tasks,
                policies.approvalPolicy(), acceptanceClock, store);
        writer = new ProductionDispatchService(jdbc, manager, authorization, drivers, vehicles, tasks, store,
                execution, approvals, policies.dispatchRules(), acceptanceClock);
        reader = new RecommendationFactsReader(drivers, vehicles, jdbc, manager);
        adapter = new RecommendationDataAdapter(reader);
        initializeHarnessSchema();
    }

    public D06SyntheticPolicies policies() { return policies; }
    /** A one-shot diagnostic synchronization hook, with no HTTP or normal-artifact exposure. */
    public void setSnapshotObserver(Runnable observer) { snapshotObserver.set(observer); }
    /** In-memory assertion-only diagnostic; errors and SQL are never sent to an HTTP client. */
    public void setFailureObserver(Consumer<Throwable> observer) { failureObserver.set(observer); }
    public void observeFailure(Throwable failure) {
        var observer = failureObserver.getAndSet(null);
        if (observer != null) observer.accept(failure);
    }

    private void initializeHarnessSchema() {
        policies.requireDatabase();
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS d06_harness");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS d06_harness.issue_receipt (
                    company_scope text NOT NULL CHECK (company_scope='SINGLE_COMPANY'),
                    actor_id uuid NOT NULL,
                    http_method text NOT NULL CHECK (http_method='POST'),
                    canonical_path text NOT NULL,
                    idempotency_key varchar(128) NOT NULL,
                    request_hash char(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
                    approval_id uuid NOT NULL UNIQUE,
                    original_json text NOT NULL,
                    original_sha256 char(64) NOT NULL CHECK (original_sha256 ~ '^[0-9a-f]{64}$'),
                    created_at timestamptz NOT NULL,
                    PRIMARY KEY (company_scope,actor_id,http_method,canonical_path,idempotency_key)
                )
                """);
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION d06_harness.reject_receipt_mutation()
                RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'D06 synthetic issuance receipts are immutable' USING ERRCODE='55000'; END;
                $$
                """);
        jdbc.execute("""
                DO $$ BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname='d06_issue_receipt_immutable'
                        AND tgrelid='d06_harness.issue_receipt'::regclass) THEN
                        CREATE TRIGGER d06_issue_receipt_immutable BEFORE UPDATE OR DELETE
                            ON d06_harness.issue_receipt FOR EACH ROW
                            EXECUTE FUNCTION d06_harness.reject_receipt_mutation();
                    END IF;
                END; $$
                """);
    }

    public Reply recommendations(SessionPrincipal principal, HttpSession originalSession, UUID taskId, int limit) {
        if (limit < 1 || limit > 100) throw TmsFailure.invalid("limit", "請提供 1 至 100 的推薦數量");
        return reader.inSnapshot(() -> {
            requireActor(authorization.requireDispatchManager(principal));
            UpmsSessions.requireCurrent(originalSession, principal, authenticationClock);
            var evaluation = policies.evaluation();
            var currentPolicy = evaluation.policy();
            if (!currentPolicy.confirmed()) {
                throw TmsFailure.conflict("POLICY_NOT_CONFIRMED", "尚無已核准的正式派工政策");
            }
            var source = requireTask(taskId);
            var anchor = store.anchor(taskId, false);
            if (!source.accepted() || !source.source().taskId().equals(anchor.taskId())
                    || !source.source().orderId().equals(anchor.orderId())
                    || source.source().orderVersion() != anchor.sourceOrderVersion()
                    || source.source().item() == null
                    || !("CONTAINER".equals(source.source().item().itemKind())
                        || "CARGO".equals(source.source().item().itemKind()))) {
                throw TmsFailure.conflict("INVALID_STATE", "任務目前尚不能進行合成派工驗證");
            }
            if (!source.prerequisiteReady()) {
                throw TmsFailure.conflict("PREREQUISITE_NOT_READY", "前置任務尚無可驗證完成證據");
            }
            Runnable observer = snapshotObserver.getAndSet(null);
            if (observer != null) observer.run();
            String cohort = D06SyntheticPolicies.cohort(source);
            var driverPage = drivers.pageForDispatch(0, 100, "D06-");
            var driverSources = driverPage.getContent().stream()
                    .filter(value -> value.driverCode().startsWith(cohort))
                    .sorted(Comparator.comparing(DriverQueries.Snapshot::driverCode)).toList();
            var vehiclePage = vehicles.pageForDispatch(0, 100, "D06-");
            var vehicleSources = vehiclePage.getContent().stream()
                    .filter(value -> value.plateNo().startsWith(cohort))
                    .sorted(Comparator.comparing(VehicleQueries.Snapshot::plateNo)).toList();
            var mains = vehicleSources.stream().filter(value -> !value.vehicleTypeCode().contains("TRAILER")).toList();
            var trailers = vehicleSources.stream().filter(value -> value.vehicleTypeCode().contains("TRAILER")).toList();
            var combinations = new ArrayList<List<UUID>>();
            boolean inputTruncated = driverPage.hasNext() || vehiclePage.hasNext();
            outer: for (var driver : driverSources) for (var main : mains) for (var trailer : trailers) {
                if (combinations.size() == 100) { inputTruncated = true; break outer; }
                combinations.add(List.of(driver.id(), main.id(), trailer.id()));
            }
            // This named 24h fixture window is not an approved workload/day-boundary policy.
            Instant end = acceptanceClock.instant();
            Instant start = end.minus(Duration.ofHours(24));
            var result = adapter.evaluateSynthetic(combinations, start, end, limit, facts -> {
                var assessment = policies.assess(evaluation, source, drivers.findCurrent(facts.driver()).orElse(null),
                        vehicles.findCurrent(facts.tractor()).orElse(null), vehicles.findCurrent(facts.trailer()).orElse(null));
                boolean verified = assessment.legal() == ExceptionApprovalPolicy.Status.VERIFIED
                        && assessment.safety() == ExceptionApprovalPolicy.Status.VERIFIED
                        && assessment.requiredQualification() == ExceptionApprovalPolicy.Status.VERIFIED
                        && assessment.violatedInternalRules() != null;
                return new RecommendationDataAdapter.SyntheticAssessment(verified
                        ? RecommendationEngine.Qualification.VERIFIED : RecommendationEngine.Qualification.UNKNOWN,
                        evaluation.fixedPairs().contains(List.of(facts.driver(), facts.tractor(), facts.trailer())));
            });
            var projected = new ArrayList<Candidate>();
            int rank = 1;
            for (var candidate : result.candidates()) {
                var driver = drivers.findCurrent(candidate.driver()).orElseThrow();
                var main = vehicles.findCurrent(candidate.tractor()).orElseThrow();
                var trailer = vehicles.findCurrent(candidate.trailer()).orElseThrow();
                var assessment = policies.assess(evaluation, source, driver, main, trailer);
                var reasons = new ArrayList<String>();
                reasons.add("SYNTHETIC_TEST_ONLY_NOT_DISPATCH_AUTHORIZATION");
                if (!assessment.violatedInternalRules().isEmpty()) reasons.add(D06SyntheticPolicies.RULE);
                projected.add(new Candidate(driver.id(), main.id(), trailer.id(), driver.version(), main.version(),
                        trailer.version(), rank++, List.copyOf(reasons)));
            }
            var data = new Recommendations(anchor.generation(), currentPolicy.version(), end.toString(),
                    result.truncated() || inputTruncated, List.copyOf(projected));
            return new Reply(200, envelope(data, end), false);
        });
    }

    public Reply issue(SessionPrincipal principal, HttpSession originalSession, UUID taskId, byte[] raw, String submittedKey) {
        JsonNode parsed = TmsValidation.parse(raw);
        IssueInput input = issueInput(parsed);
        String key = TmsValidation.key(submittedKey), hash = TmsValidation.hash(parsed);
        return transaction.execute(status -> {
            var actor = authorization.requireExceptionApproverForWrite(principal);
            UpmsSessions.requireCurrent(originalSession, principal, authenticationClock);
            requireActor(authorization.requireAdminForWrite(principal));
            var currentPolicy = requirePolicy();
            if (!currentPolicy.designatedAdmins().contains(actor.id())) {
                throw new ExceptionApprovalService.Failure("NOT_DESIGNATED_ADMIN");
            }
            for (String rule : input.rules()) {
                if (currentPolicy.whitelist().get(rule) != ExceptionApprovalPolicy.RuleClass.INTERNAL) {
                    throw new ExceptionApprovalService.Failure("RULE_NOT_APPROVED");
                }
            }
            String path = "/api/v2/tms/tasks/" + taskId + "/dispatch-exceptions";
            if (!store.tryKey(actor.id(), path, key)) {
                throw TmsFailure.conflict("IDEMPOTENCY_IN_PROGRESS", "相同核准請求仍在處理");
            }
            var prior = jdbc.queryForList("""
                    SELECT request_hash,original_json,original_sha256 FROM d06_harness.issue_receipt
                    WHERE company_scope=? AND actor_id=? AND http_method='POST'
                      AND canonical_path=? AND idempotency_key=? FOR UPDATE
                    """, TmsStore.SCOPE, actor.id(), path, key);
            if (!prior.isEmpty()) {
                var previous = prior.getFirst();
                if (!hash.equals(previous.get("request_hash"))) {
                    throw TmsFailure.conflict("IDEMPOTENCY_KEY_REUSED", "此識別已用於不同核准內容");
                }
                String original = previous.get("original_json").toString();
                if (!sha256(original).equals(previous.get("original_sha256"))) {
                    throw new ExceptionApprovalService.Failure("APPROVAL_TAMPERED");
                }
                return new Reply(200, original, true);
            }
            if (!currentPolicy.version().equals(input.policyVersion())) {
                throw new ExceptionApprovalService.Failure("CONTEXT_MISMATCH");
            }
            requireTask(taskId);
            var old = store.current(taskId).orElse(null);
            var driverIds = new TreeSet<UUID>(Comparator.comparing(UUID::toString));
            var vehicleIds = new TreeSet<UUID>(Comparator.comparing(UUID::toString));
            driverIds.add(input.driver()); vehicleIds.add(input.main());
            if (input.trailer() != null) vehicleIds.add(input.trailer());
            if (old != null) {
                driverIds.add(old.driver().id()); vehicleIds.add(old.mainVehicle().id());
                if (old.trailer() != null) vehicleIds.add(old.trailer().id());
            }
            var lockedDrivers = new HashMap<UUID, DriverQueries.Snapshot>();
            var lockedVehicles = new HashMap<UUID, VehicleQueries.Snapshot>();
            for (UUID id : driverIds) lockedDrivers.put(id, drivers.lockCurrentForDispatch(id));
            for (UUID id : vehicleIds) lockedVehicles.put(id, vehicles.lockCurrentForDispatch(id));
            var source = tasks.lockCurrentForDispatch(taskId);
            var anchor = store.anchor(taskId, true);
            if (anchor.generation() != input.generation()) {
                throw TmsFailure.conflict("VERSION_CONFLICT", "任務派工版本已更新，請重新讀取", anchor.generation());
            }
            var driver = lockedDrivers.get(input.driver());
            var main = lockedVehicles.get(input.main());
            var trailer = input.trailer() == null ? null : lockedVehicles.get(input.trailer());
            var context = new ExceptionApprovals.Context(TmsStore.SCOPE, taskId, anchor.generation(),
                    source.source().orderVersion(), driver.id(), driver.version(), main.id(), main.version(),
                    trailer == null ? null : trailer.id(), trailer == null ? null : trailer.version(),
                    currentPolicy.version(), currentPolicy.digest());
            var request = new ExceptionApprovals.Issue(context, input.rules(), input.reason(), SYNTHETIC_APPROVAL_LIFETIME);
            var approval = old == null ? approvals.issue(principal, request)
                    : approvals.issueForReplacement(principal, old.id(), request);
            String original = envelope(new Approval(approval.id(), taskId, approval.context().expectedGeneration(),
                    approval.context().policyVersion(), approval.expiresAt().toString()), approval.approvedAt());
            jdbc.update("""
                    INSERT INTO d06_harness.issue_receipt
                      (company_scope,actor_id,http_method,canonical_path,idempotency_key,request_hash,
                       approval_id,original_json,original_sha256,created_at)
                    VALUES (?,?,'POST',?,?,?,?,?,?,?)
                    """, TmsStore.SCOPE, actor.id(), path, key, hash, approval.id(), original, sha256(original),
                    Timestamp.from(approval.approvedAt()));
            return new Reply(200, original, false);
        });
    }

    public Reply write(SessionPrincipal principal, HttpSession originalSession, UUID target, byte[] raw,
            String submittedKey, Action action) {
        String key = TmsValidation.key(submittedKey);
        return transaction.execute(status -> {
            var actor = authorization.requireDispatchManagerForWrite(principal);
            requireActor(actor);
            UpmsSessions.requireCurrent(originalSession, principal, authenticationClock);
            requirePolicy();
            UUID taskId = action == Action.ASSIGN ? target : store.assignment(target, false).taskId();
            requireTask(taskId);
            var written = writer.write(principal, target, raw, key, action);
            String path = action == Action.ASSIGN ? "/api/v2/tms/tasks/" + target + "/dispatch-confirmations"
                    : "/api/v2/tms/dispatches/" + target + (action == Action.REASSIGN ? "/reassign" : "/revoke");
            var receipt = jdbc.queryForMap("""
                    SELECT policy_version,occurred_at FROM logistics.tms_production_dispatch_command
                    WHERE company_scope=? AND actor_id=? AND http_method='POST'
                      AND canonical_path=? AND idempotency_key=?
                    """, TmsStore.SCOPE, actor.id(), path, key);
            var result = written.data();
            var projected = new DispatchResult(result.assignment().id(), result.taskId(), result.generation(),
                    result.assignment().status(), receipt.get("policy_version").toString());
            Instant originalTime = ((Timestamp) receipt.get("occurred_at")).toInstant();
            return new Reply(200, envelope(projected, originalTime), written.replayed());
        });
    }

    private ExceptionApprovalPolicy.Snapshot requirePolicy() {
        var snapshot = policies.approvalSnapshot();
        if (!snapshot.confirmed()) throw TmsFailure.conflict("POLICY_NOT_CONFIRMED", "尚無已核准的正式派工政策");
        return snapshot;
    }

    private static AccountDto requireActor(AccountDto actor) {
        if (!actor.username().startsWith("d06-")) throw UpmsException.forbidden();
        return actor;
    }

    private TaskQueries.Current requireTask(UUID id) {
        var source = tasks.find(id).orElseThrow(TmsFailure::missing);
        if (source.source() == null || source.source().pickupName() == null
                || !source.source().pickupName().startsWith("D06")) throw UpmsException.forbidden();
        return source;
    }

    private static IssueInput issueInput(JsonNode node) {
        Set<String> fields = Set.of("expectedGeneration", "driverId", "mainVehicleId", "trailerId",
                "policyVersion", "ruleCodes", "reason");
        if (node == null || !node.isObject()) throw TmsFailure.invalid("request", "請提供 JSON 物件");
        for (String field : node.propertyNames()) if (!fields.contains(field)) throw TmsFailure.invalid(field, "不接受此欄位");
        for (String field : fields) if (!node.has(field)) throw TmsFailure.invalid(field, "此欄位必須明確提供");
        UUID driver = TmsValidation.uuid(string(node, "driverId"), "driverId");
        UUID main = TmsValidation.uuid(string(node, "mainVehicleId"), "mainVehicleId");
        UUID trailer = node.get("trailerId").isNull() ? null : TmsValidation.uuid(string(node, "trailerId"), "trailerId");
        if (main.equals(trailer)) throw TmsFailure.invalid("trailerId", "主車與拖板不可相同");
        String policy = string(node, "policyVersion");
        if (!policy.matches("[A-Za-z0-9._-]{1,64}")) throw TmsFailure.invalid("policyVersion", "政策版本格式不合法");
        JsonNode rawRules = node.get("ruleCodes");
        if (!rawRules.isArray() || rawRules.size() < 1 || rawRules.size() > 32) throw TmsFailure.invalid("ruleCodes", "請提供內規代碼");
        var rules = new TreeSet<String>();
        for (JsonNode value : rawRules) {
            if (!value.isString() || !value.asString().matches("[A-Z][A-Z0-9_]{0,63}") || !rules.add(value.asString())) {
                throw TmsFailure.invalid("ruleCodes", "內規代碼不得重複或包含不合法格式");
            }
        }
        String reason = string(node, "reason");
        // Validate ordinary text without replacing D04's original raw-reason representation.
        if (TmsValidation.text(reason, "reason", 500, true).isEmpty() || reason.length() > 500) {
            throw TmsFailure.invalid("reason", "請提供500字內核准原因");
        }
        return new IssueInput(TmsValidation.integer(node.get("expectedGeneration"), "expectedGeneration"),
                driver, main, trailer, policy, Set.copyOf(rules), reason);
    }

    private static String string(JsonNode node, String field) {
        var value = node.get(field);
        if (value == null || !value.isString()) throw TmsFailure.invalid(field, "請提供字串");
        return value.asString();
    }
    private String envelope(Object value, Instant timestamp) {
        return json.writeValueAsString(new Envelope("0000", "成功",
                java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                        OffsetDateTime.ofInstant(timestamp, ZoneOffset.ofHours(8))), value));
    }
    private static String sha256(String text) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
