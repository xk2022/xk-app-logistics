package com.xksystem.logistics.tms.production;

import com.xksystem.logistics.fms.DriverQueries;
import com.xksystem.logistics.fms.VehicleQueries;
import com.xksystem.logistics.tom.TaskQueries;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Trusted policy port, not HTTP input. No production allow implementation or activation setting exists. */
public interface ExceptionApprovalPolicy {
    enum RuleClass { INTERNAL, LEGAL, SAFETY, QUALIFICATION, OCCUPATION, UNKNOWN }
    enum Status { VERIFIED, REJECTED, UNKNOWN }
    record Snapshot(boolean confirmed, String version, String digest, String designationVersion,
                    String whitelistVersion, Set<UUID> designatedAdmins, Map<String,RuleClass> whitelist) {
        public Snapshot {
            designatedAdmins=designatedAdmins==null?Set.of():Set.copyOf(designatedAdmins);
            whitelist=whitelist==null?Map.of():Map.copyOf(whitelist);
        }
    }
    record Assessment(Status legal, Status safety, Status requiredQualification, Set<String> violatedInternalRules) {
        public Assessment {
            violatedInternalRules=violatedInternalRules==null?null:Set.copyOf(violatedInternalRules);
        }
    }
    Snapshot snapshot();
    Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
                      VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer);

    /** Formal designated managers and legal-rule whitelist have not been customer-approved. */
    static ExceptionApprovalPolicy unconfirmed() {
        return new ExceptionApprovalPolicy() {
            @Override public Snapshot snapshot() {
                return new Snapshot(false,null,null,null,null,Set.of(),Map.of());
            }
            @Override public Assessment assess(TaskQueries.Current source, DriverQueries.Snapshot driver,
                                               VehicleQueries.Snapshot main, VehicleQueries.Snapshot trailer) {
                return new Assessment(Status.UNKNOWN,Status.UNKNOWN,Status.UNKNOWN,Set.of());
            }
        };
    }
}
