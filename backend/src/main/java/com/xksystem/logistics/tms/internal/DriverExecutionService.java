package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tms.TmsValidation;
import com.xksystem.logistics.tms.driver.*;
import com.xksystem.logistics.tms.driver.DriverExecutionDtos.*;
import com.xksystem.logistics.tms.driver.photo.*;
import com.xksystem.logistics.tom.TaskQueries;
import com.xksystem.logistics.upms.UpmsAuthorization;
import com.xksystem.logistics.upms.security.SessionPrincipal;
import com.xksystem.logistics.upms.security.UpmsSessions;
import jakarta.persistence.EntityManagerFactory;
import jakarta.servlet.http.HttpSession;
import java.io.InputStream;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Unregistered internal engineering engine. No normal controller, bean, provider
 * or activation property exists. Positive rules work only in the actual isolated
 * synthetic database; customer policies remain unavailable.
 */
public final class DriverExecutionService {
    public record Written(Result data,boolean replayed,String originalJson) {}
    private record Scope(ExecutionService.Owned owned,DriverExecutionStore.Run run,
                         DriverExecutionRules.Context context,DriverExecutionRules.Snapshot rules) {}
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final EntityManagerFactory entityManagerFactory;
    private final JpaDialect dialect;
    private final TransactionTemplate transaction;
    private final TransactionTemplate diagnostic;
    private final ExecutionService access;
    private final UpmsAuthorization authorization;
    private final DriverQueries drivers;
    private final VehicleQueries vehicles;
    private final TaskQueries tasks;
    private final TmsStore dispatch;
    private final DriverExecutionRules rules;
    private final DriverPhotoStorage photos;
    private final Clock clock;
    private final DriverExecutionStore store;
    private final JsonMapper json;

    public DriverExecutionService(JdbcTemplate jdbc,PlatformTransactionManager manager,ExecutionService access,
            UpmsAuthorization authorization,DriverQueries drivers,VehicleQueries vehicles,TaskQueries tasks,TmsStore dispatch,
            DriverExecutionRules rules,DriverPhotoStorage photos,Clock clock,JsonMapper json){
        this.jdbc=Objects.requireNonNull(jdbc);
        if(!(manager instanceof JpaTransactionManager jpa)||jpa.getDataSource()==null||jpa.getDataSource()!=jdbc.getDataSource())
            throw new IllegalArgumentException("Driver engine JPA/JDBC must share the application DataSource");
        dataSource=jpa.getDataSource();entityManagerFactory=Objects.requireNonNull(jpa.getEntityManagerFactory());dialect=Objects.requireNonNull(jpa.getJpaDialect());
        if(!dispatch.usesDataSource(dataSource))throw new IllegalArgumentException("TMS source must use the same DataSource");
        transaction=new TransactionTemplate(manager);diagnostic=new TransactionTemplate(manager);diagnostic.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.access=Objects.requireNonNull(access);this.authorization=Objects.requireNonNull(authorization);
        this.drivers=Objects.requireNonNull(drivers);this.vehicles=Objects.requireNonNull(vehicles);this.tasks=Objects.requireNonNull(tasks);this.dispatch=dispatch;
        this.rules=Objects.requireNonNull(rules);this.photos=Objects.requireNonNull(photos);this.clock=Objects.requireNonNull(clock);this.json=Objects.requireNonNull(json);
        store=new DriverExecutionStore(jdbc,json);
    }

    /** Read-only in business effects; the lock-capable transaction creates no ACK/run/receipt. */
    public List<Task> tasks(SessionPrincipal principal,HttpSession session){return transaction.execute(status->{
        requireTransaction();var actor=authorization.requireDriverSelfWithLocks(principal);UpmsSessions.requireCurrent(session,principal,clock);var initialPolicy=baseReady();
        var driver=drivers.currentBoundDriverWithLock(actor.id()).orElseThrow(DriverExecutionFailure::missing);
        var result=new ArrayList<Task>();
        for(UUID assignment:store.activeAssignments(driver.id())){
            if(store.legacy(assignment))continue;
            var s=scope(principal,assignment,session,null);result.add(task(s.owned(),s.run()));
        }
        UpmsSessions.requireCurrent(session,principal,clock);if(!initialPolicy.equals(baseReady()))throw policy();return List.copyOf(result);
    });}
    public Detail detail(SessionPrincipal principal,UUID assignment,HttpSession session){return transaction.execute(status->{
        requireTransaction();var s=scope(principal,assignment,session,null);var a=s.owned().assignment();var source=a.source();
        boolean readable=s.rules().photoReadAllowed();boolean enabled=rules.permits(s.context(),Action.ACK);
        var policy=new Policy(enabled,readable,enabled?null:"QUALIFICATION_NOT_CONFIRMED",DriverPhotoValidator.MAX_BYTES,
                DriverPhotoValidator.MAX_SIDE,DriverPhotoValidator.MAX_PHOTOS_PER_MILESTONE,List.of("image/jpeg","image/png"));
        var result=new Detail(task(s.owned(),s.run()),source.pickupAddress(),source.deliveryAddress(),source.siteContact(),source.plannedStartAt(),source.plannedEndAt(),
                a.mainVehicle().plateNo(),a.trailer()==null?null:a.trailer().plateNo(),policy,readable?store.photos(assignment):List.of(),store.exceptions(assignment),store.events(assignment));
        end(principal,session,s,null);return result;
    });}

