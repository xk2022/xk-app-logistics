package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.*;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Unregistered diagnostic reader. No authorization, eligibility grant or production activation. */
final class RecommendationFactsReader implements RecommendationDataAdapter.Reader {
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final EntityManagerFactory entityManagerFactory;
    private record SnapshotScope(Object connectionHolder, Object entityManagerHolder) {}
    private final ThreadLocal<SnapshotScope> readingSnapshot = new ThreadLocal<>();

    RecommendationFactsReader(DriverQueries drivers, VehicleQueries vehicles, JdbcTemplate jdbc,
                              PlatformTransactionManager transactionManager) {
        this.drivers=Objects.requireNonNull(drivers);
        this.vehicles=Objects.requireNonNull(vehicles);
        this.jdbc=Objects.requireNonNull(jdbc);
        // FMS uses JPA while TMS facts use JDBC. Both must enlist in the same
        // owning manager/DataSource; a separate JDBC transaction would mix snapshots.
        if (!(transactionManager instanceof JpaTransactionManager jpa)
            || jpa.getDataSource()==null || jpa.getDataSource()!=jdbc.getDataSource())
            throw new IllegalArgumentException("FMS and TMS require the same JPA transaction DataSource");
        entityManagerFactory=Objects.requireNonNull(jpa.getEntityManagerFactory());
        snapshot=new TransactionTemplate(transactionManager);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
    }

    /**
     * One fresh persistence context and database snapshot for the complete batch,
     * including candidate assembly. Never inherit an ambient writable or weaker
     * transaction (or its cached JPA master entities).
     */
    @Override
    public <T> T inSnapshot(Supplier<T> work) {
        Objects.requireNonNull(work);
        if (readingSnapshot.get()!=null) {
            requireSnapshot();
            return work.get();
        }
        return snapshot.execute(status -> {
            // Enforce on PostgreSQL, not just a Java/JPA read-only hint. This is
            // transaction control only and precedes every master/fact SELECT.
            jdbc.execute("SET TRANSACTION READ ONLY");
            var scope=new SnapshotScope(
                TransactionSynchronizationManager.getResource(Objects.requireNonNull(jdbc.getDataSource())),
                TransactionSynchronizationManager.getResource(entityManagerFactory));
            if (scope.connectionHolder()==null || scope.entityManagerHolder()==null)
                throw new IllegalStateException("Recommendation JPA/JDBC resources are not bound");
            readingSnapshot.set(scope);
            try {
                requireSnapshot();
                T result=work.get();
                // Do not return a recommendation if a callback swallowed a
                // database error or left the transaction in an invalid state.
                requireSnapshot();
                return result;
            } finally {
                readingSnapshot.remove();
            }
        });
    }

    private void requireSnapshot() {
        var scope=readingSnapshot.get();
        if (scope==null
            || !TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            || !Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),
                               TransactionDefinition.ISOLATION_REPEATABLE_READ)
            || TransactionSynchronizationManager.getResource(Objects.requireNonNull(jdbc.getDataSource()))!=scope.connectionHolder()
            || TransactionSynchronizationManager.getResource(entityManagerFactory)!=scope.entityManagerHolder())
            throw new IllegalStateException("Recommendation facts require their read-only repeatable-read snapshot");
        var enforced=jdbc.queryForObject("""
            SELECT current_setting('transaction_read_only')='on'
               AND current_setting('transaction_isolation')='repeatable read'
            """,Boolean.class);
        if (!Boolean.TRUE.equals(enforced))
            throw new IllegalStateException("Recommendation database snapshot is not read-only repeatable-read");
    }
    static final String OCCUPIED = """
        SELECT EXISTS (SELECT 1 FROM logistics.tms_resource_reservation
        WHERE released_at IS NULL AND completion_id IS NULL
        AND ((resource_kind='DRIVER' AND resource_id=?)
        OR (resource_kind='VEHICLE' AND resource_id IN (?,?))))
        """;
    // Diagnostic count of assignment events, including superseded/revoked assignments.
    // Not an approved workload metric; synthetic history must never authorize dispatch.
    static final String HISTORY = """
        SELECT count(*) FILTER (WHERE a.assigned_at >= ? AND a.assigned_at < ?) AS daily_count,
               max(a.assigned_at) FILTER (WHERE a.assigned_at < ?) AS last_assignment
        FROM logistics.tms_assignment a
        JOIN logistics.tms_task_dispatch t ON t.task_id=a.task_id
        WHERE t.company_scope=? AND a.driver_id=?
        """;
    @Override
    public Optional<RecommendationDataAdapter.Facts> read(UUID driver, UUID tractor, UUID trailer, Instant start, Instant end) {
        Objects.requireNonNull(driver); Objects.requireNonNull(tractor); Objects.requireNonNull(trailer);
        Objects.requireNonNull(start); Objects.requireNonNull(end);
        if (tractor.equals(trailer) || !start.isBefore(end)) throw new IllegalArgumentException("invalid query");
        requireSnapshot();
        Timestamp lower=timestampCeiling(start), upper=timestampCeiling(end);
        var d=drivers.findCurrent(driver);
        var m=vehicles.findCurrent(tractor);
        var l=vehicles.findCurrent(trailer);
        if(d.isEmpty() || m.isEmpty() || l.isEmpty()) return Optional.empty();
        if(!driver.equals(d.get().id()) || !tractor.equals(m.get().id()) || !trailer.equals(l.get().id()))
            throw new IllegalStateException("master identity mismatch");
        boolean available=d.get().employmentStatus()==EmploymentStatus.ACTIVE
            && d.get().dutyStatus()==DutyStatus.ON_DUTY && d.get().licenseTypeEnabled()
            && m.get().administrativeStatus()==AdministrativeStatus.AVAILABLE && m.get().vehicleTypeEnabled()
            && l.get().administrativeStatus()==AdministrativeStatus.AVAILABLE && l.get().vehicleTypeEnabled();
        boolean occupied=!Boolean.FALSE.equals(jdbc.queryForObject(OCCUPIED,Boolean.class,driver,tractor,trailer));
        var history=jdbc.queryForObject(HISTORY,(rs,row)->{
            var last=rs.getTimestamp("last_assignment");
            return new RecommendationDataAdapter.History(rs.getLong("daily_count"),last==null?null:last.toInstant());
        },lower,upper,upper,"SINGLE_COMPANY",driver);
        if(history==null) throw new IllegalStateException("missing history aggregate");
        return Optional.of(new RecommendationDataAdapter.Facts(driver,tractor,trailer,available,occupied,history));
    }

    // assigned_at is timestamptz(6). Ceil both bounds so PostgreSQL's discrete
    // microsecond values satisfy the caller's exact inclusive/exclusive Instants;
    // sending nanoseconds directly would let the driver round across a boundary.
    private static Timestamp timestampCeiling(Instant value) {
        try {
            int remainder=value.getNano()%1_000;
            return Timestamp.from(remainder==0?value:value.plusNanos(1_000-remainder));
        } catch (ArithmeticException | java.time.DateTimeException exception) {
            throw new IllegalArgumentException("query timestamp is outside the supported range",exception);
        }
    }
}
