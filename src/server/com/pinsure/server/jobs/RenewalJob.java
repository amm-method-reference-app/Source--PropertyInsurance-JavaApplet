package com.pinsure.server.jobs;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.Work;
import com.pinsure.server.policy.PolicyService;

/**
 * RENEWAL: ACTIVE policies that expire within RENEWAL_LEAD_DAYS and have no renewal yet get a renewal quote, marked
 * OFFERED, and a task for the agent's user (else the first underwriter).
 *
 * <p>Assumptions where the contract is silent:
 * <ul>
 * <li>A policy that already has a renewal in any status except CANCELLED is skipped, so a DECLINED renewal is not
 * created again on every run.</li>
 * <li>A policy past its expiration date but still ACTIVE is not renewed; the expiration job handles it.</li>
 * <li>The agent's user is the ACTIVE user with role AGENT whose username equals the agent code (any case), or else whose
 * e-mail equals the agent's e-mail. The schema has no direct link.</li>
 * <li>A renewal the rating DECLINED is not marked OFFERED. The task still goes out, marked HIGH, so someone follows up.</li>
 * <li>If nobody can be found to assign the task, no task is created and the audit row says so.</li>
 * </ul>
 */
public final class RenewalJob implements Job {

    public String name() {
        return "RENEWAL";
    }

    public String description() {
        return "Creates renewal quotes for active policies that are about to expire";
    }

    public List<Object> select(Ctx ctx) throws Exception {
        int lead = ctx.settingInt("RENEWAL_LEAD_DAYS", 60);
        java.sql.Date horizon = Dates.addDays(ctx.today(), lead);
        List<Map<String, Object>> rows = Sql.list(ctx.connection(), "SELECT P.POLICY_ID FROM POLICY P WHERE P.STATUS_CODE = 'ACTIVE' "
                + "AND P.EXPIRATION_DATE >= ? AND P.EXPIRATION_DATE <= ? AND " + noRenewalYet() + " ORDER BY P.EXPIRATION_DATE, "
                + "P.POLICY_ID", ctx.today(), horizon);
        List<Object> out = new ArrayList<Object>();
        for (Map<String, Object> r : rows) {
            out.add(r.get("policyId"));
        }
        return out;
    }

    /** SQL condition on alias P: some renewal exists that is not cancelled. */
    private static String hasRenewal() {
        return "EXISTS (SELECT 1 FROM POLICY R WHERE R.PRIOR_POLICY_ID = P.POLICY_ID AND R.STATUS_CODE <> 'CANCELLED')";
    }

    /** SQL condition on alias P: no renewal exists except a cancelled one. */
    private static String noRenewalYet() {
        return "NOT " + hasRenewal();
    }

    public void process(Ctx ctx, Object item) throws Exception {
        int policyId = ((Number) item).intValue();
        Connection c = ctx.connection();
        Map<String, Object> pol = PolicyService.lock(ctx, policyId);
        if (!"ACTIVE".equals(pol.get("statusCode"))) {
            return;
        }
        if (Sql.count(c, "SELECT COUNT(*) FROM POLICY P WHERE P.POLICY_ID = ? AND " + hasRenewal(),
                Integer.valueOf(policyId)) > 0) {
            return;
        }
        int renewalId = PolicyService.createRenewalQuote(ctx, policyId);
        ctx.failPoint("job.renewal.afterQuote");
        Map<String, Object> renewal = PolicyService.load(c, renewalId);
        String status = (String) renewal.get("statusCode");
        if ("QUOTE".equals(status) || "REFERRED".equals(status)) {
            PolicyService.markOffered(ctx, renewalId);
        }
        String assignee = assigneeFor(ctx, ((Number) pol.get("agentId")).intValue());
        if (assignee == null) {
            ctx.audit("job/renewal", "POLICY", Integer.valueOf(renewalId), "renewal of " + pol.get("policyNo")
                    + " created, nobody to assign the follow-up task to");
            return;
        }
        boolean attention = !"QUOTE".equals(status);
        String title = (attention ? "Renewal needs attention: " : "Renewal offered: ") + pol.get("policyNo");
        String text = "Renewal " + renewal.get("policyNo") + " of " + pol.get("policyNo") + " is " + status + ", total "
                + Money.format((java.math.BigDecimal) renewal.get("totalPremium")) + ", effective "
                + Dates.format((java.sql.Date) renewal.get("effectiveDate")) + ".";
        Work.createTask(ctx, "TASK", title, text, "POLICY", Integer.valueOf(renewalId), assignee,
                Dates.addDays(ctx.today(), 7), attention ? "HIGH" : "NORMAL");
        ctx.audit("job/renewal", "POLICY", Integer.valueOf(renewalId), "renewal of " + pol.get("policyNo")
                + " created, task for " + assignee);
    }

    /** The agent's own user if there is one, else the first underwriter, else null. */
    static String assigneeFor(Ctx ctx, int agentId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> agent = Sql.one(c, "SELECT AGENT_CODE, EMAIL FROM AGENT WHERE AGENT_ID = ?", Integer.valueOf(agentId));
        if (agent != null) {
            Map<String, Object> u = Sql.one(c, "SELECT U.USERNAME FROM APP_USER U JOIN USER_ROLE R ON R.USER_ID = U.USER_ID "
                    + "WHERE R.ROLE_CODE = 'AGENT' AND U.STATUS_CODE = 'ACTIVE' AND UPPER(U.USERNAME) = ? "
                    + "ORDER BY U.USERNAME", ((String) agent.get("agentCode")).toUpperCase());
            if (u == null && agent.get("email") != null) {
                u = Sql.one(c, "SELECT U.USERNAME FROM APP_USER U JOIN USER_ROLE R ON R.USER_ID = U.USER_ID "
                        + "WHERE R.ROLE_CODE = 'AGENT' AND U.STATUS_CODE = 'ACTIVE' AND UPPER(U.EMAIL) = ? "
                        + "ORDER BY U.USERNAME", ((String) agent.get("email")).toUpperCase());
            }
            if (u != null) {
                return (String) u.get("username");
            }
        }
        return Work.firstUserWithRole(ctx, "UNDERWRITER");
    }
}
