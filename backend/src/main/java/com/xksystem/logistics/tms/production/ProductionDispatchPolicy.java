package com.xksystem.logistics.tms.production;

import java.util.UUID;

/** Isolated future contract. Not a replacement for the legacy policy bean. */
public interface ProductionDispatchPolicy {
    record Request(UUID taskId, UUID driverId, UUID mainVehicleId, UUID trailerId, long generation) {}
    enum Blocker { POLICY_NOT_CONFIRMED }
    record Decision(Blocker blocker) {
        public Decision { java.util.Objects.requireNonNull(blocker); }
        public boolean approved() { return false; }
    }
    Decision evaluate(Request request);
}
