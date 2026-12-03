package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.*;
import com.xksystem.logistics.tms.*;
import com.xksystem.logistics.tms.production.*;
import com.xksystem.logistics.tms.production.ProductionDispatches.*;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import jakarta.persistence.EntityManagerFactory;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.JpaDialect;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unregistered internal manual transaction engine. Ordinary rules deny every command and replay.
 * No controller, bean, configuration switch or production allow provider is introduced.
 */
public final class ProductionDispatchService {
    public record Written(TmsDtos.CommandResult data,boolean replayed,String originalJson) {}
    public static final class Failure extends RuntimeException {
        private final String code;
        public Failure(String code){super(code);this.code=code;}
        public String code(){return code;}
    }
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final EntityManagerFactory entityManagerFactory;
    private final JpaDialect jpaDialect;
    private final TransactionTemplate transaction;
    private final UpmsAuthorization authorization;
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final TaskQueries tasks;
    private final TmsStore dispatch;
    private final ExecutionStore execution;
    private final ExceptionApprovalService approvals;
    private final ProductionDispatchRules rules;
    private final ProductionDispatchStore commands;
    private final RecommendationDataAdapter recommendations;
    private final Clock clock;

    public ProductionDispatchService(JdbcTemplate jdbc,PlatformTransactionManager manager,
                                    UpmsAuthorization authorization,DriverQueries drivers,
                                    VehicleQueries vehicles,TaskQueries tasks,TmsStore dispatch,
                                    ExecutionStore execution,ExceptionApprovalService approvals,
                                    ProductionDispatchRules rules,Clock clock) {
        this.jdbc=Objects.requireNonNull(jdbc);
        if(!(manager instanceof JpaTransactionManager jpa) || jpa.getDataSource()==null
            || jpa.getDataSource()!=jdbc.getDataSource())
            throw new IllegalArgumentException("Production dispatch JPA and JDBC must share the application DataSource");
        dataSource=jpa.getDataSource();entityManagerFactory=Objects.requireNonNull(jpa.getEntityManagerFactory());
        jpaDialect=Objects.requireNonNull(jpa.getJpaDialect());transaction=new TransactionTemplate(manager);
        this.authorization=Objects.requireNonNull(authorization);this.drivers=Objects.requireNonNull(drivers);
        this.vehicles=Objects.requireNonNull(vehicles);this.tasks=Objects.requireNonNull(tasks);
        this.dispatch=Objects.requireNonNull(dispatch);this.execution=Objects.requireNonNull(execution);
        this.approvals=Objects.requireNonNull(approvals);this.rules=Objects.requireNonNull(rules);this.clock=Objects.requireNonNull(clock);
        if(!dispatch.usesDataSource(dataSource) || !execution.usesDataSource(dataSource))
            throw new IllegalArgumentException("Production TMS stores must share the application DataSource");
        commands=new ProductionDispatchStore(jdbc,dispatch);
        recommendations=new RecommendationDataAdapter(new RecommendationFactsReader(drivers,vehicles,jdbc,manager));
    }

    /** Starts or joins exactly one writable application JPA transaction. Outer rollback owns all facts. */
    public Written write(SessionPrincipal principal,UUID target,byte[] raw,String submittedKey,Action action) {
        if(target==null || raw==null || action==null)throw TmsFailure.invalid("request","請提供完整派工命令");
        var original=TmsValidation.parse(raw);var input=ProductionDispatchValidation.command(original,action);
        String key=TmsValidation.key(submittedKey),hash=TmsValidation.hash(original);
        return transaction.execute(status -> writeWithinTransaction(principal,target,input,key,hash,action));
    }

