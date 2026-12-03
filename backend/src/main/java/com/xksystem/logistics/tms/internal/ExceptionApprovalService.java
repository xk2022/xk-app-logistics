package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.*;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy;
import com.xksystem.logistics.tms.production.ExceptionApprovalPolicy.*;
import com.xksystem.logistics.tms.production.ExceptionApprovals.*;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import jakarta.persistence.EntityManagerFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.JpaDialect;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unregistered internal engineering service. No controller, bean, policy activation or dispatch writer.
 * Every operation joins the existing writable application JPA transaction. The canonical UPMS lock
 * precedes fresh sorted FMS locks, TOM source, TMS anchor and finally the approval lock.
 */
public final class ExceptionApprovalService {
    private static final long MAX=9_007_199_254_740_991L;
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final EntityManagerFactory entityManagerFactory;
    private final JpaDialect jpaDialect;
    private final UpmsAuthorization authorization;
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final TaskQueries tasks;
    private final TmsStore dispatchStore;
    private final ExceptionApprovalPolicy policy;
    private final Clock clock;
    private final JsonMapper json=new JsonMapper();

    public static final class Failure extends RuntimeException {
        private final String code;
        public Failure(String code) { super(code); this.code=code; }
        public String code() { return code; }
    }
    private static Failure deny(String code) { return new Failure(code); }

    public ExceptionApprovalService(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                    UpmsAuthorization authorization, DriverQueries drivers,
                                    VehicleQueries vehicles, TaskQueries tasks,
                                    ExceptionApprovalPolicy policy, Clock clock, TmsStore dispatchStore) {
        this.jdbc=Objects.requireNonNull(jdbc);
        if (!(manager instanceof JpaTransactionManager jpa) || jpa.getDataSource()==null
            || jpa.getDataSource()!=jdbc.getDataSource())
            throw new IllegalArgumentException("Approval JPA and JDBC must share the application DataSource");
        this.dataSource=jpa.getDataSource();
        this.entityManagerFactory=Objects.requireNonNull(jpa.getEntityManagerFactory());
        this.jpaDialect=Objects.requireNonNull(jpa.getJpaDialect());
        this.authorization=Objects.requireNonNull(authorization);
        this.drivers=Objects.requireNonNull(drivers);
        this.vehicles=Objects.requireNonNull(vehicles);
        this.tasks=Objects.requireNonNull(tasks);
        this.dispatchStore=Objects.requireNonNull(dispatchStore);
        this.policy=Objects.requireNonNull(policy);
        this.clock=Objects.requireNonNull(clock);
    }

    public Approval issue(SessionPrincipal principal, Issue request) {
        requireTransaction();
        var rules=validateIssue(request);
        var actor=authorization.requireExceptionApproverForWrite(principal);
        var current=confirmedPolicy(request.context());
        requireDesignation(current,actor.id());
        requireRules(current,rules);
        freshFacts(request.context(),current,rules);
        return issue(request,rules,current,actor.id(),actor.authVersion());
    }

    /**
     * Prepares an exception credential for one exact current allocation without releasing it.
     * Only that allocation's complete effective reservations can be exchanged; another allocation's
     * occupation is always a hard denial. The immutable binding requires a sealed D05 replacement
     * receipt if this credential is later consumed, even through the ordinary consumption port.
     */
    public Approval issueForReplacement(SessionPrincipal principal, UUID oldAssignmentId, Issue request) {
        requireTransaction();
        var rules=validateIssue(request);
        if (oldAssignmentId==null) throw deny("INVALID_INPUT");
        var actor=authorization.requireExceptionApproverForWrite(principal);
        var current=confirmedPolicy(request.context());
        requireDesignation(current,actor.id());
        requireRules(current,rules);
        freshFacts(request.context(),current,rules,oldAssignmentId);
        var result=issue(request,rules,current,actor.id(),actor.authVersion());
        jdbc.update("""
            INSERT INTO logistics.tms_reassignment_approval_binding
                (approval_id,old_assignment_id,task_id,expected_generation,old_assignment_version,prepared_by,prepared_at)
            VALUES (?,?,?,?,0,?,?)
            """,result.id(),oldAssignmentId,result.context().taskId(),result.context().expectedGeneration(),
            result.approverId(),Timestamp.from(result.approvedAt()));
        return result;
    }

