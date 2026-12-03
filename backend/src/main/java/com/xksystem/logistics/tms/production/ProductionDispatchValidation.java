package com.xksystem.logistics.tms.production;

import com.xksystem.logistics.tms.TmsFailure;
import com.xksystem.logistics.tms.TmsValidation;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Strict internal input boundary; the future HTTP routes remain unregistered. */
public final class ProductionDispatchValidation {
    private ProductionDispatchValidation() {}
    public static ProductionDispatches.Command command(JsonNode node, ProductionDispatches.Action action) {
        Objects.requireNonNull(action);
        Set<String> fields=switch(action) {
            case ASSIGN -> Set.of("expectedGeneration","driverId","mainVehicleId","trailerId","policyVersion","approvalId");
            case REASSIGN -> Set.of("expectedGeneration","driverId","mainVehicleId","trailerId","policyVersion","approvalId","reason");
            case REVOKE -> Set.of("expectedGeneration","reason");
        };
        if(node==null || !node.isObject())throw TmsFailure.invalid("request","請提供 JSON 物件");
        for(String field:node.propertyNames())if(!fields.contains(field))throw TmsFailure.invalid(field,"不接受此欄位");
        for(String field:fields)if(!node.has(field))throw TmsFailure.invalid(field,"此欄位必須明確提供");
        long generation=TmsValidation.integer(node.get("expectedGeneration"),"expectedGeneration");
        UUID driver=null,main=null,trailer=null,approval=null;
        String policy=null,reason=null;
        if(action!=ProductionDispatches.Action.REVOKE) {
            driver=TmsValidation.uuid(string(node,"driverId"),"driverId");
            main=TmsValidation.uuid(string(node,"mainVehicleId"),"mainVehicleId");
            trailer=nullableUuid(node,"trailerId");
            approval=nullableUuid(node,"approvalId");
            if(main.equals(trailer))throw TmsFailure.invalid("trailerId","主車與拖板不可使用同一車輛");
            policy=string(node,"policyVersion");
            if(!policy.matches("[A-Za-z0-9._-]{1,64}"))throw TmsFailure.invalid("policyVersion","政策版本格式不合法");
        }
        if(action!=ProductionDispatches.Action.ASSIGN) {
            reason=TmsValidation.text(string(node,"reason"),"reason",500,true);
            if(reason.isEmpty())throw TmsFailure.invalid("reason","請提供撤派或改派原因");
        }
        return new ProductionDispatches.Command(generation,driver,main,trailer,policy,approval,reason);
    }
    private static String string(JsonNode node,String field) {
        var value=node.get(field);
        if(value==null || !value.isString())throw TmsFailure.invalid(field,"請提供字串");
        return value.asString();
    }
    private static UUID nullableUuid(JsonNode node,String field) {
        return node.get(field).isNull()?null:TmsValidation.uuid(string(node,field),field);
    }
}
