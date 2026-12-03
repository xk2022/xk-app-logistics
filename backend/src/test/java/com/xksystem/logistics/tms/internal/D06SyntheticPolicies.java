package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy;
import com.xksystem.logistics.tms.production.ProductionDispatchRules;
import com.xksystem.logistics.tom.TaskQueries;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Explicit D06 fixture policy. This class is test-classpath-only, has no component
 * stereotype, and never supplies customer-approved qualifications or designation.
 */
public final class D06SyntheticPolicies {
    public static final String VERSION = "SYNTHETIC_D06_V1";
    public static final String RULE = "SYNTHETIC_D06_INTERNAL_RULE";
    private record State(boolean confirmed, String version, boolean whitelistEnabled,
                         ExceptionApprovalPolicy.RuleClass ruleClass,
                         ExceptionApprovalPolicy.Assessment override, Set<List<UUID>> fixedPairs) {}
    public record Evaluation(ExceptionApprovalPolicy.Snapshot policy, ExceptionApprovalPolicy.Assessment override,
                             Set<List<UUID>> fixedPairs) {}
    private final JdbcTemplate jdbc;
    private final AtomicReference<State> state = new AtomicReference<>(new State(
            true, VERSION, true, ExceptionApprovalPolicy.RuleClass.INTERNAL, null, Set.of()));

    public D06SyntheticPolicies(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        requireDatabase();
    }

    /** Actual database identity, not a datasource URL, profile, property or caller claim. */
    public void requireDatabase() {
        if (!"xk_logistics_e2e".equals(jdbc.queryForObject("SELECT current_database()", String.class))) {
            throw new IllegalStateException("D06 synthetic acceptance requires the actual isolated database");
        }
    }

    public void setConfirmed(boolean value) {
        state.updateAndGet(s -> new State(value, s.version(), s.whitelistEnabled(), s.ruleClass(), s.override(), s.fixedPairs()));
    }
    public void setVersion(String value) {
        if (value == null || !value.matches("SYNTHETIC_D06_[A-Za-z0-9._-]{1,40}")) {
            throw new IllegalArgumentException("Only a named D06 synthetic policy identity is accepted");
        }
        state.updateAndGet(s -> new State(s.confirmed(), value, s.whitelistEnabled(), s.ruleClass(), s.override(), s.fixedPairs()));
    }
    public void setWhitelistEnabled(boolean value) {
        state.updateAndGet(s -> new State(s.confirmed(), s.version(), value, s.ruleClass(), s.override(), s.fixedPairs()));
    }
    /** Typed-rule classification fault fixture; unlike disabling the whitelist, its map stays nonempty. */
    public void setRuleClass(ExceptionApprovalPolicy.RuleClass value) {
        java.util.Objects.requireNonNull(value);
        state.updateAndGet(s -> new State(s.confirmed(), s.version(), s.whitelistEnabled(), value, s.override(), s.fixedPairs()));
    }
    public void setAssessmentOverride(ExceptionApprovalPolicy.Assessment value) {
        state.updateAndGet(s -> new State(s.confirmed(), s.version(), s.whitelistEnabled(), s.ruleClass(), value, s.fixedPairs()));
    }
    /** Explicit ranking facts for isolated test cases only; never qualification or dispatch authority. */
    public void setFixedPairs(Set<List<UUID>> value) {
        var copied = value.stream().map(List::copyOf).collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (copied.stream().anyMatch(ids -> ids.size() != 3)) throw new IllegalArgumentException("A fixture pair needs three IDs");
        state.updateAndGet(s -> new State(s.confirmed(), s.version(), s.whitelistEnabled(), s.ruleClass(), s.override(), copied));
    }

    public ProductionDispatchRules dispatchRules() {
        return new ProductionDispatchRules() {
            @Override public Snapshot snapshot() {
                requireDatabase();
                var s = state.get();
                return new Snapshot(s.confirmed(), s.version(), digest(s.version()));
            }
            @Override public ExceptionApprovalPolicy.Assessment assess(TaskQueries.Current source,
                    DriverQueries.Snapshot driver, VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
                return D06SyntheticPolicies.this.assess(source, driver, main, trailer);
            }
        };
    }

