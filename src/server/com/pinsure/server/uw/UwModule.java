package com.pinsure.server.uw;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;
import com.pinsure.server.policy.PolicyModule;
import com.pinsure.server.policy.PolicyService;
import com.pinsure.server.policy.RatingEngine;

/**
 * Underwriting: referral decisions, stored rating worksheets, moratoriums and the rate tables.
 *
 * <p>Assumptions where the contract is silent: the decision note is required for every decision (the contract marks
 * it required); the underwriter who decides is not compared with the agent who quoted; a moratorium may be lifted
 * only once (a second lift is E_STATE); rate base is limited to 0.0001 to 100 per 1000.
 */
public final class UwModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("referrals", "UW_VIEW");
        a.put("decide", "UW_DECIDE");
        a.put("worksheet", "UW_VIEW");
        a.put("moratoriums", "UW_VIEW");
        a.put("moratoriumCreate", "UW_RATES");
        a.put("moratoriumLift", "UW_RATES");
        a.put("rates", "UW_VIEW");
        a.put("rateBaseSave", "UW_RATES");
        a.put("rateFactorSave", "UW_RATES");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final BigDecimal FACTOR_MIN = new BigDecimal("0.3");
    private static final BigDecimal FACTOR_MAX = new BigDecimal("3.0");
    private static final BigDecimal RATE_MIN = new BigDecimal("0.0001");
    private static final BigDecimal RATE_MAX = new BigDecimal("100");
    private static final BigDecimal PREMIUM_MIN = new BigDecimal("0.01");
    private static final BigDecimal PREMIUM_MAX = new BigDecimal("1000000.00");

    public String name() {
        return "uw";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("referrals".equals(action)) {
            return referrals(ctx, p);
        }
        if ("decide".equals(action)) {
            return decide(ctx, p);
        }
        if ("worksheet".equals(action)) {
            return worksheet(ctx, p);
        }
        if ("moratoriums".equals(action)) {
            return moratoriums(ctx, p);
        }
        if ("moratoriumCreate".equals(action)) {
            return moratoriumCreate(ctx, p);
        }
        if ("moratoriumLift".equals(action)) {
            return moratoriumLift(ctx, p);
        }
        if ("rates".equals(action)) {
            return rates(ctx);
        }
        if ("rateBaseSave".equals(action)) {
            return rateBaseSave(ctx, p);
        }
        if ("rateFactorSave".equals(action)) {
            return rateFactorSave(ctx, p);
        }
        throw ApiException.notFound("Operation uw/" + action);
    }

    // ------------------------------------------------------------------ referrals

    private static final String REFERRAL_SELECT = "SELECT R.REFERRAL_ID, R.POLICY_ID, P.POLICY_NO, "
            + "C.FIRST_NAME || ' ' || C.LAST_NAME AS CUSTOMER_NAME, P.POLICY_TYPE, P.TOTAL_PREMIUM, "
            + "P.STATUS_CODE AS POLICY_STATUS, R.REASON_CODE, R.REASON_TEXT, R.STATUS_CODE, R.REQUESTED_AT, "
            + "R.REQUESTED_BY, R.DECIDED_AT, R.DECIDED_BY, R.DECISION_NOTE FROM UW_REFERRAL R "
            + "JOIN POLICY P ON P.POLICY_ID = R.POLICY_ID JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID";

    private Map<String, Object> referrals(Ctx ctx, Params p) throws Exception {
        String status = p.oneOf("status", false, "PENDING", "APPROVED", "DECLINED", "CONDITIONAL");
        int limit = p.limit(ctx.env().config());
        p.check();
        List<Object> args = new ArrayList<Object>();
        args.add(status == null ? "PENDING" : status);
        return PolicyService.listResponse(ctx.connection(), REFERRAL_SELECT
                + " WHERE R.STATUS_CODE = ? ORDER BY R.REFERRAL_ID", limit, args);
    }

    private Map<String, Object> decide(Ctx ctx, Params p) throws Exception {
        Integer referralId = p.integer("referralId", true, 1, Integer.MAX_VALUE);
        String decision = p.oneOf("decision", true, "APPROVED", "DECLINED", "CONDITIONAL");
        String note = p.str("note", true, 300);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> first = Sql.one(c, "SELECT POLICY_ID FROM UW_REFERRAL WHERE REFERRAL_ID = ?", referralId);
        if (first == null) {
            throw ApiException.notFound("Referral");
        }
        int policyId = ((Number) first.get("policyId")).intValue();
        // Lock the policy first, then read the referral again: two underwriters cannot both decide it.
        Map<String, Object> pol = PolicyService.lock(ctx, policyId);
        Map<String, Object> ref = Sql.one(c, "SELECT STATUS_CODE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", referralId);
        if (ref == null) {
            throw ApiException.notFound("Referral");
        }
        if (!"PENDING".equals(ref.get("statusCode"))) {
            throw ApiException.state("This referral was already decided (" + ref.get("statusCode") + ").");
        }
        if (!"REFERRED".equals(pol.get("statusCode"))) {
            throw ApiException.state("The policy is " + pol.get("statusCode") + " and is not waiting for a decision.");
        }
        int decided = Sql.update(c, "UPDATE UW_REFERRAL SET STATUS_CODE = ?, DECIDED_AT = ?, DECIDED_BY = ?, "
                + "DECISION_NOTE = ? WHERE POLICY_ID = ? AND STATUS_CODE = 'PENDING'", decision, ctx.now(),
                ctx.username(), note, Integer.valueOf(policyId));
        boolean declined = "DECLINED".equals(decision);
        PolicyService.moveTo(ctx, policyId, declined ? "DECLINED" : "QUOTE", declined ? "UW_DECLINE" : "UW_APPROVE",
                Audit.trunc(decision + ": " + note, 250));
        ctx.failPoint("uw.decide.afterMove");
        ctx.audit("uw/decide", "UW_REFERRAL", referralId, decision + " " + decided + " referral(s) of "
                + pol.get("policyNo") + ": " + Audit.trunc(note, 200));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("referral", Sql.one(c, REFERRAL_SELECT + " WHERE R.REFERRAL_ID = ?", referralId));
        out.put("policy", PolicyModule.policyRow(c, policyId));
        return out;
    }

    private Map<String, Object> worksheet(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        p.check();
        Object detail = Sql.scalar(ctx.connection(), "SELECT RATING_DETAIL FROM POLICY WHERE POLICY_ID = ?", id);
        if (detail == null) {
            if (Sql.count(ctx.connection(), "SELECT COUNT(*) FROM POLICY WHERE POLICY_ID = ?", id) == 0) {
                throw ApiException.notFound("Policy");
            }
            throw ApiException.notFound("Rating worksheet");
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("worksheet", RatingEngine.fromDetail((String) detail));
        return out;
    }

    // ------------------------------------------------------------------ moratoriums

    private Map<String, Object> moratoriums(Ctx ctx, Params p) throws Exception {
        boolean activeOnly = p.bool("activeOnly");
        int limit = p.limit(ctx.env().config());
        p.check();
        String sql = "SELECT * FROM MORATORIUM" + (activeOnly ? " WHERE ACTIVE_FLAG = 1" : "")
                + " ORDER BY MORATORIUM_ID DESC";
        return PolicyService.listResponse(ctx.connection(), sql, limit, new ArrayList<Object>());
    }

    private Map<String, Object> moratoriumCreate(Ctx ctx, Params p) throws Exception {
        String state = p.str("stateCode", true, 2);
        String reason = p.str("reasonText", true, 200);
        java.sql.Date from = p.date("effectiveDate", true);
        java.sql.Date to = p.date("endDate", true);
        String territory = p.str("territoryCode", false, 10);
        String type = p.oneOf("policyType", false, "HO3", "HO5", "HO6", "DP3");
        Connection c = ctx.connection();
        if (state != null && Sql.count(c, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'STATE' AND LOOKUP_CODE = ?",
                state) == 0) {
            p.error("stateCode", "Not a supported state");
        }
        if (territory != null && Sql.count(c, "SELECT COUNT(*) FROM RATE_FACTOR WHERE FACTOR_TYPE = 'TERRITORY' "
                + "AND FACTOR_CODE = ?", territory) == 0) {
            p.error("territoryCode", "Not a known territory");
        }
        if (from != null && to != null && to.before(from)) {
            p.error("endDate", "The end date cannot be before the effective date");
        }
        p.check();
        int id = Sql.insert(c, "INSERT INTO MORATORIUM (STATE_CODE, TERRITORY_CODE, POLICY_TYPE, REASON_TEXT, "
                + "EFFECTIVE_DATE, END_DATE, ACTIVE_FLAG, CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,1,?,?)", state,
                territory, type, reason, from, to, ctx.now(), ctx.username());
        ctx.audit("uw/moratoriumCreate", "MORATORIUM", Integer.valueOf(id), state + (territory == null ? "" : "/" + territory)
                + (type == null ? "" : " " + type) + " " + from + " to " + to);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("moratorium", Sql.one(c, "SELECT * FROM MORATORIUM WHERE MORATORIUM_ID = ?", Integer.valueOf(id)));
        return out;
    }

    private Map<String, Object> moratoriumLift(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("moratoriumId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        int n = Sql.update(c, "UPDATE MORATORIUM SET ACTIVE_FLAG = 0 WHERE MORATORIUM_ID = ? AND ACTIVE_FLAG = 1", id);
        if (n == 0) {
            if (Sql.count(c, "SELECT COUNT(*) FROM MORATORIUM WHERE MORATORIUM_ID = ?", id) == 0) {
                throw ApiException.notFound("Moratorium");
            }
            throw ApiException.state("This moratorium has already been lifted.");
        }
        ctx.audit("uw/moratoriumLift", "MORATORIUM", id, "lifted");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("moratorium", Sql.one(c, "SELECT * FROM MORATORIUM WHERE MORATORIUM_ID = ?", id));
        return out;
    }

    // ------------------------------------------------------------------ rate tables

    private Map<String, Object> rates(Ctx ctx) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("base", Sql.list(c, "SELECT * FROM RATE_BASE ORDER BY POLICY_TYPE, STATE_CODE, CONSTRUCTION_TYPE"));
        out.put("coverages", Sql.list(c, "SELECT * FROM RATE_COVERAGE ORDER BY COVERAGE_CODE"));
        out.put("factors", Sql.list(c, "SELECT * FROM RATE_FACTOR ORDER BY FACTOR_TYPE, FACTOR_CODE"));
        return out;
    }

    /** A decimal with at most {@code scale} places between min and max (inclusive), as the plain text it was sent in. */
    private static BigDecimal decimal(Params p, String name, BigDecimal min, BigDecimal max, int scale) {
        Object v = p.raw().get(name);
        if (v == null || v.toString().trim().length() == 0) {
            p.error(name, "Required");
            return null;
        }
        BigDecimal d;
        try {
            d = new BigDecimal(v.toString().trim());
        } catch (NumberFormatException ex) {
            p.error(name, "Number expected");
            return null;
        }
        if (d.stripTrailingZeros().scale() > scale) {
            p.error(name, "At most " + scale + " decimal places");
            return null;
        }
        if (d.compareTo(min) < 0 || d.compareTo(max) > 0) {
            p.error(name, "Must be between " + min.toPlainString() + " and " + max.toPlainString());
            return null;
        }
        return d.setScale(scale);
    }

    private Map<String, Object> rateBaseSave(Ctx ctx, Params p) throws Exception {
        String type = p.oneOf("policyType", true, "HO3", "HO5", "HO6", "DP3");
        String state = p.str("stateCode", true, 2);
        String construction = p.str("constructionType", true, 12);
        BigDecimal rate = decimal(p, "ratePer1000", RATE_MIN, RATE_MAX, 4);
        BigDecimal minimum = p.money("minPremium", true, PREMIUM_MIN, PREMIUM_MAX);
        Connection c = ctx.connection();
        if (state != null && Sql.count(c, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'STATE' AND LOOKUP_CODE = ?",
                state) == 0) {
            p.error("stateCode", "Not a supported state");
        }
        if (construction != null && Sql.count(c, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'CONSTRUCTION' "
                + "AND LOOKUP_CODE = ?", construction) == 0) {
            p.error("constructionType", "Not a known construction type");
        }
        p.check();
        Map<String, Object> old = Sql.one(c, "SELECT RATE_PER_1000, MIN_PREMIUM FROM RATE_BASE WHERE POLICY_TYPE = ? "
                + "AND STATE_CODE = ? AND CONSTRUCTION_TYPE = ?", type, state, construction);
        String detail;
        if (old == null) {
            Sql.update(c, "INSERT INTO RATE_BASE (POLICY_TYPE, STATE_CODE, CONSTRUCTION_TYPE, RATE_PER_1000, MIN_PREMIUM) "
                    + "VALUES (?,?,?,?,?)", type, state, construction, rate, minimum);
            detail = "new rate " + rate.toPlainString() + ", minimum " + Money.format(minimum);
        } else {
            Sql.update(c, "UPDATE RATE_BASE SET RATE_PER_1000 = ?, MIN_PREMIUM = ? WHERE POLICY_TYPE = ? AND STATE_CODE = ? "
                    + "AND CONSTRUCTION_TYPE = ?", rate, minimum, type, state, construction);
            detail = "rate " + ((BigDecimal) old.get("ratePer1000")).toPlainString() + " to " + rate.toPlainString()
                    + ", minimum " + Money.format((BigDecimal) old.get("minPremium")) + " to " + Money.format(minimum);
        }
        ctx.audit("uw/rateBaseSave", "RATE_BASE", type + "/" + state + "/" + construction, detail);
        return Sql.one(c, "SELECT * FROM RATE_BASE WHERE POLICY_TYPE = ? AND STATE_CODE = ? AND CONSTRUCTION_TYPE = ?",
                type, state, construction);
    }

    private Map<String, Object> rateFactorSave(Ctx ctx, Params p) throws Exception {
        String type = p.str("factorType", true, 20);
        String code = p.str("factorCode", true, 20);
        BigDecimal value = decimal(p, "factorValue", FACTOR_MIN, FACTOR_MAX, 4);
        Connection c = ctx.connection();
        if (type != null && Sql.count(c, "SELECT COUNT(*) FROM RATE_FACTOR WHERE FACTOR_TYPE = ?", type) == 0) {
            p.error("factorType", "Not a known factor type");
        }
        if (code != null && !code.matches("[A-Z0-9_]+")) {
            p.error("factorCode", "Use capital letters, digits and underscore only");
        }
        p.check();
        Map<String, Object> old = Sql.one(c, "SELECT FACTOR_VALUE FROM RATE_FACTOR WHERE FACTOR_TYPE = ? AND FACTOR_CODE = ?",
                type, code);
        String detail;
        if (old == null) {
            Sql.update(c, "INSERT INTO RATE_FACTOR (FACTOR_TYPE, FACTOR_CODE, FACTOR_VALUE) VALUES (?,?,?)", type, code, value);
            detail = "new value " + value.toPlainString();
        } else {
            Sql.update(c, "UPDATE RATE_FACTOR SET FACTOR_VALUE = ? WHERE FACTOR_TYPE = ? AND FACTOR_CODE = ?", value, type, code);
            detail = "value " + ((BigDecimal) old.get("factorValue")).toPlainString() + " to " + value.toPlainString();
        }
        ctx.audit("uw/rateFactorSave", "RATE_FACTOR", type + "/" + code, detail);
        return Sql.one(c, "SELECT * FROM RATE_FACTOR WHERE FACTOR_TYPE = ? AND FACTOR_CODE = ?", type, code);
    }
}