    private static Set<String> validateIssue(Issue request) {
        if (request==null) throw deny("INVALID_INPUT");
        validate(request.context());
        var result=rules(request.rules());
        if (request.reason()==null || request.reason().strip().isEmpty() || request.reason().length()>500
            || request.lifetime()==null || request.lifetime().isZero() || request.lifetime().isNegative()
            || request.lifetime().compareTo(Duration.ofHours(24))>0) throw deny("INVALID_INPUT");
        return result;
    }

    private Approval issue(Issue request,Set<String> rules,Snapshot current,UUID actorId,long actorAuthVersion) {
        Instant approved=now();
        // Validate the exact requested duration before truncation; truncation never extends expiry.
        Instant expiry;
        try { expiry=approved.plus(request.lifetime()).truncatedTo(ChronoUnit.MICROS); }
        catch (ArithmeticException|DateTimeException failure) { throw deny("INVALID_INPUT"); }
        if (!approved.isBefore(expiry)) throw deny("INVALID_INPUT");
        var unsigned=new Approval(UUID.randomUUID(),request.context(),rules,request.reason().strip(),actorId,
            actorAuthVersion,current.designationVersion(),current.whitelistVersion(),approved,expiry,"");
        var result=new Approval(unsigned.id(),unsigned.context(),unsigned.rules(),unsigned.reason(),unsigned.approverId(),
            unsigned.approverAuthVersion(),unsigned.designationVersion(),unsigned.whitelistVersion(),
            unsigned.approvedAt(),unsigned.expiresAt(),digest(unsigned));
        save(result);
        return result;
    }

