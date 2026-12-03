package com.xksystem.logistics.tms.driver;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.tms.PolicyMode;
import com.xksystem.logistics.tom.TaskQueries;
import java.util.UUID;

/** No normal provider/bean exists. A ready synthetic rule is not customer policy approval. */
public interface DriverExecutionRules {
    record Snapshot(PolicyMode mode,String version,String digest,boolean executionAllowed,boolean photoReadAllowed) {}
    record Context(UUID assignmentId,long generation,TaskQueries.Current source,DriverQueries.Snapshot driver,
                   VehicleQueries.Snapshot mainVehicle,VehicleQueries.Snapshot trailer) {}
    Snapshot snapshot();
    boolean permits(Context context,DriverExecutionDtos.Action action);
    static DriverExecutionRules unconfirmed(){return new DriverExecutionRules(){
        public Snapshot snapshot(){return new Snapshot(PolicyMode.UNCONFIRMED,null,null,false,false);}
        public boolean permits(Context context,DriverExecutionDtos.Action action){return false;}
    };}
}
