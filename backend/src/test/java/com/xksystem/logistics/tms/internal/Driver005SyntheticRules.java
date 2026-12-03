package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.AdministrativeStatus;
import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.DutyStatus;
import com.xksystem.logistics.fms.EmploymentStatus;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.support.Driver005Database;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.driver.DriverExecutionDtos.Action;
import com.xksystem.logistics.tms.driver.DriverExecutionRules;
import com.xksystem.logistics.tom.TaskQueries;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Test-classpath-only explicit synthetic qualification registry. No HTTP setter,
 * customer matrix, designated approver or production policy is provided.
 */
public final class Driver005SyntheticRules implements DriverExecutionRules {
    public static final String VERSION = "SYNTHETIC_005_ENGINEERING_V1";
    private final JdbcTemplate jdbc;
    private final TmsStore dispatch;
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final TaskQueries tasks;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final AtomicBoolean confirmed = new AtomicBoolean(true);
    private final AtomicBoolean photoReadAllowed = new AtomicBoolean(true);
    private final AtomicReference<String> version = new AtomicReference<>(VERSION);

    Driver005SyntheticRules(JdbcTemplate jdbc, TmsStore dispatch, DriverQueries drivers,
            VehicleQueries vehicles, TaskQueries tasks, TransactionTemplate transaction, Clock clock) {
        this.jdbc = jdbc; this.dispatch = dispatch; this.drivers = drivers;
        this.vehicles = vehicles; this.tasks = tasks; this.transaction = transaction; this.clock = clock;
        Driver005Database.requireIsolated(java.util.Objects.requireNonNull(jdbc.getDataSource()));
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS driver005_harness");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS driver005_harness.qualified_context (
                    assignment_id uuid PRIMARY KEY, task_id uuid NOT NULL, driver_id uuid NOT NULL,
                    main_vehicle_id uuid NOT NULL, trailer_id uuid,
                    generation bigint NOT NULL, source_order_version bigint NOT NULL,
                    driver_version bigint NOT NULL, main_version bigint NOT NULL, trailer_version bigint,
                    license_type uuid NOT NULL,
                    legal_status text NOT NULL CHECK(legal_status IN('VERIFIED','REJECTED','UNKNOWN')),
                    safety_status text NOT NULL CHECK(safety_status IN('VERIFIED','REJECTED','UNKNOWN')),
                    qualification_status text NOT NULL CHECK(qualification_status IN('VERIFIED','REJECTED','UNKNOWN'))
                )
                """);
    }

    public void requireDatabase() { Driver005Database.requireIsolated(java.util.Objects.requireNonNull(jdbc.getDataSource())); }
    public void setConfirmed(boolean value) { confirmed.set(value); }
    public void setPhotoReadAllowed(boolean value) { photoReadAllowed.set(value); }
    public void setVersion(String value) {
        if (value == null || !value.matches("SYNTHETIC_005_[A-Za-z0-9._-]{1,40}")) throw new IllegalArgumentException("A named005 synthetic version is required");
        version.set(value);
    }

    @Override public Snapshot snapshot() {
        requireDatabase();
        String value = version.get();
        return new Snapshot(confirmed.get() ? PolicyMode.SYNTHETIC_TEST_ONLY : PolicyMode.UNCONFIRMED,
                value, digest(value), confirmed.get(), photoReadAllowed.get());
    }

    @Override public boolean permits(Context context, Action action) {
        requireDatabase();
        if (!confirmed.get() || context == null || context.source() == null || context.source().source() == null
                || !context.source().accepted() || context.driver() == null || context.mainVehicle() == null
                || context.source().source().pickupName() == null || !context.source().source().pickupName().startsWith("D06-005 ")
                || !context.driver().driverCode().startsWith("D06-005-")
                || !context.mainVehicle().plateNo().startsWith("D06-005-")
                || context.trailer() != null && !context.trailer().plateNo().startsWith("D06-005-")) return false;
        var driver = context.driver();
        if (driver.employmentStatus() != EmploymentStatus.ACTIVE || driver.dutyStatus() != DutyStatus.ON_DUTY
                || !driver.licenseTypeEnabled() || driver.licenseDueDate() == null
                || driver.licenseDueDate().isBefore(LocalDate.now(clock)) || !available(context.mainVehicle())
                || context.trailer() != null && !available(context.trailer())) return false;
        var rows = jdbc.queryForList("SELECT * FROM driver005_harness.qualified_context WHERE assignment_id=?", context.assignmentId());
        if (rows.size() != 1) return false;
        var row = rows.getFirst();
        return row.get("task_id").equals(context.source().source().taskId())
                && row.get("driver_id").equals(driver.id()) && row.get("main_vehicle_id").equals(context.mainVehicle().id())
                && java.util.Objects.equals(row.get("trailer_id"), context.trailer() == null ? null : context.trailer().id())
                && ((Number) row.get("generation")).longValue() == context.generation()
                && ((Number) row.get("source_order_version")).longValue() == context.source().source().orderVersion()
                && ((Number) row.get("driver_version")).longValue() == driver.version()
                && ((Number) row.get("main_version")).longValue() == context.mainVehicle().version()
                && java.util.Objects.equals(row.get("trailer_version"), context.trailer() == null ? null : context.trailer().version())
                && row.get("license_type").equals(driver.licenseType())
                && "VERIFIED".equals(row.get("legal_status")) && "VERIFIED".equals(row.get("safety_status"))
                && "VERIFIED".equals(row.get("qualification_status"));
    }

    /** Fixture arrangement only: explicit IDs/current versions, after a real D05 assignment. */
    public void registerQualifiedAssignment(UUID assignmentId) {
        requireDatabase();
        transaction.executeWithoutResult(status -> {
            var assignment = dispatch.assignment(assignmentId, true);
            var current = tasks.lockCurrentForDispatch(assignment.taskId());
            var driver = drivers.lockCurrentForDispatch(assignment.driver().id());
            var main = vehicles.lockCurrentForDispatch(assignment.mainVehicle().id());
            var trailer = assignment.trailer() == null ? null : vehicles.lockCurrentForDispatch(assignment.trailer().id());
            if (!current.source().pickupName().startsWith("D06-005 ") || !driver.driverCode().startsWith("D06-005-")
                    || !main.plateNo().startsWith("D06-005-") || trailer != null && !trailer.plateNo().startsWith("D06-005-")) {
                throw new IllegalArgumentException("Only explicit005 synthetic sources can be registered");
            }
            jdbc.update("""
                    INSERT INTO driver005_harness.qualified_context
                    (assignment_id,task_id,driver_id,main_vehicle_id,trailer_id,generation,source_order_version,
                     driver_version,main_version,trailer_version,license_type,legal_status,safety_status,qualification_status)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,'VERIFIED','VERIFIED','VERIFIED')
                    ON CONFLICT(assignment_id) DO UPDATE SET
                    task_id=excluded.task_id,driver_id=excluded.driver_id,main_vehicle_id=excluded.main_vehicle_id,
                    trailer_id=excluded.trailer_id,generation=excluded.generation,source_order_version=excluded.source_order_version,
                    driver_version=excluded.driver_version,main_version=excluded.main_version,trailer_version=excluded.trailer_version,
                    license_type=excluded.license_type,legal_status='VERIFIED',safety_status='VERIFIED',qualification_status='VERIFIED'
                    """, assignment.id(), assignment.taskId(), driver.id(), main.id(), trailer == null ? null : trailer.id(),
                    assignment.assignedGeneration(), current.source().orderVersion(), driver.version(), main.version(),
                    trailer == null ? null : trailer.version(), driver.licenseType());
        });
    }

    private static boolean available(VehicleQueries.Snapshot vehicle) {
        try { return vehicle.administrativeStatus() == AdministrativeStatus.AVAILABLE && vehicle.vehicleTypeEnabled()
                && vehicle.capacityTon() != null && new BigDecimal(vehicle.capacityTon()).signum() >= 0; }
        catch (NumberFormatException invalid) { return false; }
    }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