    /**
     * Call BEFORE creating the planned assignment, inside its owning transaction. This inserts a
     * pending consumption only. A deferred database seal requires the exact new assignment, typed
     * reservations, generation and event in this SAME transaction. Failure/rollback consumes nothing.
     * 004D-05 must add its successful command receipt in this owning transaction as well.
     */
    public Consumption consumeWithinTransaction(SessionPrincipal principal, UUID approvalId,
                                                Context context, UUID plannedAssignmentId) {
        requireTransaction();
        validate(context);
        if (approvalId==null || plannedAssignmentId==null) throw deny("INVALID_INPUT");
        var hint=load(approvalId,false);
        var actor=authorization.requireDispatchManagerForWrite(principal);
        authorization.requireStoredExceptionApproverForWrite(hint.approverId(),hint.approverAuthVersion());
        var current=confirmedPolicy(context);
        requireDesignation(current,hint.approverId());
        if (!Objects.equals(hint.designationVersion(),current.designationVersion())
            || !Objects.equals(hint.whitelistVersion(),current.whitelistVersion())) throw deny("CONTEXT_MISMATCH");
        if (!hint.context().equals(context)) throw deny("CONTEXT_MISMATCH");
        requireRules(current,hint.rules());
        var source=freshFacts(context,current,hint.rules());
        var approval=load(approvalId,true);
        if (!approval.equals(hint) || !digest(approval).equals(approval.payloadDigest())) throw deny("APPROVAL_TAMPERED");
        // Time is read after all lock waits; [approvedAt, expiresAt) excludes the exact expiry instant.
        Instant consumed=now();
        if (consumed.isBefore(approval.approvedAt()) || !consumed.isBefore(approval.expiresAt()))
            throw deny("APPROVAL_EXPIRED");
        if (Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM logistics.tms_exception_approval_consumption WHERE approval_id=?)",
            Boolean.class,approvalId))) throw deny("ALREADY_CONSUMED");
        if (Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM logistics.tms_assignment WHERE id=?)",Boolean.class,plannedAssignmentId)))
            throw deny("INVALID_ASSIGNMENT_WITNESS");
        jdbc.update("""
            INSERT INTO logistics.tms_exception_approval_consumption
                (approval_id,assignment_id,actor_id,consumed_at,source_snapshot_sha256) VALUES (?,?,?,?,?)
            """,approvalId,plannedAssignmentId,actor.id(),Timestamp.from(consumed),dispatchStore.sourceSnapshotDigest(source));
        return new Consumption(approvalId,plannedAssignmentId,actor.id(),consumed);
    }

    private void requireTransaction() {
        Object connection=TransactionSynchronizationManager.getResource(dataSource);
        Object entity=TransactionSynchronizationManager.getResource(entityManagerFactory);
        if (!TransactionSynchronizationManager.isActualTransactionActive()
            || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            || !(connection instanceof ConnectionHolder holder)
            || !(entity instanceof EntityManagerHolder em) || !em.isSynchronizedWithTransaction()
            || !em.getEntityManager().isJoinedToTransaction())
            throw deny("TRANSACTION_REQUIRED");
        // JpaTransactionManager binds its exposed ConnectionHolder without setting that holder's
        // synchronization flag. Verify ownership through the active JPA provider instead: JDBC
        // must use the exact physical connection of the bound EntityManager, never another manager.
        try {
            var bound=holder.getConnection();
            if (bound.getAutoCommit()) throw deny("TRANSACTION_REQUIRED");
            var exposed=jpaDialect.getJdbcConnection(em.getEntityManager(),false);
            if (exposed==null) throw deny("TRANSACTION_REQUIRED");
            try {
                if (bound!=exposed.getConnection()) throw deny("TRANSACTION_REQUIRED");
            } finally {
                jpaDialect.releaseJdbcConnection(exposed,em.getEntityManager());
            }
        } catch (java.sql.SQLException failure) {
            throw deny("TRANSACTION_REQUIRED");
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT current_setting('transaction_read_only')='off'",Boolean.class)))
            throw deny("TRANSACTION_REQUIRED");
    }
    private Snapshot confirmedPolicy(Context context) {
        var value=policy.snapshot();
        if (value==null || !value.confirmed() || !text(value.version()) || !hex(value.digest())
            || !text(value.designationVersion()) || !text(value.whitelistVersion())
            || value.designatedAdmins().isEmpty() || value.whitelist().isEmpty()) throw deny("POLICY_NOT_CONFIRMED");
        if (!value.version().equals(context.policyVersion()) || !value.digest().equals(context.policyDigest()))
            throw deny("CONTEXT_MISMATCH");
        return value;
    }
    private static void requireDesignation(Snapshot snapshot,UUID actor) {
        if (!snapshot.designatedAdmins().contains(actor)) throw deny("APPROVER_NOT_DESIGNATED");
    }
    private static void requireRules(Snapshot snapshot,Set<String> requested) {
        for (String rule:requested)
            if (snapshot.whitelist().get(rule)!=RuleClass.INTERNAL) throw deny("RULE_NOT_APPROVED");
    }
    private TaskQueries.Source freshFacts(Context context,Snapshot current,Set<String> requested) {
        return freshFacts(context,current,requested,null);
    }
    private TaskQueries.Source freshFacts(Context context,Snapshot current,Set<String> requested,UUID oldAssignmentId) {
        // A nonlocking read selects only the lock union. Every hint field is compared with the
        // authoritative old row after TOM/anchor locks; historical master snapshots are not used.
        var hint=oldAssignmentId==null?null:allocation(oldAssignmentId,false);
        var driverIds=new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        driverIds.add(context.driverId());if(hint!=null)driverIds.add(hint.driverId());
        var lockedDrivers=new HashMap<UUID,DriverQueries.Snapshot>();
        for(UUID id:driverIds)lockedDrivers.put(id,drivers.lockCurrentForDispatch(id));
        var driver=lockedDrivers.get(context.driverId());
        var locked=new HashMap<UUID,VehicleQueries.Snapshot>();
        var ids=new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        ids.add(context.mainVehicleId()); if(context.trailerId()!=null)ids.add(context.trailerId());
        if(hint!=null){ids.add(hint.mainVehicleId());if(hint.trailerId()!=null)ids.add(hint.trailerId());}
        for(UUID id:ids)locked.put(id,vehicles.lockCurrentForDispatch(id));
        var main=locked.get(context.mainVehicleId());
        var trailer=context.trailerId()==null?null:locked.get(context.trailerId());
        var source=tasks.lockCurrentForDispatch(context.taskId());
        var anchors=jdbc.queryForList("""
            SELECT * FROM logistics.tms_task_dispatch WHERE task_id=? AND company_scope=? FOR UPDATE
            """,context.taskId(),context.companyScope());
        if (anchors.size()!=1 || source==null || source.source()==null) throw deny("CONTEXT_MISMATCH");
        var anchor=anchors.getFirst();
        if(hint!=null)requireReplaceable(context,hint,anchor);
        if (!context.driverId().equals(driver.id()) || !context.mainVehicleId().equals(main.id())
            || trailer!=null&&!context.trailerId().equals(trailer.id())
            || context.driverVersion()!=driver.version() || context.mainVehicleVersion()!=main.version()
            || trailer!=null&&context.trailerVersion()!=trailer.version()
            || ((Number)anchor.get("generation")).longValue()!=context.expectedGeneration()
            || ((Number)anchor.get("source_order_version")).longValue()!=context.orderVersion()
            || !context.taskId().equals(source.source().taskId())
            || !anchor.get("order_id").equals(source.source().orderId())
            || context.orderVersion()!=source.source().orderVersion()) throw deny("CONTEXT_MISMATCH");
        if (!source.accepted() || !source.prerequisiteReady() || source.source().item()==null
            || !("CONTAINER".equals(source.source().item().itemKind())||"CARGO".equals(source.source().item().itemKind())))
            throw deny("SOURCE_UNAVAILABLE");
        if (driver.employmentStatus()!=EmploymentStatus.ACTIVE || driver.dutyStatus()!=DutyStatus.ON_DUTY
            || !driver.licenseTypeEnabled() || main.administrativeStatus()!=AdministrativeStatus.AVAILABLE
            || !main.vehicleTypeEnabled() || trailer!=null&&(trailer.administrativeStatus()!=AdministrativeStatus.AVAILABLE
                || !trailer.vehicleTypeEnabled())) throw deny("SOURCE_UNAVAILABLE");
        if(hint==null){
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM logistics.tms_assignment WHERE task_id=? AND status='ASSIGNED')
                """,Boolean.class,context.taskId()))) throw deny("RESOURCE_OCCUPIED");
            if (!Boolean.FALSE.equals(jdbc.queryForObject(RecommendationFactsReader.OCCUPIED,Boolean.class,
                context.driverId(),context.mainVehicleId(),context.trailerId()))) throw deny("RESOURCE_OCCUPIED");
        }else if(!Boolean.FALSE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM logistics.tms_resource_reservation r
                JOIN logistics.tms_assignment a ON a.id=r.assignment_id
                WHERE r.released_at IS NULL AND r.completion_id IS NULL
                AND ((r.resource_kind='DRIVER' AND r.resource_id=?)
                    OR(r.resource_kind='VEHICLE' AND r.resource_id IN (?,?)))
                AND NOT(r.assignment_id=? AND a.task_id=?))
            """,Boolean.class,context.driverId(),context.mainVehicleId(),context.trailerId(),hint.id(),context.taskId())))
            throw deny("RESOURCE_OCCUPIED");
        var assessment=policy.assess(source,driver,main,trailer);
        if (assessment==null || assessment.legal()!=Status.VERIFIED || assessment.safety()!=Status.VERIFIED
            || assessment.requiredQualification()!=Status.VERIFIED) throw deny("NON_WAIVABLE");
        if (assessment.violatedInternalRules()==null || !requested.equals(assessment.violatedInternalRules()))
            throw deny("RULE_NOT_APPROVED");
        // Recheck the typed whitelist against the actual trusted assessment, never a client classification.
        requireRules(current,assessment.violatedInternalRules());
        return source.source();
    }

    private record Allocation(UUID id,UUID taskId,UUID orderId,String status,long version,long generation,
                              UUID driverId,UUID mainVehicleId,UUID trailerId) {}
    private Allocation allocation(UUID id,boolean lock) {
        var rows=jdbc.queryForList("""
            SELECT a.id,a.task_id,a.order_id,a.status,a.version,a.assigned_generation,a.driver_id,a.main_vehicle_id,a.trailer_id
            FROM logistics.tms_assignment a JOIN logistics.tms_task_dispatch t ON t.task_id=a.task_id
            WHERE a.id=? AND t.company_scope=?
            """+(lock?" FOR UPDATE OF a":""),id,"SINGLE_COMPANY");
        if(rows.size()!=1)throw deny("INVALID_ASSIGNMENT_WITNESS");
        var row=rows.getFirst();
        return new Allocation(uuid(row,"id"),uuid(row,"task_id"),uuid(row,"order_id"),s(row,"status"),
            n(row,"version"),n(row,"assigned_generation"),uuid(row,"driver_id"),uuid(row,"main_vehicle_id"),uuid(row,"trailer_id"));
    }
    private void requireReplaceable(Context context,Allocation hint,Map<String,Object> anchor) {
        var old=allocation(hint.id(),true);
        if(!hint.equals(old) || !old.taskId().equals(context.taskId()) || !old.orderId().equals(anchor.get("order_id"))
            || !"ASSIGNED".equals(old.status()) || old.version()!=0 || old.generation()!=context.expectedGeneration()
            || n(anchor,"generation")!=context.expectedGeneration())throw deny("INVALID_ASSIGNMENT_WITNESS");
        if(old.driverId().equals(context.driverId()) && old.mainVehicleId().equals(context.mainVehicleId())
            && Objects.equals(old.trailerId(),context.trailerId()))throw deny("INVALID_ASSIGNMENT_WITNESS");
        if(!Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT count(*)=1 AND bool_and(id=?) FROM logistics.tms_assignment WHERE task_id=? AND status='ASSIGNED'
            """,Boolean.class,old.id(),context.taskId())))throw deny("INVALID_ASSIGNMENT_WITNESS");
        if(Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM logistics.tms_execution WHERE assignment_id=?)
            """,Boolean.class,old.id())))throw deny("INVALID_ASSIGNMENT_WITNESS");
        var reservations=jdbc.queryForList("""
            SELECT * FROM logistics.tms_resource_reservation WHERE assignment_id=? ORDER BY position,id FOR UPDATE
            """,old.id());
        if(reservations.size()!=(old.trailerId()==null?2:3))throw deny("INVALID_ASSIGNMENT_WITNESS");
        var expected=new HashMap<String,UUID>();expected.put("DRIVER",old.driverId());expected.put("MAIN",old.mainVehicleId());
        if(old.trailerId()!=null)expected.put("TRAILER",old.trailerId());
        for(var row:reservations){
            var position=s(row,"position");var resource=expected.remove(position);boolean driver="DRIVER".equals(position);
            if(resource==null || !resource.equals(uuid(row,"resource_id"))
                || !(driver?"DRIVER":"VEHICLE").equals(s(row,"resource_kind"))
                || !resource.equals(uuid(row,driver?"driver_id":"vehicle_id"))
                || row.get(driver?"vehicle_id":"driver_id")!=null
                || row.get("released_at")!=null || row.get("release_reason")!=null || row.get("completion_id")!=null)
                throw deny("INVALID_ASSIGNMENT_WITNESS");
        }
        if(!expected.isEmpty())throw deny("INVALID_ASSIGNMENT_WITNESS");
    }
    private static void validate(Context value) {
        if (value==null || !"SINGLE_COMPANY".equals(value.companyScope()) || value.taskId()==null
            || value.driverId()==null || value.mainVehicleId()==null || value.mainVehicleId().equals(value.trailerId())
            || (value.trailerId()==null)!=(value.trailerVersion()==null) || value.expectedGeneration()<0
            || value.expectedGeneration()>=MAX || !version(value.orderVersion()) || !version(value.driverVersion())
            || !version(value.mainVehicleVersion()) || value.trailerVersion()!=null&&!version(value.trailerVersion())
            || !text(value.policyVersion()) || !hex(value.policyDigest())) throw deny("INVALID_INPUT");
    }
    private static Set<String> rules(Set<String> requested) {
        if(requested==null || requested.isEmpty() || requested.size()>32)throw deny("INVALID_INPUT");
        for(String rule:requested)if(rule==null || !rule.matches("[A-Z][A-Z0-9_]{0,63}"))throw deny("INVALID_INPUT");
        return Collections.unmodifiableSet(new TreeSet<>(requested));
    }
    private static boolean version(long value) { return value>=0&&value<=MAX; }
    private static boolean text(String value) { return value!=null&&!value.isBlank()&&value.length()<=100; }
    private static boolean hex(String value) { return value!=null&&value.matches("[0-9a-f]{64}"); }
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
    private String digest(Approval approval) {
        var fields=new ArrayList<String>();var c=approval.context();
        Collections.addAll(fields,approval.id().toString(),c.companyScope(),c.taskId().toString(),""+c.expectedGeneration(),
            ""+c.orderVersion(),c.driverId().toString(),""+c.driverVersion(),c.mainVehicleId().toString(),
            ""+c.mainVehicleVersion(),Objects.toString(c.trailerId(),""),Objects.toString(c.trailerVersion(),""),
            c.policyVersion(),c.policyDigest(),approval.reason(),approval.approverId().toString(),
            ""+approval.approverAuthVersion(),approval.designationVersion(),approval.whitelistVersion(),
            approval.approvedAt().toString(),approval.expiresAt().toString());
        fields.addAll(new TreeSet<>(approval.rules()));
        // Length-prefixed canonical text prevents delimiter ambiguity in reasons/identities.
        var encoded=new StringBuilder();for(String field:fields)encoded.append(field.length()).append(':').append(field);
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(encoded.toString().getBytes(StandardCharsets.UTF_8))); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private void save(Approval a) {
        var c=a.context();
        jdbc.update("""
            INSERT INTO logistics.tms_exception_approval
             (id,company_scope,task_id,expected_generation,source_order_version,driver_id,driver_version,
              main_vehicle_id,main_vehicle_version,trailer_id,trailer_version,policy_version,policy_digest,
              rules_json,reason,approver_id,approver_auth_version,designation_version,whitelist_version,
              approved_at,expires_at,payload_digest)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,CAST(? AS jsonb),?,?,?,?,?,?,?,?)
            """,a.id(),c.companyScope(),c.taskId(),c.expectedGeneration(),c.orderVersion(),c.driverId(),c.driverVersion(),
            c.mainVehicleId(),c.mainVehicleVersion(),c.trailerId(),c.trailerVersion(),c.policyVersion(),c.policyDigest(),
            json.writeValueAsString(new TreeSet<>(a.rules())),a.reason(),a.approverId(),a.approverAuthVersion(),
            a.designationVersion(),a.whitelistVersion(),Timestamp.from(a.approvedAt()),Timestamp.from(a.expiresAt()),a.payloadDigest());
    }
    private Approval load(UUID id,boolean lock) {
        var rows=jdbc.queryForList("SELECT * FROM logistics.tms_exception_approval WHERE id=?"+(lock?" FOR UPDATE":""),id);
        if(rows.size()!=1)throw deny("APPROVAL_NOT_FOUND");
        var row=rows.getFirst();
        var c=new Context(s(row,"company_scope"),uuid(row,"task_id"),n(row,"expected_generation"),n(row,"source_order_version"),
            uuid(row,"driver_id"),n(row,"driver_version"),uuid(row,"main_vehicle_id"),n(row,"main_vehicle_version"),
            uuid(row,"trailer_id"),row.get("trailer_version")==null?null:n(row,"trailer_version"),s(row,"policy_version"),s(row,"policy_digest"));
        var parsed=json.readValue(s(row,"rules_json"),String[].class);
        return new Approval(id,c,rules(new HashSet<>(Arrays.asList(parsed))),s(row,"reason"),uuid(row,"approver_id"),
            n(row,"approver_auth_version"),s(row,"designation_version"),s(row,"whitelist_version"),
            ((Timestamp)row.get("approved_at")).toInstant(),((Timestamp)row.get("expires_at")).toInstant(),s(row,"payload_digest"));
    }
    private static String s(Map<String,Object> row,String field) { return Objects.toString(row.get(field),null); }
    private static long n(Map<String,Object> row,String field) { return ((Number)row.get(field)).longValue(); }
    private static UUID uuid(Map<String,Object> row,String field) { return (UUID)row.get(field); }
}
