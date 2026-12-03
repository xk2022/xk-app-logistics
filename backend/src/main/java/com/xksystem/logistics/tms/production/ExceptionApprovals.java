package com.xksystem.logistics.tms.production;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Internal engineering contract. An approval identifier is never bearer authorization. */
public final class ExceptionApprovals {
    private ExceptionApprovals() {}
    public record Context(String companyScope, UUID taskId, long expectedGeneration, long orderVersion,
                          UUID driverId, long driverVersion, UUID mainVehicleId, long mainVehicleVersion,
                          UUID trailerId, Long trailerVersion, String policyVersion, String policyDigest) {}
    public record Issue(Context context, Set<String> rules, String reason, Duration lifetime) {
        public Issue { rules=rules==null?null:Set.copyOf(rules); }
    }
    /** Immutable issue audit; source versions and authentication versions are deliberately distinct. */
    public record Approval(UUID id, Context context, Set<String> rules, String reason, UUID approverId,
                           long approverAuthVersion, String designationVersion, String whitelistVersion,
                           Instant approvedAt, Instant expiresAt, String payloadDigest) {
        public Approval { rules=Set.copyOf(rules); }
    }
    /** A pending transaction result: success exists only after the caller commits its matching assignment. */
    public record Consumption(UUID approvalId, UUID assignmentId, UUID actorId, Instant consumedAt) {}
}
