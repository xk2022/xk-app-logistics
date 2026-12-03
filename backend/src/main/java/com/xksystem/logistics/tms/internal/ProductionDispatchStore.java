package com.xksystem.logistics.tms.internal;

import com.xksystem.logistics.tms.TmsDtos;
import com.xksystem.logistics.tms.production.ProductionDispatches.Action;
import com.xksystem.logistics.tms.production.ProductionDispatchRules;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** TMS-owned immutable command ledger. No bean or separate transaction is registered. */
final class ProductionDispatchStore {
    record Replay(String requestHash,String originalJson,TmsDtos.CommandResult result) {}
    record Hashes(String source,String driver,String main,String trailer) {}
    private final JdbcTemplate jdbc;
    private final TmsStore dispatch;
    ProductionDispatchStore(JdbcTemplate jdbc,TmsStore dispatch){this.jdbc=Objects.requireNonNull(jdbc);this.dispatch=Objects.requireNonNull(dispatch);}
    Optional<Replay> replay(UUID actor,String path,String key) {
        var rows=jdbc.queryForList("""
            SELECT request_hash,original_data::text AS original_data
            FROM logistics.tms_production_dispatch_command
            WHERE company_scope=? AND actor_id=? AND http_method='POST' AND canonical_path=? AND idempotency_key=?
            """,TmsStore.SCOPE,actor,path,key);
        if(rows.isEmpty())return Optional.empty();
        var row=rows.getFirst();String original=(String)row.get("original_data");
        return Optional.of(new Replay((String)row.get("request_hash"),original,dispatch.commandResult(original)));
    }
    ProductionDispatchRules.Snapshot originalPolicy(UUID assignment,ProductionDispatchRules.Snapshot current) {
        var rows=jdbc.queryForList("""
            SELECT policy_version,policy_digest FROM logistics.tms_production_dispatch_command
            WHERE company_scope=? AND new_assignment_id=? ORDER BY to_generation DESC LIMIT 1
            """,TmsStore.SCOPE,assignment);
        return rows.isEmpty()?current:new ProductionDispatchRules.Snapshot(true,
            (String)rows.getFirst().get("policy_version"),(String)rows.getFirst().get("policy_digest"));
    }
    void requireApprovalScope(UUID approval,UUID old,long generation) {
        var rows=jdbc.queryForList("SELECT old_assignment_id,expected_generation FROM logistics.tms_reassignment_approval_binding WHERE approval_id=?",approval);
        if(old==null) {
            if(!rows.isEmpty())throw new ProductionDispatchService.Failure("CONTEXT_MISMATCH");
        } else if(rows.size()!=1 || !old.equals(rows.getFirst().get("old_assignment_id"))
            || ((Number)rows.getFirst().get("expected_generation")).longValue()!=generation)
            throw new ProductionDispatchService.Failure("CONTEXT_MISMATCH");
    }
    private Hashes hashes(UUID assignment) {
        var row=jdbc.queryForMap("""
            SELECT encode(sha256(convert_to(source_snapshot::text,'UTF8')),'hex') AS source,
              encode(sha256(convert_to(driver_snapshot::text,'UTF8')),'hex') AS driver,
              encode(sha256(convert_to(main_vehicle_snapshot::text,'UTF8')),'hex') AS main,
              CASE WHEN trailer_snapshot IS NULL THEN NULL ELSE encode(sha256(convert_to(trailer_snapshot::text,'UTF8')),'hex') END AS trailer
            FROM logistics.tms_assignment WHERE id=?
            """,assignment);
        return new Hashes((String)row.get("source"),(String)row.get("driver"),(String)row.get("main"),(String)row.get("trailer"));
    }
    String remember(UUID actor,String path,String key,String requestHash,Action action,TmsStore.Anchor anchor,
                    TmsDtos.Assignment old,UUID created,ProductionDispatchRules.Snapshot policy,UUID approval,
                    TmsDtos.Event event,TmsDtos.CommandResult result,Instant occurred,String trustedNewSourceHash) {
        UUID selected=created==null?old.id():created;
        var assignment=result.assignment();var selectedHashes=hashes(selected);
        var oldHashes=old==null?null:hashes(old.id());
        String original=dispatch.jsonText(result);
        var row=new LinkedHashMap<String,Object>();
        row.put("id",UUID.randomUUID());row.put("company_scope",TmsStore.SCOPE);row.put("actor_id",actor);
        row.put("http_method","POST");row.put("canonical_path",path);row.put("idempotency_key",key);row.put("request_hash",requestHash);
        row.put("action",action.name());row.put("task_id",anchor.taskId());row.put("from_generation",anchor.generation());row.put("to_generation",anchor.generation()+1);
        row.put("old_assignment_id",old==null?null:old.id());row.put("new_assignment_id",created);
        row.put("policy_version",policy.version());row.put("policy_digest",policy.digest());row.put("source_order_version",anchor.sourceOrderVersion());
        row.put("driver_id",assignment.driver().id());row.put("main_vehicle_id",assignment.mainVehicle().id());row.put("trailer_id",assignment.trailer()==null?null:assignment.trailer().id());
        row.put("approval_id",approval);row.put("event_id",event.id());row.put("occurred_at",Timestamp.from(occurred));
        row.put("original_status",200);row.put("original_data",original);row.put("original_data_sha256",digest(original));
        row.put("source_snapshot_sha256",created==null?selectedHashes.source():trustedNewSourceHash);
        row.put("driver_snapshot_sha256",selectedHashes.driver());row.put("main_vehicle_snapshot_sha256",selectedHashes.main());row.put("trailer_snapshot_sha256",selectedHashes.trailer());
        row.put("old_source_snapshot_sha256",oldHashes==null?null:oldHashes.source());row.put("old_driver_snapshot_sha256",oldHashes==null?null:oldHashes.driver());
        row.put("old_main_vehicle_snapshot_sha256",oldHashes==null?null:oldHashes.main());row.put("old_trailer_snapshot_sha256",oldHashes==null?null:oldHashes.trailer());
        var slots=new ArrayList<String>();for(String field:row.keySet())slots.add(field.equals("original_data")?"CAST(? AS json)":"?");
        if(jdbc.update("INSERT INTO logistics.tms_production_dispatch_command ("+String.join(",",row.keySet())+") VALUES ("+String.join(",",slots)+")",row.values().toArray())!=1)
            throw new IllegalStateException("Production command insert failed");
        return original;
    }
    private static String digest(String text) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
