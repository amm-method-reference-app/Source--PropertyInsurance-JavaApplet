package com.pinsure.server.jobs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.policy.PolicyService;

/**
 * EXPIRATION: ACTIVE policies past their expiration date become EXPIRED; offered renewal quotes whose effective date
 * has passed get RENEWAL_STATUS LAPSED; BOUND policies whose effective date has arrived become ACTIVE.
 *
 * <p>Items are text such as "EXPIRE:12". Each step re-checks the policy under its lock and does nothing when the
 * policy no longer qualifies, so a second run finds nothing to do. A BOUND policy that is already past its
 * expiration date goes ACTIVE and EXPIRED in the same item.
 */
public final class ExpirationJob implements Job {
    private static final String ACTIVATE = "ACTIVATE:";
    private static final String LAPSE = "LAPSE:";
    private static final String EXPIRE = "EXPIRE:";

    public String name() {
        return "EXPIRATION";
    }

    public String description() {
        return "Expires old policies, lapses unused renewal offers and activates bound policies";
    }

    public List<Object> select(Ctx ctx) throws Exception {
        List<Object> out = new ArrayList<Object>();
        add(out, ACTIVATE, Sql.list(ctx.connection(), "SELECT POLICY_ID FROM POLICY WHERE STATUS_CODE = 'BOUND' "
                + "AND EFFECTIVE_DATE <= ? ORDER BY POLICY_ID", ctx.today()));
        add(out, LAPSE, Sql.list(ctx.connection(), "SELECT POLICY_ID FROM POLICY WHERE STATUS_CODE = 'QUOTE' "
                + "AND RENEWAL_STATUS = 'OFFERED' AND EFFECTIVE_DATE < ? ORDER BY POLICY_ID", ctx.today()));
        add(out, EXPIRE, Sql.list(ctx.connection(), "SELECT POLICY_ID FROM POLICY WHERE STATUS_CODE = 'ACTIVE' "
                + "AND EXPIRATION_DATE < ? ORDER BY POLICY_ID", ctx.today()));
        return out;
    }

    private static void add(List<Object> out, String prefix, List<Map<String, Object>> rows) {
        for (Map<String, Object> r : rows) {
            out.add(prefix + r.get("policyId"));
        }
    }

    public void process(Ctx ctx, Object item) throws Exception {
        String s = String.valueOf(item);
        if (s.startsWith(ACTIVATE)) {
            int id = Integer.parseInt(s.substring(ACTIVATE.length()));
            if (PolicyService.activateBound(ctx, id)) {
                ctx.failPoint("job.expiration.afterActivate");
                PolicyService.expire(ctx, id);
            }
        } else if (s.startsWith(LAPSE)) {
            PolicyService.lapseRenewal(ctx, Integer.parseInt(s.substring(LAPSE.length())));
        } else if (s.startsWith(EXPIRE)) {
            PolicyService.expire(ctx, Integer.parseInt(s.substring(EXPIRE.length())));
        } else {
            throw new IllegalArgumentException("Unknown expiration item: " + s);
        }
    }
}
