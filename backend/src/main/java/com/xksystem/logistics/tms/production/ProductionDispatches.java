package com.xksystem.logistics.tms.production;

import java.util.UUID;

/** Internal manual commands. A recommendation identifier or assessment is never command authority. */
public final class ProductionDispatches {
    private ProductionDispatches() {}
    public enum Action { ASSIGN, REASSIGN, REVOKE }
    public record Command(long expectedGeneration, UUID driverId, UUID mainVehicleId, UUID trailerId,
                          String policyVersion, UUID approvalId, String reason) {}
}
