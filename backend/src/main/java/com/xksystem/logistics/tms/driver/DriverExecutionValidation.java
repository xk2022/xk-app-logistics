package com.xksystem.logistics.tms.driver;

import com.xksystem.logistics.tms.TmsValidation;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class DriverExecutionValidation {
    private DriverExecutionValidation() {}
    public record Command(long expectedGeneration,long expectedExecutionVersion,List<UUID> photoIds,
                           String reason,UUID exceptionId,UUID requestId,Long expectedCaseVersion,String hash) {
        public Command { photoIds=List.copyOf(photoIds); }
    }
    public static Command command(byte[] raw,DriverExecutionDtos.Action action){
        var n=TmsValidation.parse(raw);
        Set<String> fields=new HashSet<>(Set.of("expectedGeneration","expectedExecutionVersion"));
        if(action==DriverExecutionDtos.Action.DEPART||action==DriverExecutionDtos.Action.ARRIVE
            ||action==DriverExecutionDtos.Action.REPORT_EXCEPTION||action==DriverExecutionDtos.Action.SUPPLEMENT)fields.add("photoIds");
        if(action==DriverExecutionDtos.Action.REPORT_EXCEPTION||action==DriverExecutionDtos.Action.SUPPLEMENT)fields.add("reason");
        if(action==DriverExecutionDtos.Action.SUPPLEMENT)fields.addAll(Set.of("exceptionId","requestId","expectedCaseVersion"));
        if(action==DriverExecutionDtos.Action.UPLOAD_PHOTO)throw DriverExecutionFailure.invalid("照片需使用獨立串流操作");
        if(!n.isObject()||!n.propertyNames().equals(fields))throw DriverExecutionFailure.invalid("請提供此操作的完整且唯一欄位");
        long generation=TmsValidation.integer(n.get("expectedGeneration"),"expectedGeneration");
        long version=TmsValidation.integer(n.get("expectedExecutionVersion"),"expectedExecutionVersion");
        List<UUID> photos=fields.contains("photoIds")?photos(n.get("photoIds")):List.of();
        String reason=fields.contains("reason")?string(n,"reason"):null;
        // Validate Unicode/control/blank bounds without rewriting the original audit text.
        if(reason!=null&&(reason.codePointCount(0,reason.length())>2000
            ||TmsValidation.text(reason,"reason",2000,true).isBlank()))throw DriverExecutionFailure.invalid("請提供有效且不超過2000字的異常或補件原因");
        UUID exception=action==DriverExecutionDtos.Action.SUPPLEMENT?TmsValidation.uuid(string(n,"exceptionId"),"exceptionId"):null;
        UUID request=action==DriverExecutionDtos.Action.SUPPLEMENT?TmsValidation.uuid(string(n,"requestId"),"requestId"):null;
        Long caseVersion=action==DriverExecutionDtos.Action.SUPPLEMENT?TmsValidation.integer(n.get("expectedCaseVersion"),"expectedCaseVersion"):null;
        return new Command(generation,version,photos,reason,exception,request,caseVersion,TmsValidation.hash(n));
    }
    private static List<UUID> photos(JsonNode value){
        if(value==null||!value.isArray()||value.size()>5)throw DriverExecutionFailure.invalid("每次最多選擇五張照片");
        var ids=new ArrayList<UUID>();
        for(var n:value){if(!n.isString())throw DriverExecutionFailure.invalid("照片識別必須為 UUID");ids.add(TmsValidation.uuid(n.asString(),"photoIds"));}
        if(new HashSet<>(ids).size()!=ids.size())throw DriverExecutionFailure.invalid("不可重複選擇同一照片");
        ids.sort(Comparator.comparing(UUID::toString));return ids;
    }
    private static String string(JsonNode n,String f){if(n.get(f)==null||!n.get(f).isString())throw DriverExecutionFailure.invalid("請提供有效文字欄位："+f);return n.get(f).asString();}
    public static String path(UUID assignment,DriverExecutionDtos.Action action){return "/api/v2/tms/driver/tasks/"+assignment+switch(action){
        case ACK->"/accept";case DEPART->"/depart";case PROGRESS->"/progress";case ARRIVE->"/arrive";
        case SUBMIT->"/completion-submissions";case UPLOAD_PHOTO->"/photos";case REPORT_EXCEPTION->"/exceptions";case SUPPLEMENT->"/exception-supplements";};}
}