    public Written write(SessionPrincipal principal,UUID assignment,byte[] raw,String submittedKey,Action action,HttpSession session){
        if(assignment==null||raw==null||action==null)throw DriverExecutionFailure.invalid("請提供完整司機命令");
        var input=DriverExecutionValidation.command(raw,action);String key=TmsValidation.key(submittedKey),path=DriverExecutionValidation.path(assignment,action);
        return transaction.execute(status->{
            requireTransaction();var actor=authorization.requireDriverSelf(principal);key(actor.id(),path,key);
            var s=scope(principal,assignment,session,action);var prior=replay(s,path,key,input.hash());if(prior!=null)return prior;
            store.claim(assignment);var before=store.run(assignment,true).orElse(null);checkVersion(s,before,input.expectedGeneration(),input.expectedExecutionVersion());
            Instant now=now();UUID eventId=UUID.randomUUID(),receiptId=UUID.randomUUID();
            Phase from=before==null?Phase.WAITING:before.phase(),to=from;long fromVersion=before==null?0:before.version(),toVersion=fromVersion;
            UUID exceptionId=null;ExceptionCase caseResult=null;Submission submission=null;
            if(action==Action.ACK){
                if(before!=null)throw state("ALREADY_ACCEPTED","本人已接受此派工");
                if(now.isBefore(s.owned().assignment().assignedAt()))throw state("CLOCK_ORDER","伺服器時間早於派工事實");
                store.acknowledge(s.owned(),input.expectedGeneration(),s.rules(),now,eventId);
            }else{
                if(before==null)throw state("ACK_REQUIRED","請先接受此派工");
                clock(before,now);
                switch(action){
                    case DEPART -> {phase(before,Phase.WAITING);requiredPhotos(s,before,input.photoIds(),Purpose.DEPARTURE,null,null,null);to=Phase.DEPARTED;toVersion=1;}
                    case PROGRESS -> {phase(before,Phase.DEPARTED);to=Phase.IN_PROGRESS;toVersion=2;}
                    case ARRIVE -> {phase(before,Phase.IN_PROGRESS);requiredPhotos(s,before,input.photoIds(),Purpose.ARRIVAL,null,null,null);to=Phase.AWAITING_COMPLETION;toVersion=3;}
                    case SUBMIT -> {
                        phase(before,Phase.AWAITING_COMPLETION);
                        if(store.submission(assignment).isPresent())throw state("ALREADY_SUBMITTED","已提交完成，等待管理確認");
                        if(store.blocking(assignment)!=0)throw state("UNRESOLVED_EXCEPTIONS","仍有未解除的異常");
                        verifyArrival(s,before);UUID id=UUID.randomUUID();store.submission(before,s.owned().actorId(),id,receiptId,now);submission=new Submission(id,now,before.version(),"PENDING_ADMIN_CONFIRMATION");
                    }
                    case REPORT_EXCEPTION -> {
                        requiredPhotos(s,before,input.photoIds(),Purpose.EXCEPTION,null,null,null);
                        exceptionId=UUID.randomUUID();store.report(before,s.owned().actorId(),exceptionId,input.reason(),now);
                        store.caseEvent(eventId,exceptionId,0,0,null,input.reason());
                        caseResult=withEvent(store.exception(assignment,exceptionId,false),new ExceptionEvent(eventId,"REPORT_EXCEPTION",0,0,input.reason(),now,null,input.photoIds()));
                    }
                    case SUPPLEMENT -> {
                        exceptionId=input.exceptionId();var old=store.exception(assignment,exceptionId,true);active(old,input.requestId(),input.expectedCaseVersion(),now);
                        requiredPhotos(s,before,input.photoIds(),Purpose.EXCEPTION,exceptionId,input.requestId(),input.expectedCaseVersion());
                        if(input.photoIds().isEmpty())throw state("EVIDENCE_REQUIRED","補件至少需要一張有效照片");
                        store.supplement(old);store.caseEvent(eventId,exceptionId,old.version(),old.version()+1,input.requestId(),input.reason());
                        caseResult=withEvent(store.exception(assignment,exceptionId,false),new ExceptionEvent(eventId,"SUPPLEMENT",old.version(),old.version()+1,input.reason(),now,input.requestId(),input.photoIds()));
                    }
                    default -> throw DriverExecutionFailure.invalid("不支援此司機命令");
                }
                store.advance(before,to,toVersion,action==Action.DEPART?now:before.departedAt(),now,eventId);
            }
            end(principal,session,s,action);var after=store.run(assignment,false).orElseThrow();
            var event=new Event(eventId,action,from,to,fromVersion,toVersion,now,input.photoIds(),exceptionId);
            var result=new Result(assignment,s.owned().assignment().taskId(),after.generation(),store.execution(assignment,after),event,null,caseResult,submission);
            store.links(eventId,input.photoIds(),action);String original=store.remember(s.owned(),before,after,receiptId,result,path,key,input.hash());
            end(principal,session,s,action);
            return new Written(result,false,original);
        });
    }