    public ExceptionApprovalPolicy approvalPolicy() {
        return new ExceptionApprovalPolicy() {
            @Override public Snapshot snapshot() { return approvalSnapshot(); }
            @Override public Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
                    VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
                return D06SyntheticPolicies.this.assess(source, driver, main, trailer);
            }
        };
    }

    public ExceptionApprovalPolicy.Snapshot approvalSnapshot() {
        requireDatabase();
        return snapshot(state.get());
    }
    public Evaluation evaluation() {
        requireDatabase();
        var captured = state.get();
        return new Evaluation(snapshot(captured), captured.override(), captured.fixedPairs());
    }
    private ExceptionApprovalPolicy.Snapshot snapshot(State s) {
        var designated = Set.copyOf(jdbc.query(
                "SELECT id FROM logistics.upms_account WHERE username LIKE 'd06-designated-%' AND enabled AND role='ADMIN'",
                (rs, row) -> rs.getObject(1, UUID.class)));
        return new ExceptionApprovalPolicy.Snapshot(s.confirmed(), s.version(), digest(s.version()),
                "SYNTHETIC_D06_DESIGNATION_V1", "SYNTHETIC_D06_WHITELIST_V1", designated,
                s.whitelistEnabled() ? Map.of(RULE, s.ruleClass()) : Map.of());
    }

    public ExceptionApprovalPolicy.Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
            VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
        return assess(state.get().override(), source, driver, main, trailer);
    }
    public ExceptionApprovalPolicy.Assessment assess(Evaluation captured, TaskQueries.Current source,
            DriverQueries.Snapshot driver, VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
        return assess(captured.override(), source, driver, main, trailer);
    }
    private static ExceptionApprovalPolicy.Assessment assess(ExceptionApprovalPolicy.Assessment override,
            TaskQueries.Current source, DriverQueries.Snapshot driver,
            VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
        if (!known(source, driver, main, trailer)) return unknown();
        if (override != null) return override;
        var verified = ExceptionApprovalPolicy.Status.VERIFIED;
        String code = driver.driverCode();
        return new ExceptionApprovalPolicy.Assessment(
                code.contains("-LEGAL") ? ExceptionApprovalPolicy.Status.REJECTED : verified,
                code.contains("-SAFETY") ? ExceptionApprovalPolicy.Status.REJECTED : verified,
                code.contains("-UNKNOWN") ? ExceptionApprovalPolicy.Status.UNKNOWN : verified,
                code.contains("-EX") ? Set.of(RULE) : Set.of());
    }

    public static String cohort(TaskQueries.Current source) {
        if (source == null || source.source() == null || source.source().pickupName() == null) return "";
        String first = source.source().pickupName().split("\\s+", 2)[0].toUpperCase(java.util.Locale.ROOT);
        return first.startsWith("D06-") ? first + "-" : "D06-";
    }

    public static boolean known(TaskQueries.Current source, DriverQueries.Snapshot driver,
            VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
        if (source == null || source.source() == null || source.source().pickupName() == null
                || !source.source().pickupName().startsWith("D06") || driver == null || main == null) return false;
        String cohort = cohort(source);
        return driver.driverCode().startsWith(cohort) && main.plateNo().startsWith(cohort)
                && (trailer == null || trailer.plateNo().startsWith(cohort));
    }

    private static ExceptionApprovalPolicy.Assessment unknown() {
        return new ExceptionApprovalPolicy.Assessment(ExceptionApprovalPolicy.Status.UNKNOWN,
                ExceptionApprovalPolicy.Status.UNKNOWN, ExceptionApprovalPolicy.Status.UNKNOWN, Set.of());
    }

    public static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    ("D06 ISOLATED SYNTHETIC ENGINEERING ONLY:" + value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