    /** Diagnostic read only: actual Reader → Adapter → Engine. Never invoked by a write command. */
    public RecommendationEngine.Result recommendations(SessionPrincipal principal,List<List<UUID>> combinations,
                                                       Instant start,Instant end,int limit) {
        if(TransactionSynchronizationManager.isActualTransactionActive()
            && !TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            throw new Failure("DIAGNOSTIC_WRITE_TRANSACTION");
        authorization.requireDispatchManager(principal);
        return recommendations.recommend(combinations,start,end,limit);
    }

    private Written writeWithinTransaction(SessionPrincipal principal,UUID target,Command input,
                                           String key,String hash,Action action) {
        requireTransaction();
        // UPMS's canonical global write lock precedes every FMS/TOM/TMS/approval lock.
        // It also protects the stored approver while D04 rechecks it later in this transaction.
        var actor=authorization.requireDispatchManagerForWrite(principal);
        var currentPolicy=readyPolicy();
        String path=path(target,action);
        if(!dispatch.tryKey(actor.id(),path,key))throw TmsFailure.conflict("IDEMPOTENCY_IN_PROGRESS","相同重送識別仍在處理");
        var prior=commands.replay(actor.id(),path,key);
        if(prior.isPresent()) {
            if(!prior.get().requestHash().equals(hash))throw TmsFailure.conflict("IDEMPOTENCY_KEY_REUSED","此重送識別已用於不同內容");
            return new Written(prior.get().result(),true,prior.get().originalJson());
        }
        TmsDtos.Assignment hint=action==Action.ASSIGN?null:dispatch.assignment(target,false);
        UUID taskId=hint==null?target:hint.taskId();
        try{dispatch.anchor(taskId,false);}catch(TmsFailure missing) {
            if(missing.status()==404 && tasks.find(taskId).isPresent())throw TmsFailure.conflict("INVALID_STATE","任務尚未形成已受理的派工來源");
            throw missing;
        }
        var driverIds=new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        var vehicleIds=new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        if(hint!=null) {
            driverIds.add(hint.driver().id());vehicleIds.add(hint.mainVehicle().id());
            if(hint.trailer()!=null)vehicleIds.add(hint.trailer().id());
        }
        if(action!=Action.REVOKE) {
            driverIds.add(input.driverId());vehicleIds.add(input.mainVehicleId());
            if(input.trailerId()!=null)vehicleIds.add(input.trailerId());
        }
        var lockedDrivers=new HashMap<UUID,DriverQueries.Snapshot>();
        var lockedVehicles=new HashMap<UUID,VehicleQueries.Snapshot>();
        for(UUID id:driverIds)lockedDrivers.put(id,drivers.lockCurrentForDispatch(id));
        for(UUID id:vehicleIds)lockedVehicles.put(id,vehicles.lockCurrentForDispatch(id));
        var source=tasks.lockCurrentForDispatch(taskId);
        var anchor=dispatch.anchor(taskId,true);
        if(anchor.generation()!=input.expectedGeneration())throw TmsFailure.conflict("VERSION_CONFLICT","任務派工版本已更新，請重新讀取",anchor.generation());
        if(anchor.generation()>=TmsValidation.MAX)throw TmsFailure.conflict("INVALID_STATE","任務派工版本已達上限");
        TmsDtos.Assignment old=null;
        if(hint!=null) {
            old=dispatch.assignment(target,true);
            if(!sameIdentity(hint,old) || !old.status().equals("ASSIGNED") || old.version()!=0
                || old.assignedGeneration()!=anchor.generation()
                || dispatch.current(taskId).filter(value->value.id().equals(target)).isEmpty())
                throw TmsFailure.conflict("INVALID_STATE","目前派工不能撤派或改派");
            dispatch.lockReservations(old.id());old=dispatch.assignment(target,true);
            if(!dispatch.effective(old))throw TmsFailure.conflict("INVALID_STATE","原派工的有效占用不完整");
            if(execution.started(old.id()))throw TmsFailure.conflict("INVALID_STATE","任務已出發，尚無核准的撤改處理流程");
        } else if(dispatch.current(taskId).isPresent())throw TmsFailure.conflict("INVALID_STATE","此任務已有有效派工");
        if(action==Action.REASSIGN && sameResources(old,input))throw TmsFailure.invalid("resources","改派必須至少變更一項資源");
        // Refresh the trusted rules after lock waits. Readiness never grants legal/qualification status.
        currentPolicy=readyPolicy();
        ProductionDispatchRules.Snapshot receiptPolicy=currentPolicy;
        DriverQueries.Snapshot driver=null;VehicleQueries.Snapshot main=null,trailer=null;
        if(action!=Action.REVOKE) {
            if(!Objects.equals(input.policyVersion(),currentPolicy.version()))throw new Failure("CONTEXT_MISMATCH");
            requireSource(anchor,source);
            driver=lockedDrivers.get(input.driverId());main=lockedVehicles.get(input.mainVehicleId());
            trailer=input.trailerId()==null?null:lockedVehicles.get(input.trailerId());
            if(!available(driver) || !available(main) || trailer!=null&&!available(trailer))
                throw TmsFailure.conflict("MASTER_UNAVAILABLE","資源行政來源目前不可用");
            requireFree(ResourceKind.DRIVER,input.driverId(),old);requireFree(ResourceKind.VEHICLE,input.mainVehicleId(),old);
            if(input.trailerId()!=null)requireFree(ResourceKind.VEHICLE,input.trailerId(),old);
            var assessment=rules.assess(source,driver,main,trailer);
            if(assessment==null || assessment.legal()!=ExceptionApprovalPolicy.Status.VERIFIED
                || assessment.safety()!=ExceptionApprovalPolicy.Status.VERIFIED
                || assessment.requiredQualification()!=ExceptionApprovalPolicy.Status.VERIFIED)
                throw new Failure("NON_WAIVABLE");
            if(assessment.violatedInternalRules()==null)throw new Failure("RULE_NOT_APPROVED");
            if(!assessment.violatedInternalRules().isEmpty() && input.approvalId()==null)throw new Failure("APPROVAL_REQUIRED");
            if(assessment.violatedInternalRules().isEmpty() && input.approvalId()!=null)throw new Failure("RULE_NOT_APPROVED");
            if(input.approvalId()!=null)commands.requireApprovalScope(input.approvalId(),old==null?null:old.id(),anchor.generation());
        } else {
            // Cancellation needs no new resource eligibility grant. Its policy identity is server-owned.
            receiptPolicy=commands.originalPolicy(old.id(),currentPolicy);
        }
        long generation=anchor.generation()+1;
        Instant now=now();
        Instant oldEndedAt=old==null?null:now;
        if(old!=null)dispatch.end(old,action==Action.REVOKE?"REVOKED":"SUPERSEDED",generation,actor.id(),now,input.reason());
        UUID created=action==Action.REVOKE?null:UUID.randomUUID();
        if(input.approvalId()!=null) {
            var context=new ExceptionApprovals.Context(TmsStore.SCOPE,taskId,anchor.generation(),source.source().orderVersion(),
                driver.id(),driver.version(),main.id(),main.version(),trailer==null?null:trailer.id(),trailer==null?null:trailer.version(),
                currentPolicy.version(),currentPolicy.digest());
            var consumption=approvals.consumeWithinTransaction(principal,input.approvalId(),context,created);
            // D04 reads the clock after all approval waits. Every new fact uses that exact time.
            now=consumption.consumedAt();
        }
        if(oldEndedAt!=null && now.isBefore(oldEndedAt))throw new Failure("CLOCK_ORDER");
        if(created!=null)dispatch.createAssignment(created,anchor,generation,driver(driver),vehicle(main),trailer==null?null:vehicle(trailer),
            source.source(),PolicyMode.SYNTHETIC_TEST_ONLY,actor.id(),now,input.reason(),old==null?null:old.id());
        dispatch.advance(anchor);
        String eventAction=switch(action){case ASSIGN->"ASSIGNED";case REASSIGN->"REASSIGNED";case REVOKE->"REVOKED";};
        UUID assignment=created==null?old.id():created;
        var event=new TmsDtos.Event(UUID.randomUUID(),eventAction,assignment,action==Action.REASSIGN?old.id():null,
            anchor.generation(),generation,actor.id(),now,input.reason());
        var result=new TmsDtos.CommandResult(taskId,generation,dispatch.assignment(assignment,event));
        dispatch.event(taskId,event,result);
        String original=commands.remember(actor.id(),path,key,hash,action,anchor,old,created,receiptPolicy,input.approvalId(),event,result,now,
            created==null?null:dispatch.sourceSnapshotDigest(source.source()));
        return new Written(result,false,original);
    }

    private ProductionDispatchRules.Snapshot readyPolicy() {
        var value=rules.snapshot();
        // A ready fixture is usable solely against the actual isolated synthetic database.
        if(value==null || !value.ready() || value.version()==null || !value.version().matches("[A-Za-z0-9._-]{1,64}")
            || value.digest()==null || !value.digest().matches("[0-9a-f]{64}")
            || !"xk_logistics_e2e".equals(jdbc.queryForObject("SELECT current_database()",String.class)))
            throw TmsFailure.conflict("POLICY_NOT_CONFIRMED","尚無已核准的正式組合與適格政策");
        return value;
    }
    private void requireTransaction() {
        Object connection=TransactionSynchronizationManager.getResource(dataSource);
        Object entity=TransactionSynchronizationManager.getResource(entityManagerFactory);
        if(!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            || !(connection instanceof ConnectionHolder holder) || !(entity instanceof EntityManagerHolder em)
            || !em.isSynchronizedWithTransaction() || !em.getEntityManager().isJoinedToTransaction())throw new Failure("TRANSACTION_REQUIRED");
        try {
            var bound=holder.getConnection();if(bound.getAutoCommit())throw new Failure("TRANSACTION_REQUIRED");
            var exposed=jpaDialect.getJdbcConnection(em.getEntityManager(),false);
            if(exposed==null)throw new Failure("TRANSACTION_REQUIRED");
            try{if(bound!=exposed.getConnection())throw new Failure("TRANSACTION_REQUIRED");}
            finally{jpaDialect.releaseJdbcConnection(exposed,em.getEntityManager());}
        } catch(java.sql.SQLException failure){throw new Failure("TRANSACTION_REQUIRED");}
        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT current_setting('transaction_read_only')='off'",Boolean.class)))
            throw new Failure("TRANSACTION_REQUIRED");
    }
    private static String path(UUID target,Action action) {
        return action==Action.ASSIGN?"/api/v2/tms/tasks/"+target+"/dispatch-confirmations":
            "/api/v2/tms/dispatches/"+target+(action==Action.REVOKE?"/revoke":"/reassign");
    }
    private void requireFree(ResourceKind kind,UUID resource,TmsDtos.Assignment own) {
        var occupied=dispatch.occupation(kind,resource,true);
        if(occupied.isPresent() && (own==null || !occupied.get().assignmentId().equals(own.id()) || !occupied.get().taskId().equals(own.taskId())))
            throw TmsFailure.conflict("RESOURCE_OCCUPIED","資源已有其他有效占用");
    }
    private static void requireSource(TmsStore.Anchor anchor,TaskQueries.Current current) {
        if(current==null || current.source()==null || !current.accepted() || !current.source().taskId().equals(anchor.taskId())
            || !current.source().orderId().equals(anchor.orderId()) || current.source().orderVersion()!=anchor.sourceOrderVersion()
            || current.source().item()==null || !("CONTAINER".equals(current.source().item().itemKind()) || "CARGO".equals(current.source().item().itemKind())))
            throw TmsFailure.conflict("INVALID_STATE","任務來源已變更或不是 OPEN+ACCEPTED");
        if(!current.prerequisiteReady())throw TmsFailure.conflict("PREREQUISITE_NOT_READY","前置任務尚無已核准的完成或交接證據");
    }
    private static boolean available(DriverQueries.Snapshot value){return value!=null && value.employmentStatus()==EmploymentStatus.ACTIVE && value.dutyStatus()==DutyStatus.ON_DUTY && value.licenseTypeEnabled();}
    private static boolean available(VehicleQueries.Snapshot value){return value!=null && value.administrativeStatus()==AdministrativeStatus.AVAILABLE && value.vehicleTypeEnabled();}
    private static TmsDtos.DriverSnapshot driver(DriverQueries.Snapshot value){return new TmsDtos.DriverSnapshot(value.id(),value.driverCode(),value.name(),value.version());}
    private static TmsDtos.VehicleSnapshot vehicle(VehicleQueries.Snapshot value){return new TmsDtos.VehicleSnapshot(value.id(),value.plateNo(),value.vehicleType(),value.vehicleTypeCode(),value.vehicleTypeLabel(),value.version());}
    private static boolean sameIdentity(TmsDtos.Assignment first,TmsDtos.Assignment second){return first.id().equals(second.id()) && first.taskId().equals(second.taskId()) && first.driver().id().equals(second.driver().id()) && first.mainVehicle().id().equals(second.mainVehicle().id()) && Objects.equals(first.trailer()==null?null:first.trailer().id(),second.trailer()==null?null:second.trailer().id());}
    private static boolean sameResources(TmsDtos.Assignment old,Command input){return old.driver().id().equals(input.driverId()) && old.mainVehicle().id().equals(input.mainVehicleId()) && Objects.equals(old.trailer()==null?null:old.trailer().id(),input.trailerId());}
    private Instant now(){return clock.instant().truncatedTo(ChronoUnit.MICROS);}
}
