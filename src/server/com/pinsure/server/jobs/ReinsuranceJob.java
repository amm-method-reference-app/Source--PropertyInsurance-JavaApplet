package com.pinsure.server.jobs;

import java.util.List;

import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.reins.ReinsService;

/**
 * REINSURANCE: every ACTIVE or BOUND policy that lacks a premium cession for a covering ACTIVE treaty gets one.
 *
 * <p>The item is the policy id. {@link ReinsService#cedePolicyPremium} skips a treaty that already has a PREMIUM
 * cession for the policy, so a second run selects nothing and a repeated item does nothing. Each item runs in its own
 * transaction; nothing here commits.</p>
 */
public final class ReinsuranceJob implements Job {
    public String name() {
        return "REINSURANCE";
    }

    public String description() {
        return "Cedes premium on active and bound policies that have no cession for a covering treaty";
    }

    public List<Object> select(Ctx ctx) throws Exception {
        return ReinsService.policiesNeedingCession(ctx.connection());
    }

    public void process(Ctx ctx, Object item) throws Exception {
        Integer policyId = Integer.valueOf(((Number) item).intValue());
        ReinsService.cedePolicyPremium(ctx, policyId.intValue());
        ctx.audit("job/reinsurance", "POLICY", policyId, "premium ceded to covering treaties");
    }
}