    public Written upload(SessionPrincipal principal,UUID assignment,long generation,long version,String purposeText,
            UUID exception,UUID request,Long caseVersion,String media,InputStream input,String submittedKey,HttpSession session){
        final Purpose purpose;try{purpose=Purpose.valueOf(purposeText);}catch(RuntimeException bad){throw DriverExecutionFailure.invalid("請提供有效照片用途");}
        if(assignment==null||generation<0||generation>TmsValidation.MAX||version<0||version>3)throw DriverExecutionFailure.invalid("請提供有效派工及執行版本");
        if((exception==null||request==null||caseVersion==null)&&!(exception==null&&request==null&&caseVersion==null)
            ||exception!=null&&purpose!=Purpose.EXCEPTION)throw DriverExecutionFailure.invalid("補件照片需完整指定異常及請求版本");
        String key=TmsValidation.key(submittedKey),path=DriverExecutionValidation.path(assignment,Action.UPLOAD_PHOTO);
        // Do not hold global authorization/resource locks while a remote client sends bytes.
        transaction.execute(status->{requireTransaction();var s=scope(principal,assignment,session,Action.UPLOAD_PHOTO);if(!s.rules().photoReadAllowed())throw policy();return null;});
        DriverPhotoContent content=DriverPhotoValidator.validate(input,media);String hash=uploadHash(generation,version,purpose,exception,request,caseVersion,content);
        return transaction.execute(status->{
            requireTransaction();var actor=authorization.requireDriverSelf(principal);key(actor.id(),path,key);
            var s=scope(principal,assignment,session,Action.UPLOAD_PHOTO);if(!s.rules().photoReadAllowed())throw policy();var prior=replay(s,path,key,hash);if(prior!=null)return prior;
            store.claim(assignment);var before=store.run(assignment,true).orElse(null);checkVersion(s,before,generation,version);
            if(before==null)throw state("ACK_REQUIRED","請先接受此派工");
            if(purpose==Purpose.DEPARTURE)phase(before,Phase.WAITING);
            if(purpose==Purpose.ARRIVAL)phase(before,Phase.IN_PROGRESS);
            ExceptionCase supplementCase=exception==null?null:store.exception(assignment,exception,true);
            if(supplementCase!=null)active(supplementCase,request,caseVersion,now());
            if(store.photoCount(assignment,purpose,version,exception,request)>=DriverPhotoValidator.MAX_PHOTOS_PER_MILESTONE)
                throw state("PHOTO_LIMIT","此階段最多五張照片");
            var intent=new DriverPhotoStorage.Intent(assignment,before.taskId(),before.driverId(),generation,version,purpose.name(),intentHash(actor.id(),path,key),content.sha256());
            if(!intentLock(intent.idempotencyDigest()))throw state("IDEMPOTENCY_IN_PROGRESS","相同照片意圖仍在處理");
            var object=photos.putOnce(intent,content);
            DriverPhotoValidator.readVerified(photos,object,content.contentType(),content.width(),content.height());
            if(!object.sha256().equals(content.sha256())||object.bytes()!=content.byteCount())throw DriverPhotoFailure.integrity();
            end(principal,session,s,Action.UPLOAD_PHOTO);Instant now=now();clock(before,now);
            if(supplementCase!=null)active(supplementCase,request,caseVersion,now);
            UUID eventId=UUID.randomUUID(),receiptId=UUID.randomUUID();
            var photo=new Photo(UUID.randomUUID(),assignment,before.taskId(),generation,version,purpose,content.contentType(),content.byteCount(),content.width(),content.height(),content.sha256(),now,exception,request,caseVersion);
            store.photo(s.owned(),object.objectId(),photo);var after=store.advance(before,before.phase(),before.version(),before.departedAt(),now,eventId);
            var event=new Event(eventId,Action.UPLOAD_PHOTO,before.phase(),before.phase(),version,version,now,List.of(photo.id()),exception);
            var result=new Result(assignment,before.taskId(),generation,store.execution(assignment,after),event,photo,null,null);
            store.links(eventId,List.of(photo.id()),Action.UPLOAD_PHOTO);var original=store.remember(s.owned(),before,after,receiptId,result,path,key,hash);
            end(principal,session,s,Action.UPLOAD_PHOTO);
            return new Written(result,false,original);
        });
    }

