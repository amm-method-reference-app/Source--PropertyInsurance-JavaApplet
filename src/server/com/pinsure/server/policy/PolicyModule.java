package com.pinsure.server.policy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/** policy/search, get, ratePreview, quote, requote, bind, endorse, renew, cancel, reinstate. */
public final class PolicyModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("search", "POLICY_VIEW");
        a.put("get", "POLICY_VIEW");
        a.put("ratePreview", "POLICY_QUOTE");
        a.put("quote", "POLICY_QUOTE");
        a.put("requote", "POLICY_QUOTE");
        a.put("bind", "POLICY_BIND");
        a.put("endorse", "POLICY_ENDORSE");
        a.put("renew", "POLICY_RENEW");
        a.put("cancel", "POLICY_CANCEL");
        a.put("reinstate", "POLICY_CANCEL");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final String[] TYPES = {"HO3", "HO5", "HO6", "DP3"};
    private static final String[] STATUSES = {"QUOTE", "REFERRED", "DECLINED", "BOUND", "ACTIVE", "CANCELLED", "EXPIRED"};
    private static final int[] DEDUCTIBLES = {500, 1000, 2500, 5000};

    public String name() {
        return "policy";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("search".equals(action)) {
            return search(ctx, p);
        }
        if ("get".equals(action)) {
            return get(ctx, p);
        }
        if ("ratePreview".equals(action)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("worksheet", PolicyService.preview(ctx, readQuote(p, null)));
            return out;
        }
        if ("quote".equals(action)) {
            Map<String, Object> made = PolicyService.createQuote(ctx, readQuote(p, null));
            return policyAndWorksheet(ctx, made);
        }
        if ("requote".equals(action)) {
            return requote(ctx, p);
        }
        if ("bind".equals(action)) {
            Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
            Integer version = p.integer("rowVersion", true, 0, Integer.MAX_VALUE);
            p.check();
            PolicyService.bind(ctx, id.intValue(), version.intValue());
            return policyOnly(ctx, id.intValue());
        }
        if ("endorse".equals(action)) {
            return endorse(ctx, p);
        }
        if ("renew".equals(action)) {
            Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
            p.check();
            int renewalId = PolicyService.createRenewalQuote(ctx, id.intValue());
            return policyOnly(ctx, renewalId);
        }
        if ("cancel".equals(action)) {
            return cancel(ctx, p);
        }
        if ("reinstate".equals(action)) {
            Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
            String reason = p.str("reason", true, 200);
            p.check();
            PolicyService.reinstate(ctx, id.intValue(), reason);
            return policyOnly(ctx, id.intValue());
        }
        throw ApiException.notFound("Operation policy/" + action);
    }

    // ------------------------------------------------------------------ read

    private static final String SUMMARY = "SELECT P.POLICY_ID, P.POLICY_NO, C.FIRST_NAME || ' ' || C.LAST_NAME AS CUSTOMER_NAME, "
            + "PR.ADDRESS_LINE1 || ', ' || PR.CITY AS PROPERTY_ADDRESS, P.STATUS_CODE AS STATUS, P.POLICY_TYPE, "
            + "P.EFFECTIVE_DATE, P.EXPIRATION_DATE, P.TOTAL_PREMIUM, A.AGENT_NAME, P.RENEWAL_STATUS "
            + "FROM POLICY P JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID "
            + "JOIN PROPERTY PR ON PR.PROPERTY_ID = P.PROPERTY_ID JOIN AGENT A ON A.AGENT_ID = P.AGENT_ID";

    private Map<String, Object> search(Ctx ctx, Params p) throws Exception {
        String no = p.str("policyNo", false, 20);
        String name = p.str("customerName", false, 100);
        String status = p.oneOf("status", false, STATUSES);
        Integer agentId = p.integer("agentId", false, 1, Integer.MAX_VALUE);
        java.sql.Date before = p.date("expiringBefore", false);
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder(SUMMARY).append(" WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (no != null) {
            sql.append(" AND UPPER(P.POLICY_NO) LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(no));
        }
        if (name != null) {
            sql.append(" AND (UPPER(C.LAST_NAME) LIKE ? ESCAPE '\\' OR UPPER(C.FIRST_NAME || ' ' || C.LAST_NAME) "
                    + "LIKE ? ESCAPE '\\')");
            args.add(Sql.likePrefix(name));
            args.add(Sql.likePrefix(name));
        }
        if (status != null) {
            sql.append(" AND P.STATUS_CODE = ?");
            args.add(status);
        }
        if (agentId != null) {
            sql.append(" AND P.AGENT_ID = ?");
            args.add(agentId);
        }
        if (before != null) {
            sql.append(" AND P.EXPIRATION_DATE < ?");
            args.add(before);
        }
        sql.append(" ORDER BY P.POLICY_ID DESC");
        return PolicyService.listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    /** The policy row with customerName, customerNo, agentName and planName; the stored rating detail is left out. */
    public static Map<String, Object> policyRow(Connection c, int id) throws Exception {
        Map<String, Object> row = Sql.one(c, "SELECT P.*, C.FIRST_NAME || ' ' || C.LAST_NAME AS CUSTOMER_NAME, "
                + "C.CUSTOMER_NO, A.AGENT_NAME, PP.PLAN_NAME FROM POLICY P JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID "
                + "JOIN AGENT A ON A.AGENT_ID = P.AGENT_ID JOIN PAYMENT_PLAN PP ON PP.PLAN_CODE = P.PAYMENT_PLAN_CODE "
                + "WHERE P.POLICY_ID = ?", Integer.valueOf(id));
        if (row == null) {
            throw ApiException.notFound("Policy");
        }
        // The stored rating detail is served by uw/worksheet; it is internal JSON, not part of the policy row.
        row.remove("ratingDetail");
        return row;
    }

    private Map<String, Object> get(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> pol = policyRow(c, id.intValue());
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policy", pol);
        out.put("property", Sql.one(c, "SELECT * FROM PROPERTY WHERE PROPERTY_ID = ?", pol.get("propertyId")));
        out.put("coverages", Sql.list(c, "SELECT PC.COVERAGE_CODE, RC.DESCRIPTION, PC.LIMIT_AMT, PC.PREMIUM_AMT "
                + "FROM POLICY_COVERAGE PC JOIN RATE_COVERAGE RC ON RC.COVERAGE_CODE = PC.COVERAGE_CODE "
                + "WHERE PC.POLICY_ID = ? ORDER BY PC.COVERAGE_ID", id));
        out.put("history", Sql.list(c, "SELECT EVENT_TIME, EVENT_TYPE, FROM_STATUS, TO_STATUS, USERNAME, NOTE_TEXT "
                + "FROM POLICY_HISTORY WHERE POLICY_ID = ? ORDER BY EVENT_TIME, HISTORY_ID", id));
        out.put("endorsements", Sql.list(c, "SELECT * FROM ENDORSEMENT WHERE POLICY_ID = ? ORDER BY ENDORSEMENT_NO", id));
        out.put("referrals", Sql.list(c, "SELECT * FROM UW_REFERRAL WHERE POLICY_ID = ? ORDER BY REFERRAL_ID", id));
        out.put("invoices", Sql.list(c, "SELECT INVOICE_ID, INVOICE_NO, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, "
                + "LATE_FEE_AMT, STATUS_CODE FROM INVOICE WHERE POLICY_ID = ? ORDER BY INSTALLMENT_NO", id));
        out.put("claims", Sql.list(c, "SELECT CLAIM_ID, CLAIM_NO, LOSS_DATE, STATUS_CODE, TOTAL_PAID, TOTAL_RESERVE "
                + "FROM CLAIM WHERE POLICY_ID = ? ORDER BY CLAIM_ID", id));
        out.put("allowedActions", PolicyService.allowedActions(ctx, PolicyService.load(c, id.intValue())));
        return out;
    }

    private static Map<String, Object> policyOnly(Ctx ctx, int id) throws Exception {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policy", policyRow(ctx.connection(), id));
        return out;
    }

    private static Map<String, Object> policyAndWorksheet(Ctx ctx, Map<String, Object> made) throws Exception {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policy", policyRow(ctx.connection(), ((Number) made.get("policyId")).intValue()));
        out.put("worksheet", made.get("worksheet"));
        return out;
    }

    // ------------------------------------------------------------------ quote input

    /**
     * Reads the quote fields. With base == null every field is required (quote, ratePreview); with a stored policy
     * as base, a field left out keeps the stored value (requote), and coverages, when sent, replace the old set.
     */
    private static PolicyService.QuoteRequest readQuote(Params p, PolicyService.QuoteRequest base) {
        boolean req = base == null;
        Integer customerId = p.integer("customerId", req, 1, Integer.MAX_VALUE);
        Integer propertyId = p.integer("propertyId", req, 1, Integer.MAX_VALUE);
        Integer agentId = p.integer("agentId", req, 1, Integer.MAX_VALUE);
        String type = p.oneOf("policyType", req, TYPES);
        Integer term = p.integer("termMonths", req, 6, 12);
        if (term != null && term.intValue() != 6 && term.intValue() != 12) {
            p.error("termMonths", "Must be 6 or 12");
            term = null;
        }
        java.sql.Date effective = p.date("effectiveDate", req);
        Integer deductible = p.integer("deductible", req, 500, 5000);
        if (deductible != null && !allowedDeductible(deductible.intValue())) {
            p.error("deductible", "Must be 500, 1000, 2500 or 5000");
            deductible = null;
        }
        String plan = p.str("paymentPlanCode", req, 10);
        List<RatingEngine.Coverage> coverages = null;
        if (req || p.raw().containsKey("coverages")) {
            coverages = readCoverages(p);
        }
        p.check();
        PolicyService.QuoteRequest q = base == null ? new PolicyService.QuoteRequest() : base;
        if (customerId != null) {
            q.customerId = customerId.intValue();
        }
        if (propertyId != null) {
            q.propertyId = propertyId.intValue();
        }
        if (agentId != null) {
            q.agentId = agentId.intValue();
        }
        if (type != null) {
            q.policyType = type;
        }
        if (term != null) {
            q.termMonths = term.intValue();
        }
        if (effective != null) {
            q.effectiveDate = effective;
        }
        if (deductible != null) {
            q.deductible = deductible.intValue();
        }
        if (plan != null) {
            q.paymentPlanCode = plan;
        }
        if (coverages != null) {
            q.coverages = coverages;
        }
        return q;
    }

    private static boolean allowedDeductible(int d) {
        for (int i = 0; i < DEDUCTIBLES.length; i++) {
            if (DEDUCTIBLES[i] == d) {
                return true;
            }
        }
        return false;
    }

    private static List<RatingEngine.Coverage> readCoverages(Params p) {
        List<RatingEngine.Coverage> out = new ArrayList<RatingEngine.Coverage>();
        Object raw = p.raw().get("coverages");
        if (!(raw instanceof List)) {
            p.error("coverages", "Required");
            return out;
        }
        for (Object o : (List<?>) raw) {
            if (!(o instanceof Map)) {
                p.error("coverages", "Each coverage needs coverageCode and limitAmt");
                return out;
            }
            Map<?, ?> m = (Map<?, ?>) o;
            Object code = m.get("coverageCode");
            Object limit = m.get("limitAmt");
            BigDecimal amt = limit == null ? null : com.pinsure.common.Money.parse(limit.toString());
            if (!(code instanceof String) || ((String) code).trim().length() == 0 || amt == null || amt.signum() <= 0) {
                p.error("coverages", "Each coverage needs coverageCode and a positive limitAmt");
                return out;
            }
            out.add(new RatingEngine.Coverage(((String) code).trim(), amt));
        }
        if (out.isEmpty()) {
            p.error("coverages", "At least one coverage is required");
        }
        return out;
    }

    // ------------------------------------------------------------------ write

    private Map<String, Object> requote(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        Integer version = p.integer("rowVersion", true, 0, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> stored = PolicyService.load(c, id.intValue());
        if (stored == null) {
            throw ApiException.notFound("Policy");
        }
        PolicyService.QuoteRequest q = readQuote(p, PolicyService.requestFrom(c, stored));
        Map<String, Object> made = PolicyService.requote(ctx, id.intValue(), version.intValue(), q);
        return policyAndWorksheet(ctx, made);
    }

    private Map<String, Object> endorse(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        String code = p.str("coverageCode", true, 10);
        BigDecimal limit = p.money("newLimit", true, new BigDecimal("0.01"), null);
        java.sql.Date effective = p.date("effectiveDate", true);
        String description = p.str("description", false, 200);
        p.check();
        Map<String, Object> e = PolicyService.endorse(ctx, id.intValue(), code, limit, effective, description);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("endorsement", e);
        out.put("policy", policyRow(ctx.connection(), id.intValue()));
        return out;
    }

    private Map<String, Object> cancel(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        java.sql.Date effective = p.date("effectiveDate", true);
        String reason = p.str("reason", true, 200);
        p.check();
        Map<String, Object> refund = PolicyService.cancel(ctx, id.intValue(), effective, reason);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policy", policyRow(ctx.connection(), id.intValue()));
        out.put("refund", refund);
        return out;
    }
}
