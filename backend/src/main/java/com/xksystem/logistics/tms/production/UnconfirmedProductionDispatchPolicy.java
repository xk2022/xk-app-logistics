package com.xksystem.logistics.tms.production;

/** No activation mechanism, persistence, or HTTP registration. */
public final class UnconfirmedProductionDispatchPolicy implements ProductionDispatchPolicy {
    @Override
    public Decision evaluate(Request request) {
        return new Decision(Blocker.POLICY_NOT_CONFIRMED);
    }
}
