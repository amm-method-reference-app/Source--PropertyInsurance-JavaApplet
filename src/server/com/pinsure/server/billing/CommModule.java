package com.pinsure.server.billing;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * Agent commission: the statement, the schedule and schedule changes.
 *
 * <p>Assumptions where the contract is silent: the statement covers commission rows created from the start of
 * fromDate up to and including toDate (a chargeback shows as a negative commission); the statement is limited to
 * a two year range; a rate is limited to 0 to 0.5 as the schema requires.
 */
public final class CommModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("statement", "BILLING_VIEW");
        a.put("schedule", "BILLING_VIEW");
        a.put("scheduleSave", "BILLING_APPROVE");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final BigDecimal RATE_MAX = new BigDecimal("0.5");
    private static final int MAX_RANGE_DAYS = 731;

    public String name() {
        return "comm";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("statement".equals(action)) {
            return statement(ctx, p);
        }
        if ("schedule".equals(action)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("rows", Sql.list(ctx.connection(), "SELECT POLICY_TYPE, TXN_TYPE, RATE_PCT FROM COMMISSION_SCHEDULE "
                    + "ORDER BY POLICY_TYPE, TXN_TYPE"));
            return out;
        }
        if ("scheduleSave".equals(action)) {
            return scheduleSave(ctx, p);
        }
        throw ApiException.notFound("Operation comm/" + action);
    }

    private Map<String, Object> statement(Ctx ctx, Params p) throws Exception {
        Integer agentId = p.integer("agentId", true, 1, Integer.MAX_VALUE);
        java.sql.Date from = p.date("fromDate", true);
        java.sql.Date to = p.date("toDate", true);
        if (from != null && to != null) {
            if (to.before(from)) {
                p.error("toDate", "The end of the range cannot be before its start");
            } else if (com.pinsure.common.Dates.daysBetween(from, to) > MAX_RANGE_DAYS) {
                p.error("toDate", "The range cannot be longer than two years");
            }
        }
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> agent = Sql.one(c, "SELECT AGENT_ID, AGENT_CODE, AGENT_NAME FROM AGENT WHERE AGENT_ID = ?", agentId);
        if (agent == null) {
            throw ApiException.notFound("Agent");
        }
        // Half-open range on the timestamp: from the start of fromDate to the start of the day after toDate.
        java.sql.Timestamp start = new java.sql.Timestamp(from.getTime());
        java.sql.Timestamp end = new java.sql.Timestamp(com.pinsure.common.Dates.addDays(to, 1).getTime());
        List<Map<String, Object>> rows = Sql.list(c, "SELECT T.COMMISSION_ID, T.POLICY_ID, P.POLICY_NO, "
                + "CU.FIRST_NAME || ' ' || CU.LAST_NAME AS CUSTOMER_NAME, P.POLICY_TYPE, T.TXN_TYPE, T.BASIS_AMT, "
                + "T.COMMISSION_AMT, T.CREATED_AT FROM COMMISSION_TXN T JOIN POLICY P ON P.POLICY_ID = T.POLICY_ID "
                + "JOIN CUSTOMER CU ON CU.CUSTOMER_ID = P.CUSTOMER_ID WHERE T.AGENT_ID = ? AND T.CREATED_AT >= ? "
                + "AND T.CREATED_AT < ? ORDER BY T.CREATED_AT, T.COMMISSION_ID", agentId, start, end);
        BigDecimal basis = Money.ZERO;
        BigDecimal commission = Money.ZERO;
        for (Map<String, Object> r : rows) {
            basis = basis.add((BigDecimal) r.get("basisAmt"));
            commission = commission.add((BigDecimal) r.get("commissionAmt"));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("agent", agent);
        out.put("rows", rows);
        out.put("totalBasis", Money.round(basis));
        out.put("totalCommission", Money.round(commission));
        return out;
    }

    private Map<String, Object> scheduleSave(Ctx ctx, Params p) throws Exception {
        String type = p.oneOf("policyType", true, "HO3", "HO5", "HO6", "DP3");
        String txn = p.oneOf("txnType", true, "NEW", "RENEWAL");
        BigDecimal rate = null;
        Object raw = p.raw().get("ratePct");
        if (raw == null || raw.toString().trim().length() == 0) {
            p.error("ratePct", "Required");
        } else {
            try {
                rate = new BigDecimal(raw.toString().trim());
                if (rate.stripTrailingZeros().scale() > 4) {
                    p.error("ratePct", "At most 4 decimal places");
                    rate = null;
                } else if (rate.signum() < 0 || rate.compareTo(RATE_MAX) > 0) {
                    p.error("ratePct", "Must be between 0 and 0.5 (a fraction, 0.12 is 12 percent)");
                    rate = null;
                } else {
                    rate = rate.setScale(4);
                }
            } catch (NumberFormatException ex) {
                p.error("ratePct", "Number expected");
            }
        }
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> old = Sql.one(c, "SELECT RATE_PCT FROM COMMISSION_SCHEDULE WHERE POLICY_TYPE = ? AND TXN_TYPE = ?",
                type, txn);
        String detail;
        if (old == null) {
            Sql.update(c, "INSERT INTO COMMISSION_SCHEDULE (POLICY_TYPE, TXN_TYPE, RATE_PCT) VALUES (?,?,?)", type, txn, rate);
            detail = "new rate " + rate.toPlainString();
        } else {
            Sql.update(c, "UPDATE COMMISSION_SCHEDULE SET RATE_PCT = ? WHERE POLICY_TYPE = ? AND TXN_TYPE = ?", rate, type, txn);
            detail = "rate " + ((BigDecimal) old.get("ratePct")).toPlainString() + " to " + rate.toPlainString();
        }
        ctx.audit("comm/scheduleSave", "COMM_SCHEDULE", type + "/" + txn, detail);
        return Sql.one(c, "SELECT POLICY_TYPE, TXN_TYPE, RATE_PCT FROM COMMISSION_SCHEDULE WHERE POLICY_TYPE = ? "
                + "AND TXN_TYPE = ?", type, txn);
    }
}
