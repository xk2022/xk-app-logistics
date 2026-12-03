package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.tms.driver.DriverExecutionDtos.*;
import com.xksystem.logistics.tms.driver.DriverExecutionFailure;
import com.xksystem.logistics.tms.driver.DriverExecutionRules;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Own additive persistence. Unregistered; every call joins the engine's application transaction. */
final class DriverExecutionStore {
    record Run(UUID assignmentId,UUID taskId,UUID driverId,long generation,Phase phase,long version,
               UUID actorId,Instant acceptedAt,Instant departedAt,Instant updatedAt,String policyVersion,
               String policyDigest,UUID lastEventId) {}
    record Receipt(String hash,UUID driverId,Result result,String originalJson) {}
    record StoredPhoto(UUID driverId,UUID objectId,Photo value) {}
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    DriverExecutionStore(JdbcTemplate jdbc,JsonMapper json){this.jdbc=jdbc;this.json=json;}

    Optional<Run> run(UUID assignment,boolean lock){
        var rows=jdbc.queryForList("SELECT * FROM logistics.tms_driver_run WHERE assignment_id=?"+(lock?" FOR UPDATE":""),assignment);
        return rows.isEmpty()?Optional.empty():Optional.of(run(rows.getFirst()));
    }
    private Run run(Map<String,Object> r){return new Run(id(r,"assignment_id"),id(r,"task_id"),id(r,"driver_id"),number(r,"generation"),Phase.valueOf(text(r,"phase")),number(r,"version"),id(r,"actor_id"),at(r,"accepted_at"),at(r,"departed_at"),at(r,"updated_at"),text(r,"policy_version"),text(r,"policy_digest"),id(r,"last_event_id"));}
    void claim(UUID assignment){jdbc.queryForObject("SELECT logistics.claim_execution_protocol(?,'DRIVER_005')",Object.class,assignment);}
    boolean legacy(UUID assignment){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM logistics.tms_execution_protocol WHERE assignment_id=? AND protocol='LEGACY_V1')",Boolean.class,assignment));}
    List<UUID> activeAssignments(UUID driver){return jdbc.queryForList("SELECT a.id FROM logistics.tms_assignment a JOIN logistics.tms_task_dispatch t ON t.task_id=a.task_id WHERE a.driver_id=? AND a.status='ASSIGNED' AND t.company_scope=? ORDER BY a.assigned_at,a.id",driver,TmsStore.SCOPE).stream().map(r->id(r,"id")).toList();}
    Optional<Receipt> receipt(UUID actor,String path,String key){
        var rows=jdbc.queryForList("SELECT request_hash,driver_id,original_data::text AS original_json FROM logistics.tms_driver_command WHERE company_scope=? AND actor_id=? AND http_method='POST' AND canonical_path=? AND idempotency_key=?",TmsStore.SCOPE,actor,path,key);
        if(rows.isEmpty())return Optional.empty();var r=rows.getFirst();var raw=text(r,"original_json");
        return Optional.of(new Receipt(text(r,"request_hash"),id(r,"driver_id"),json.readValue(raw,Result.class),raw));
    }
    void acknowledge(ExecutionService.Owned owned,long generation,DriverExecutionRules.Snapshot rules,Instant now,UUID head){
        var a=owned.assignment();jdbc.update("INSERT INTO logistics.tms_driver_run(assignment_id,task_id,driver_id,generation,phase,version,actor_id,accepted_at,departed_at,updated_at,policy_version,policy_digest,last_event_id) VALUES (?,?,?,?,'WAITING',0,?,?,NULL,?,?,?,?)",a.id(),a.taskId(),owned.driverId(),generation,owned.actorId(),timestamp(now),timestamp(now),rules.version(),rules.digest(),head);
    }
    Run advance(Run before,Phase phase,long version,Instant departed,Instant now,UUID head){
        if(jdbc.update("UPDATE logistics.tms_driver_run SET phase=?,version=?,departed_at=?,updated_at=?,last_event_id=? WHERE assignment_id=? AND last_event_id=?",phase.name(),version,timestamp(departed),timestamp(now),head,before.assignmentId(),before.lastEventId())!=1)throw new IllegalStateException("Driver run head changed");
        return run(before.assignmentId(),false).orElseThrow();
    }
    Execution execution(UUID assignment,Run r){
        var witness=submission(assignment).orElse(null);
        return new Execution(r==null?Phase.WAITING:r.phase(),r==null?0:r.version(),r==null?null:r.acceptedAt(),r==null?null:r.departedAt(),witness==null?null:witness.submittedAt(),witness==null?"NOT_SUBMITTED":"PENDING_ADMIN_CONFIRMATION");
    }
    Optional<Submission> submission(UUID assignment){
        var rows=jdbc.queryForList("SELECT id,submitted_at,execution_version FROM logistics.tms_driver_submission WHERE assignment_id=?",assignment);
        return rows.isEmpty()?Optional.empty():Optional.of(new Submission(id(rows.getFirst(),"id"),at(rows.getFirst(),"submitted_at"),number(rows.getFirst(),"execution_version"),"PENDING_ADMIN_CONFIRMATION"));
    }
    void submission(Run run,UUID actor,UUID id,UUID receipt,Instant now){
        var arrival=jdbc.queryForObject("SELECT id FROM logistics.tms_driver_event WHERE assignment_id=? AND action='ARRIVE'",UUID.class,run.assignmentId());
        jdbc.update("INSERT INTO logistics.tms_driver_submission(id,assignment_id,generation,execution_version,actor_id,submitted_at,source_arrival_event_id,receipt_id) VALUES (?,?,?,3,?,?,?,?)",id,run.assignmentId(),run.generation(),actor,timestamp(now),arrival,receipt);
    }
    List<Photo> photos(UUID assignment){return jdbc.queryForList("SELECT * FROM logistics.tms_driver_photo WHERE assignment_id=? ORDER BY verified_at,id",assignment).stream().map(this::photo).toList();}
    Optional<StoredPhoto> photo(UUID assignment,UUID photo){
        var rows=jdbc.queryForList("SELECT * FROM logistics.tms_driver_photo WHERE assignment_id=? AND id=?",assignment,photo);
        if(rows.isEmpty())return Optional.empty();var r=rows.getFirst();return Optional.of(new StoredPhoto(id(r,"driver_id"),id(r,"object_id"),photo(r)));
    }
    private Photo photo(Map<String,Object> r){return new Photo(id(r,"id"),id(r,"assignment_id"),id(r,"task_id"),number(r,"generation"),number(r,"execution_version"),Purpose.valueOf(text(r,"purpose")),text(r,"content_type"),number(r,"byte_size"),(int)number(r,"width"),(int)number(r,"height"),text(r,"sha256"),at(r,"verified_at"),id(r,"exception_id"),id(r,"request_id"),r.get("case_version")==null?null:number(r,"case_version"));}
    long photoCount(UUID assignment,Purpose purpose,long executionVersion,UUID exception,UUID request){return jdbc.queryForObject("SELECT count(*) FROM logistics.tms_driver_photo WHERE assignment_id=? AND purpose=? AND execution_version=? AND exception_id IS NOT DISTINCT FROM ? AND request_id IS NOT DISTINCT FROM ?",Long.class,assignment,purpose.name(),executionVersion,exception,request);}
    void photo(ExecutionService.Owned owned,UUID object,Photo p){
        jdbc.update("INSERT INTO logistics.tms_driver_photo(id,assignment_id,task_id,driver_id,generation,execution_version,purpose,object_id,sha256,content_type,byte_size,width,height,verified_at,exception_id,request_id,case_version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",p.id(),p.assignmentId(),p.taskId(),owned.driverId(),p.generation(),p.executionVersion(),p.purpose().name(),object,p.sha256(),p.contentType(),p.byteSize(),p.width(),p.height(),timestamp(p.verifiedAt()),p.exceptionId(),p.requestId(),p.caseVersion());
    }
    boolean selected(UUID photo){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM logistics.tms_driver_event_photo WHERE photo_id=? AND link_kind='SELECTED')",Boolean.class,photo));}
    boolean objectReferenced(UUID object){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM logistics.tms_driver_photo WHERE object_id=?)",Boolean.class,object));}
    void report(Run run,UUID actor,UUID id,String reason,Instant now){
        jdbc.update("INSERT INTO logistics.tms_driver_exception(id,assignment_id,task_id,driver_id,generation,execution_version,reason,reported_at,actor_id,status,version,active_request_id) VALUES (?,?,?,?,?,?,?,?,?,'OPEN',0,NULL)",id,run.assignmentId(),run.taskId(),run.driverId(),run.generation(),run.version(),reason,timestamp(now),actor);
    }
    ExceptionCase exception(UUID assignment,UUID id,boolean lock){
        var rows=jdbc.queryForList("SELECT * FROM logistics.tms_driver_exception WHERE assignment_id=? AND id=?"+(lock?" FOR UPDATE":""),assignment,id);
        if(rows.isEmpty())throw DriverExecutionFailure.missing();return exception(rows.getFirst());
    }
    List<ExceptionCase> exceptions(UUID assignment){return jdbc.queryForList("SELECT * FROM logistics.tms_driver_exception WHERE assignment_id=? ORDER BY reported_at,id",assignment).stream().map(this::exception).toList();}
    private ExceptionCase exception(Map<String,Object> r){
        UUID id=id(r,"id"),request=id(r,"active_request_id");SupplementRequest active=null;
        if(request!=null){var q=jdbc.queryForMap("SELECT * FROM logistics.tms_driver_exception_request WHERE id=? AND exception_id=?",request,id);active=new SupplementRequest(request,number(q,"case_version"),text(q,"reason"),at(q,"requested_at"));}
        var history=new ArrayList<ExceptionEvent>();
        for(var e:jdbc.queryForList("SELECT c.*,e.action,e.occurred_at FROM logistics.tms_driver_exception_event c JOIN logistics.tms_driver_event e ON e.id=c.id WHERE c.exception_id=? ORDER BY e.occurred_at,e.id",id))history.add(new ExceptionEvent(id(e,"id"),text(e,"action"),number(e,"from_version"),number(e,"to_version"),text(e,"reason"),at(e,"occurred_at"),id(e,"request_id"),eventPhotos(id(e,"id"))));
        for(var q:jdbc.queryForList("SELECT * FROM logistics.tms_driver_exception_request WHERE exception_id=? ORDER BY case_version,id",id))history.add(new ExceptionEvent(id(q,"id"),"SUPPLEMENT_REQUESTED",number(q,"case_version")-1,number(q,"case_version"),text(q,"reason"),at(q,"requested_at"),id(q,"id"),List.of()));
        history.sort(Comparator.comparing(ExceptionEvent::toVersion).thenComparing(ExceptionEvent::occurredAt).thenComparing(e->e.id().toString()));
        return new ExceptionCase(id,id(r,"assignment_id"),number(r,"generation"),number(r,"execution_version"),text(r,"reason"),at(r,"reported_at"),text(r,"status"),number(r,"version"),active,history);
    }
    void supplement(ExceptionCase before){
        if(jdbc.update("UPDATE logistics.tms_driver_exception SET status='OPEN',version=version+1,active_request_id=NULL WHERE id=? AND version=? AND status='NEEDS_SUPPLEMENT'",before.id(),before.version())!=1)throw DriverExecutionFailure.conflict("CASE_VERSION_CONFLICT","異常版本已變更");
    }
    void caseEvent(UUID event,UUID exception,long from,long to,UUID request,String reason){jdbc.update("INSERT INTO logistics.tms_driver_exception_event(id,exception_id,from_version,to_version,request_id,reason) VALUES (?,?,?,?,?,?)",event,exception,from,to,request,reason);}
    long blocking(UUID assignment){return jdbc.queryForObject("SELECT count(*) FROM logistics.tms_driver_exception WHERE assignment_id=? AND status<>'RESOLVED'",Long.class,assignment);}
    List<Event> events(UUID assignment){return jdbc.queryForList("WITH RECURSIVE chain AS (SELECT e.*,0 AS depth FROM logistics.tms_driver_event e JOIN logistics.tms_driver_run r ON r.last_event_id=e.id WHERE r.assignment_id=? UNION ALL SELECT p.*,c.depth+1 FROM logistics.tms_driver_event p JOIN chain c ON c.parent_event_id=p.id) SELECT * FROM chain ORDER BY depth DESC",assignment).stream().map(this::event).toList();}
    private Event event(Map<String,Object> r){
        // Return the original sealed observation, including supplement-upload context.
        return json.readValue(text(r,"snapshot"),Result.class).event();
    }
    List<UUID> eventPhotos(UUID event){return jdbc.queryForList("SELECT photo_id FROM logistics.tms_driver_event_photo WHERE event_id=? ORDER BY input_position",event).stream().map(r->id(r,"photo_id")).toList();}
    String remember(ExecutionService.Owned owned,Run before,Run after,UUID receipt,Result result,String path,String key,String hash){
        String raw=json.writeValueAsString(result);var e=result.event();
        jdbc.update("INSERT INTO logistics.tms_driver_command(id,actor_id,driver_id,assignment_id,task_id,generation,canonical_path,idempotency_key,request_hash,action,original_data,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?::json,?)",receipt,owned.actorId(),owned.driverId(),result.assignmentId(),result.taskId(),result.generation(),path,key,hash,e.action().name(),raw,timestamp(e.occurredAt()));
        jdbc.update("INSERT INTO logistics.tms_driver_event(id,assignment_id,generation,action,from_phase,to_phase,from_version,to_version,actor_id,occurred_at,parent_event_id,receipt_id,snapshot) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?::json)",e.id(),result.assignmentId(),result.generation(),e.action().name(),e.fromPhase().name(),e.toPhase().name(),e.fromVersion(),e.toVersion(),owned.actorId(),timestamp(e.occurredAt()),before==null?null:before.lastEventId(),receipt,raw);
        return raw;
    }
    void links(UUID event,List<UUID> photos,Action action){
        String kind=action==Action.UPLOAD_PHOTO?"UPLOAD":"SELECTED";
        for(int i=0;i<photos.size();i++)jdbc.update("INSERT INTO logistics.tms_driver_event_photo(event_id,photo_id,input_position,link_kind) VALUES (?,?,?,?)",event,photos.get(i),i,kind);
    }
    private static UUID id(Map<String,Object> r,String n){return (UUID)r.get(n);}
    private static String text(Map<String,Object> r,String n){return r.get(n)==null?null:r.get(n).toString();}
    private static long number(Map<String,Object> r,String n){return ((Number)r.get(n)).longValue();}
    private static Instant at(Map<String,Object> r,String n){var v=r.get(n);return v==null?null:v instanceof Timestamp t?t.toInstant():((OffsetDateTime)v).toInstant();}
    private static OffsetDateTime timestamp(Instant at){return at==null?null:at.atOffset(ZoneOffset.UTC);}
}
