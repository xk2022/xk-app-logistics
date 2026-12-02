package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.*;
import com.xksystem.logistics.tms.production.RecommendationDataAdapter;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Unregistered diagnostic reader. No authorization, eligibility grant or production activation. */
final class RecommendationFactsReader implements RecommendationDataAdapter.Reader {
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final JdbcTemplate jdbc;
    RecommendationFactsReader(DriverQueries drivers, VehicleQueries vehicles, JdbcTemplate jdbc) {
        this.drivers=Objects.requireNonNull(drivers);
        this.vehicles=Objects.requireNonNull(vehicles);
        this.jdbc=Objects.requireNonNull(jdbc);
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
        },Timestamp.from(start),Timestamp.from(end),Timestamp.from(end),"SINGLE_COMPANY",driver);
        if(history==null) throw new IllegalStateException("missing history aggregate");
        return Optional.of(new RecommendationDataAdapter.Facts(driver,tractor,trailer,available,occupied,history));
    }
}
