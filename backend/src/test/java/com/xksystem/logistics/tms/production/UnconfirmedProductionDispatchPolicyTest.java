package com.xksystem.logistics.tms.production;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UnconfirmedProductionDispatchPolicyTest {
    @Test void rejectsEveryRequestIncludingMissingInput() {
        var policy = new UnconfirmedProductionDispatchPolicy();
        var request = new ProductionDispatchPolicy.Request(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 0);
        for (var input : new ProductionDispatchPolicy.Request[]{request, null}) {
            var decision = policy.evaluate(input);
            assertFalse(decision.approved());
            assertEquals(ProductionDispatchPolicy.Blocker.POLICY_NOT_CONFIRMED, decision.blocker());
        }
    }
}
