package com.xksystem.logistics.tms.production;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.tom.TaskQueries;
import java.util.Set;

/** Trusted current rules port. There is no ordinary allow implementation or activation setting. */
public interface ProductionDispatchRules {
    record Snapshot(boolean ready, String version, String digest) {}
    Snapshot snapshot();
    ExceptionApprovalPolicy.Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
                                              VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer);
    static ProductionDispatchRules unconfirmed() {
        return new ProductionDispatchRules() {
            @Override public Snapshot snapshot() { return new Snapshot(false,null,null); }
            @Override public ExceptionApprovalPolicy.Assessment assess(TaskQueries.Current source,DriverQueries.Snapshot driver,
                                                                       VehicleQueries.Snapshot main,VehicleQueries.Snapshot trailer) {
                return new ExceptionApprovalPolicy.Assessment(ExceptionApprovalPolicy.Status.UNKNOWN,
                    ExceptionApprovalPolicy.Status.UNKNOWN,ExceptionApprovalPolicy.Status.UNKNOWN,Set.of());
            }
        };
    }
}