    public ReadPhoto content(SessionPrincipal principal,UUID assignment,UUID photo,HttpSession session){return transaction.execute(status->{
        requireTransaction();var s=scope(principal,assignment,session,null);if(!s.rules().photoReadAllowed())throw policy();
        var stored=store.photo(assignment,photo).orElseThrow(DriverExecutionFailure::missing);var p=stored.value();
        if(!stored.driverId().equals(s.owned().driverId())||p.generation()!=s.owned().assignment().assignedGeneration())throw DriverExecutionFailure.missing();
        var object=new DriverPhotoStorage.ObjectRef(stored.objectId(),p.sha256(),p.byteSize());
        var bytes=DriverPhotoValidator.readVerified(photos,object,p.contentType(),p.width(),p.height()).bytes();
        end(principal,session,s,null);return new ReadPhoto(p,bytes);
    });}
    /** Operator diagnostic only. No endpoint, scheduled purge or production deletion exists. */
    public List<Orphan> inspectOrphans(){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw state("DIAGNOSTIC_TRANSACTION","孤兒檢視需獨立的新鮮讀取交易");
        return diagnostic.execute(status->{
        requireTransaction();baseReady();var result=new ArrayList<Orphan>();
        for(var object:photos.inspect()){
            if(!intentLock(object.intent().idempotencyDigest())){result.add(new Orphan(object.object().objectId(),object.object().sha256(),"IN_FLIGHT_NOT_QUARANTINED"));continue;}
            if(!store.objectReferenced(object.object().objectId())){
                photos.quarantine(object.object(),"NO_COMMITTED_METADATA");result.add(new Orphan(object.object().objectId(),object.object().sha256(),"QUARANTINED_PRESERVED"));
            }
        }
        return List.copyOf(result);
    });}

