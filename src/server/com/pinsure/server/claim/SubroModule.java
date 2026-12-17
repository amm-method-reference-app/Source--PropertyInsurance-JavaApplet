package com.pinsure.server.claim;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Ledger;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * Subrogation: money recovered from a third party after the insurer paid a claim.
 *
 * <p>Rules: a demand needs an APPROVED claim payment and cannot be more than the claim's total paid; the recovered
 * total never passes the demand; each recovery adds to the claim's TOTAL_RECOVERED, posts a ledger RECOVERY entry and
 * moves the subrogation to RECOVERED when the demand is reached. Status moves: OPEN to DEMAND_SENT or CLOSED,
 * DEMAND_SENT to CLOSED, RECOVERED to CLOSED. A recovery is taken against the claim row first (ROW_VERSION + 1) so it
 * runs one after the other with payments on the same claim. Nothing here commits.</p>
 *
 * <p>Assumptions where the contract is silent: a recovery needs a subrogation that is OPEN or DEMAND_SENT; the
 * received date cannot be in the future; the list works without claimId and is then limited by the page size.</p>
 */
public final class SubroModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("list", "CLAIM_VIEW");
        a.put("create", "CLAIM_EDIT");
        a.put("status", "CLAIM_EDIT");
        a.put("recover", "CLAIM_PAY");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final BigDecimal MONEY_MIN = new BigDecimal("0.01");
    private static final BigDecimal MONEY_MAX = new BigDecimal("99999999.99");

    public String name() {
        return "subro";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        if ("create".equals(action)) {
            Integer claimId = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            String target = p.str("targetParty", true, 80);
            BigDecimal demand = p.money("demandAmt", true, MONEY_MIN, MONEY_MAX);
            p.check();
            return create(ctx, claimId.intValue(), target, demand);
        }
        if ("status".equals(action)) {
            Integer id = p.integer("subroId", true, 1, Integer.MAX_VALUE);
            String status = p.oneOf("status", true, "DEMAND_SENT", "CLOSED");
            p.check();
            return status(ctx, id.intValue(), status);
        }
        if ("recover".equals(action)) {
            Integer id = p.integer("subroId", true, 1, Integer.MAX_VALUE);
            BigDecimal amount = p.money("amount", true, MONEY_MIN, MONEY_MAX);
            java.sql.Date received = p.date("receivedDate", true);
            String reference = p.str("referenceNo", false, 30);
            if (received != null && received.after(ctx.today())) {
                p.error("receivedDate", "Must not be in the future");
            }
            p.check();
            return recover(ctx, id.intValue(), amount, received, reference);
        }
        throw ApiException.notFound("Operation subro/" + action);
    }

    private static Map<String, Object> subroRow(Connection c, int subroId) throws SQLException {
        return Sql.one(c, "SELECT S.*, CL.CLAIM_NO FROM SUBROGATION S JOIN CLAIM CL ON CL.CLAIM_ID = S.CLAIM_ID "
                + "WHERE S.SUBRO_ID = ?", Integer.valueOf(subroId));
    }

    private static Map<String, Object> pair(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put(k1, v1);
        if (k2 != null) {
            m.put(k2, v2);
        }
        return m;
    }

    private Map<String, Object> list(Ctx ctx, Params p) throws Exception {
        Integer claimId = p.integer("claimId", false, 1, Integer.MAX_VALUE);
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder("SELECT S.*, CL.CLAIM_NO FROM SUBROGATION S "
                + "JOIN CLAIM CL ON CL.CLAIM_ID = S.CLAIM_ID");
        List<Object> args = new ArrayList<Object>();
        if (claimId != null) {
            sql.append(" WHERE S.CLAIM_ID = ?");
            args.add(claimId);
        }
        sql.append(" ORDER BY S.SUBRO_ID DESC");
        return ClaimService.listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    private Map<String, Object> create(Ctx ctx, int claimId, String target, BigDecimal demand) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> claim = ClaimService.lockClaim(ctx, claimId);
        if (Sql.count(c, "SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? AND STATUS_CODE = 'APPROVED'",
                Integer.valueOf(claimId)) == 0) {
            throw ApiException.state("Subrogation needs at least one approved payment on claim "
                    + claim.get("claimNo") + ".");
        }
        BigDecimal paid = ClaimService.moneyOf(claim.get("totalPaid"));
        if (demand.compareTo(paid) > 0) {
            throw ApiException.limit("The demand of " + Money.format(demand) + " is more than the "
                    + Money.format(paid) + " paid on the claim.");
        }
        int id = Sql.insert(c, "INSERT INTO SUBROGATION (CLAIM_ID, TARGET_PARTY, DEMAND_AMT, RECOVERED_AMT, "
                + "STATUS_CODE, OPENED_AT, OPENED_BY, CLOSED_AT) VALUES (?,?,?,0,'OPEN',?,?,NULL)",
                Integer.valueOf(claimId), target, demand, ctx.now(), ctx.username());
        ctx.audit("subro/create", "SUBRO", Integer.valueOf(id), claim.get("claimNo") + " demand "
                + Money.format(demand) + " against " + Audit.trunc(target, 80));
        return pair("subro", subroRow(c, id), null, null);
    }

    private Map<String, Object> status(Ctx ctx, int subroId, String status) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> s = subroRow(c, subroId);
        if (s == null) {
            throw ApiException.notFound("Subrogation");
        }
        String current = (String) s.get("statusCode");
        boolean allowed;
        if ("DEMAND_SENT".equals(status)) {
            allowed = "OPEN".equals(current);
        } else {
            allowed = "OPEN".equals(current) || "DEMAND_SENT".equals(current) || "RECOVERED".equals(current);
        }
        if (!allowed) {
            throw ApiException.state("Subrogation " + subroId + " cannot move from " + current + " to " + status + ".");
        }
        int n = Sql.update(c, "UPDATE SUBROGATION SET STATUS_CODE = ?, CLOSED_AT = ? WHERE SUBRO_ID = ? "
                + "AND STATUS_CODE = ?", status, "CLOSED".equals(status) ? ctx.now() : null, Integer.valueOf(subroId),
                current);
        if (n != 1) {
            throw ApiException.conflict("This subrogation was changed by someone else. Reload it and try again.");
        }
        ctx.audit("subro/status", "SUBRO", Integer.valueOf(subroId), s.get("claimNo") + " " + current + " to "
                + status);
        return pair("subro", subroRow(c, subroId), null, null);
    }

    private Map<String, Object> recover(Ctx ctx, int subroId, BigDecimal amount, java.sql.Date received,
            String reference) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> first = subroRow(c, subroId);
        if (first == null) {
            throw ApiException.notFound("Subrogation");
        }
        int claimId = ClaimService.intOf(first.get("claimId"));
        Map<String, Object> claim = ClaimService.lockClaim(ctx, claimId);
        Map<String, Object> s = subroRow(c, subroId);
        String current = (String) s.get("statusCode");
        if (!"OPEN".equals(current) && !"DEMAND_SENT".equals(current)) {
            throw ApiException.state("A recovery cannot be recorded while the subrogation is " + current + ".");
        }
        BigDecimal demand = ClaimService.moneyOf(s.get("demandAmt"));
        BigDecimal recovered = ClaimService.moneyOf(s.get("recoveredAmt"));
        BigDecimal total = recovered.add(amount);
        if (total.compareTo(demand) > 0) {
            throw ApiException.limit("The recovery of " + Money.format(amount) + " would pass the demand of "
                    + Money.format(demand) + "; at most " + Money.format(demand.subtract(recovered))
                    + " can still be recovered.");
        }
        Integer id = Integer.valueOf(subroId);
        Sql.update(c, "INSERT INTO SUBRO_RECOVERY (SUBRO_ID, CLAIM_ID, RECOVERY_AMT, RECEIVED_DATE, REFERENCE_NO, "
                + "RECORDED_BY, RECORDED_AT) VALUES (?,?,?,?,?,?,?)", id, Integer.valueOf(claimId), amount, received,
                reference, ctx.username(), ctx.now());
        boolean done = total.compareTo(demand) == 0;
        Sql.update(c, "UPDATE SUBROGATION SET RECOVERED_AMT = ?, STATUS_CODE = ? WHERE SUBRO_ID = ?", total,
                done ? "RECOVERED" : current, id);
        Sql.update(c, "UPDATE CLAIM SET TOTAL_RECOVERED = TOTAL_RECOVERED + ? WHERE CLAIM_ID = ?", amount,
                Integer.valueOf(claimId));
        ctx.failPoint("subro.recover.afterTotals");
        Ledger.post(c, ctx.now(), Ledger.RECOVERY, (Integer) claim.get("policyId"), Integer.valueOf(claimId), amount,
                reference, ctx.username());
        ctx.audit("subro/recover", "SUBRO", id, claim.get("claimNo") + " recovered " + Money.format(amount)
                + (done ? " (demand reached)" : ""));
        return pair("subro", subroRow(c, subroId), "claim", ClaimService.claimView(c, claimId));
    }
}