    private Scope scope(SessionPrincipal principal,UUID assignment,HttpSession session,Action action){
        var owned=access.current(principal,assignment,session);if(store.legacy(assignment))throw DriverExecutionFailure.missing();
        var a=owned.assignment();var anchor=dispatch.anchor(a.taskId(),true);
        if(a.assignedGeneration()!=anchor.generation())throw state("GENERATION_CONFLICT","派工Generation已更新");
        var source=tasks.lockCurrentForDispatch(a.taskId());var main=vehicles.lockCurrentForDispatch(a.mainVehicle().id());
        var trailer=a.trailer()==null?null:vehicles.lockCurrentForDispatch(a.trailer().id());
        var context=new DriverExecutionRules.Context(assignment,a.assignedGeneration(),source,owned.driver(),main,trailer);
        var snapshot=baseReady();if(a.policyMode()!=PolicyMode.SYNTHETIC_TEST_ONLY)throw policy();
        if(action!=null&&!rules.permits(context,action))throw state("QUALIFICATION_NOT_CONFIRMED","必要資格或操作政策尚未確認");
        var run=store.run(assignment,true).orElse(null);
        if(run!=null&&(!run.driverId().equals(owned.driverId())||!run.taskId().equals(a.taskId())||run.generation()!=anchor.generation()))throw DriverExecutionFailure.missing();
        if(run!=null&&(!run.policyVersion().equals(snapshot.version())||!run.policyDigest().equals(snapshot.digest())))throw state("POLICY_VERSION_CONFLICT","執行政策版本已變更");
        UpmsSessions.requireCurrent(session,principal,clock);return new Scope(owned,run,context,snapshot);
    }
    private DriverExecutionRules.Snapshot baseReady(){
        var snapshot=rules.snapshot();
        if(snapshot==null||snapshot.mode()!=PolicyMode.SYNTHETIC_TEST_ONLY||!snapshot.executionAllowed()
            ||snapshot.version()==null||!snapshot.version().matches("[A-Za-z0-9._-]{1,64}")||snapshot.digest()==null||!snapshot.digest().matches("[0-9a-f]{64}")
            ||photos.mode()!=PolicyMode.SYNTHETIC_TEST_ONLY||!"xk_logistics_e2e".equals(jdbc.queryForObject("SELECT current_database()",String.class)))throw policy();
        return snapshot;
    }
    private void end(SessionPrincipal principal,HttpSession session,Scope previous,Action action){
        UpmsSessions.requireCurrent(session,principal,clock);var current=baseReady();
        if(!current.version().equals(previous.rules().version())||!current.digest().equals(previous.rules().digest())
            ||current.photoReadAllowed()!=previous.rules().photoReadAllowed()
            ||action!=null&&!rules.permits(previous.context(),action))throw state("POLICY_VERSION_CONFLICT","執行政策或資格已變更");
    }
    private Task task(ExecutionService.Owned owned,DriverExecutionStore.Run run){var a=owned.assignment();var source=a.source();return new Task(a.id(),a.taskId(),source.taskNo(),source.taskKind(),source.pickupName(),source.deliveryName(),a.assignedGeneration(),store.execution(a.id(),run));}
    private Written replay(Scope s,String path,String key,String hash){
        var prior=store.receipt(s.owned().actorId(),path,key);if(prior.isEmpty())return null;var p=prior.get();
        if(!p.driverId().equals(s.owned().driverId())||!p.result().assignmentId().equals(s.owned().assignment().id())||p.result().generation()!=s.owned().assignment().assignedGeneration())throw DriverExecutionFailure.missing();
        if(!p.hash().equals(hash))throw state("IDEMPOTENCY_KEY_REUSED","此重送識別已用於不同內容");
        return new Written(p.result(),true,p.originalJson());
    }
    private void checkVersion(Scope scope,DriverExecutionStore.Run run,long generation,long version){
        if(generation!=scope.owned().assignment().assignedGeneration()||run!=null&&run.generation()!=generation)throw state("GENERATION_CONFLICT","派工Generation已更新");
        long actual=run==null?0:run.version();if(version!=actual)throw DriverExecutionFailure.version(actual);
    }
    private void requiredPhotos(Scope s,DriverExecutionStore.Run run,List<UUID> ids,Purpose purpose,UUID exception,UUID request,Long caseVersion){
        if((purpose==Purpose.DEPARTURE||purpose==Purpose.ARRIVAL)&&ids.isEmpty())throw state("EVIDENCE_REQUIRED","此階段至少需要一張有效照片");
        if(!s.rules().photoReadAllowed())throw policy();
        for(UUID id:ids){var stored=store.photo(run.assignmentId(),id).orElseThrow(()->state("EVIDENCE_INVALID","所選照片不符目前操作"));var p=stored.value();
            if(!stored.driverId().equals(run.driverId())||p.generation()!=run.generation()||p.executionVersion()!=run.version()||p.purpose()!=purpose
                ||!Objects.equals(p.exceptionId(),exception)||!Objects.equals(p.requestId(),request)||!Objects.equals(p.caseVersion(),caseVersion)||store.selected(id))throw state("EVIDENCE_INVALID","所選照片不符目前操作");
            DriverPhotoValidator.readVerified(photos,new DriverPhotoStorage.ObjectRef(stored.objectId(),p.sha256(),p.byteSize()),p.contentType(),p.width(),p.height());
        }
    }
    private void verifyArrival(Scope s,DriverExecutionStore.Run run){
        var arrival=store.events(run.assignmentId()).stream().filter(e->e.action()==Action.ARRIVE).findFirst().orElseThrow(()->state("EVIDENCE_REQUIRED","缺少原抵達證據"));
        if(arrival.photoIds().isEmpty()||!s.rules().photoReadAllowed())throw state("EVIDENCE_REQUIRED","缺少原抵達證據");
        for(UUID id:arrival.photoIds()){var stored=store.photo(run.assignmentId(),id).orElseThrow(()->state("EVIDENCE_INVALID","抵達證據不可用"));var p=stored.value();
            if(p.purpose()!=Purpose.ARRIVAL||p.executionVersion()!=2||p.generation()!=run.generation()||!stored.driverId().equals(run.driverId()))throw state("EVIDENCE_INVALID","抵達證據不符原始來源");
            DriverPhotoValidator.readVerified(photos,new DriverPhotoStorage.ObjectRef(stored.objectId(),p.sha256(),p.byteSize()),p.contentType(),p.width(),p.height());
        }
    }
    private static ExceptionCase withEvent(ExceptionCase before,ExceptionEvent event){var events=new ArrayList<>(before.history());events.add(event);return new ExceptionCase(before.id(),before.assignmentId(),before.generation(),before.reportedExecutionVersion(),before.reason(),before.reportedAt(),before.status(),before.version(),before.activeRequest(),events);}
    private static void active(ExceptionCase value,UUID request,Long expected,Instant now){if(expected==null||value.version()!=expected)throw state("CASE_VERSION_CONFLICT","異常版本已更新");if(!value.status().equals("NEEDS_SUPPLEMENT")||value.activeRequest()==null||!value.activeRequest().id().equals(request)||value.activeRequest().caseVersion()!=expected)throw state("INVALID_REQUEST_STATE","目前沒有對應的補件請求");if(now.isBefore(value.activeRequest().requestedAt()))throw state("CLOCK_ORDER","伺服器時間早於補件請求");}
    private static void phase(DriverExecutionStore.Run run,Phase expected){if(run.phase()!=expected)throw state("INVALID_STATE","目前階段不能執行此操作");}
    private static void clock(DriverExecutionStore.Run run,Instant now){if(now.isBefore(run.updatedAt()))throw state("CLOCK_ORDER","伺服器時間早於既有事實");}
    private void key(UUID actor,String path,String key){if(!dispatch.tryKey(actor,path,key))throw state("IDEMPOTENCY_IN_PROGRESS","相同重送識別仍在處理");}
    private Instant now(){return clock.instant().truncatedTo(ChronoUnit.MICROS);}
    private String uploadHash(long generation,long version,Purpose purpose,UUID exception,UUID request,Long caseVersion,DriverPhotoContent content){var n=json.createObjectNode().put("expectedGeneration",generation).put("expectedExecutionVersion",version).put("purpose",purpose.name()).put("contentType",content.contentType()).put("byteSize",content.byteCount()).put("sha256",content.sha256());if(exception==null)n.putNull("exceptionId").putNull("requestId").putNull("expectedCaseVersion");else n.put("exceptionId",exception.toString()).put("requestId",request.toString()).put("expectedCaseVersion",caseVersion);return TmsValidation.hash(n);}
    private String intentHash(UUID actor,String path,String key){return TmsValidation.hash(json.createObjectNode().put("actor",actor.toString()).put("path",path).put("key",key));}
    private boolean intentLock(String digest){long key=Long.parseUnsignedLong(digest.substring(0,16),16);return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)",Boolean.class,key));}
    private static DriverExecutionFailure state(String code,String message){return DriverExecutionFailure.conflict(code,message);}
    private static DriverExecutionFailure policy(){return state("POLICY_NOT_CONFIRMED","尚無已核准的正式司機政策、私有儲存或讀取權");}
    private void requireTransaction(){
        Object connection=TransactionSynchronizationManager.getResource(dataSource),entity=TransactionSynchronizationManager.getResource(entityManagerFactory);
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!(connection instanceof ConnectionHolder holder)||!(entity instanceof EntityManagerHolder em)||!em.isSynchronizedWithTransaction()||!em.getEntityManager().isJoinedToTransaction())throw state("TRANSACTION_REQUIRED","需要一致的應用交易");
        try{var bound=holder.getConnection();if(bound.getAutoCommit())throw state("TRANSACTION_REQUIRED","需要一致的應用交易");var exposed=dialect.getJdbcConnection(em.getEntityManager(),false);if(exposed==null)throw state("TRANSACTION_REQUIRED","需要一致的應用交易");try{if(bound!=exposed.getConnection())throw state("TRANSACTION_REQUIRED","需要一致的應用交易");}finally{dialect.releaseJdbcConnection(exposed,em.getEntityManager());}}
        catch(java.sql.SQLException bad){throw state("TRANSACTION_REQUIRED","需要一致的應用交易");}
        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT current_setting('transaction_read_only')='off'",Boolean.class)))throw state("TRANSACTION_REQUIRED","需要可寫應用交易");
    }
}
