package com.pinsure.server.policy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Ledger;
import com.pinsure.server.Sql;
import com.pinsure.server.billing.BillingService;
import com.pinsure.server.reins.ReinsService;

/**
 * Policy life cycle shared by the policy module, the underwriting module and the jobs. The status transition table
 * lives here and nowhere else; every status change goes through {@link #moveTo}, which writes POLICY_HISTORY and an
 * audit row. Nothing here commits.
 *
 * <p>Locking: {@link #lock} and {@link #lockVersion} bump POLICY.ROW_VERSION first, which takes the row lock for the
 * rest of the transaction. A caller that holds the lock does not bump again.
 */
public final class PolicyService {
    private static final Map<String, List<String>> TRANSITIONS = new LinkedHashMap<String, List<String>>();

    static {
        TRANSITIONS.put("QUOTE", Arrays.asList("REFERRED", "DECLINED", "BOUND", "ACTIVE"));
        TRANSITIONS.put("REFERRED", Arrays.asList("QUOTE", "DECLINED"));
        TRANSITIONS.put("BOUND", Arrays.asList("ACTIVE", "CANCELLED"));
        TRANSITIONS.put("ACTIVE", Arrays.asList("CANCELLED", "EXPIRED"));
        TRANSITIONS.put("CANCELLED", Arrays.asList("ACTIVE"));
        TRANSITIONS.put("DECLINED", Collections.<String>emptyList());
        TRANSITIONS.put("EXPIRED", Collections.<String>emptyList());
    }

    /** What a quote or requote request carries; the module validates shape, the service validates references. */
    public static final class QuoteRequest {
        public int customerId;
        public int propertyId;
        public int agentId;
        public String policyType;
        public int termMonths;
        public int deductible;
        public java.sql.Date effectiveDate;
        public String paymentPlanCode;
        public List<RatingEngine.Coverage> coverages = new ArrayList<RatingEngine.Coverage>();
        /** Set for a renewal quote: the expiring policy. */
        public Integer priorPolicyId;
        public int renewalCount;
    }

    private PolicyService() {
    }

    // ------------------------------------------------------------------ transitions and locking

    public static boolean canMove(String from, String to) {
        List<String> allowed = TRANSITIONS.get(from);
        return allowed != null && allowed.contains(to);
    }

    public static List<String> nextStatuses(String from) {
        List<String> allowed = TRANSITIONS.get(from);
        return allowed == null ? Collections.<String>emptyList() : allowed;
    }

    /** Locks the policy row (ROW_VERSION + 1) and returns it. E_NOT_FOUND when it does not exist. */
    public static Map<String, Object> lock(Ctx ctx, int policyId) throws Exception {
        Connection c = ctx.connection();
        int n = Sql.update(c, "UPDATE POLICY SET ROW_VERSION = ROW_VERSION + 1 WHERE POLICY_ID = ?",
                Integer.valueOf(policyId));
        if (n == 0) {
            throw ApiException.notFound("Policy");
        }
        return load(c, policyId);
    }

    /** Locks the row only if it still has the given version: E_CONFLICT when someone changed it, E_NOT_FOUND if gone. */
    public static Map<String, Object> lockVersion(Ctx ctx, int policyId, int rowVersion) throws Exception {
        Connection c = ctx.connection();
        int n = Sql.update(c, "UPDATE POLICY SET ROW_VERSION = ROW_VERSION + 1 WHERE POLICY_ID = ? AND ROW_VERSION = ?",
                Integer.valueOf(policyId), Integer.valueOf(rowVersion));
        if (n == 0) {
            if (Sql.count(c, "SELECT COUNT(*) FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId)) == 0) {
                throw ApiException.notFound("Policy");
            }
            throw ApiException.conflict("This policy was changed by someone else. Reload it and try again.");
        }
        return load(c, policyId);
    }

    public static Map<String, Object> load(Connection c, int policyId) throws SQLException {
        return Sql.one(c, "SELECT * FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
    }

    /**
     * Moves the policy to a new status. The caller holds the lock. Refused with E_STATE when the table does not allow
     * the move. Writes POLICY_HISTORY and the audit row "policy/&lt;event&gt;".
     */
    public static void moveTo(Ctx ctx, int policyId, String to, String eventType, String note) throws Exception {
        Connection c = ctx.connection();
        Object cur = Sql.scalar(c, "SELECT STATUS_CODE FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        if (cur == null) {
            throw ApiException.notFound("Policy");
        }
        String from = (String) cur;
        if (!canMove(from, to)) {
            throw ApiException.state("A policy cannot change from " + from + " to " + to + ".");
        }
        Sql.update(c, "UPDATE POLICY SET STATUS_CODE = ?, UPDATED_AT = ?, UPDATED_BY = ? WHERE POLICY_ID = ?", to,
                ctx.now(), ctx.username(), Integer.valueOf(policyId));
        history(ctx, policyId, eventType, from, to, note);
        ctx.audit("policy/" + eventType.toLowerCase(), "POLICY", Integer.valueOf(policyId),
                Audit.trunc(from + " to " + to + (note == null ? "" : ": " + note), 400));
    }

    /**
     * True when the calendar day is before today. Clock.today() is midnight, but the comparison is made in whole days
     * ({@link Dates#daysBetween}) so it does not depend on the time of day of either date.
     */
    public static boolean isPast(java.sql.Date day, Ctx ctx) {
        return Dates.daysBetween(day, ctx.today()) > 0;
    }

    /** True when the calendar day is after today (whole days, see {@link #isPast}). */
    public static boolean isFuture(java.sql.Date day, Ctx ctx) {
        return Dates.daysBetween(ctx.today(), day) > 0;
    }

    static void history(Ctx ctx, int policyId, String eventType, String from, String to, String note)
            throws SQLException {
        Sql.update(ctx.connection(), "INSERT INTO POLICY_HISTORY (POLICY_ID, EVENT_TIME, EVENT_TYPE, FROM_STATUS, "
                + "TO_STATUS, USERNAME, NOTE_TEXT) VALUES (?,?,?,?,?,?,?)", Integer.valueOf(policyId), ctx.now(),
                eventType, from, to, ctx.username(), Audit.trunc(note, 300));
    }

    // ------------------------------------------------------------------ quoting

    /** Rates a request without saving anything. */
    public static Map<String, Object> preview(Ctx ctx, QuoteRequest req) throws Exception {
        return rateRequest(ctx, req, null);
    }

    /** Creates the policy as QUOTE, REFERRED or DECLINED with coverages, rating detail, history and referrals. */
    public static Map<String, Object> createQuote(Ctx ctx, QuoteRequest req) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> ws = rateRequest(ctx, req, null);
        String status = (String) ws.get("outcome");
        String policyNo = ctx.nextNumber("POLICY");
        java.sql.Date expiration = Dates.addMonths(req.effectiveDate, req.termMonths);
        int id = Sql.insert(c, "INSERT INTO POLICY (POLICY_NO, CUSTOMER_ID, PROPERTY_ID, AGENT_ID, POLICY_TYPE, STATUS_CODE, "
                + "EFFECTIVE_DATE, EXPIRATION_DATE, TERM_MONTHS, DEDUCTIBLE_AMT, PAYMENT_PLAN_CODE, BASE_PREMIUM, TAX_AMT, "
                + "FEE_AMT, TOTAL_PREMIUM, PRIOR_POLICY_ID, RENEWAL_COUNT, RATING_DETAIL, ROW_VERSION, CREATED_AT, "
                + "CREATED_BY, UPDATED_AT, UPDATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,?,?,?)",
                policyNo, Integer.valueOf(req.customerId), Integer.valueOf(req.propertyId), Integer.valueOf(req.agentId),
                req.policyType, status, req.effectiveDate, expiration, Integer.valueOf(req.termMonths),
                new BigDecimal(req.deductible).setScale(2), req.paymentPlanCode, ws.get("base"), ws.get("tax"),
                ws.get("fee"), ws.get("total"), req.priorPolicyId, Integer.valueOf(req.renewalCount),
                RatingEngine.toDetail(ws), ctx.now(), ctx.username(), ctx.now(), ctx.username());
        insertCoverages(c, id, ws);
        if ("REFERRED".equals(status)) {
            insertReferrals(ctx, id, ws);
        }
        String event = req.priorPolicyId == null ? "QUOTE" : "RENEWAL";
        history(ctx, id, event, null, status, outcomeNote(ws));
        ctx.audit("policy/" + event.toLowerCase(), "POLICY", Integer.valueOf(id), policyNo + " " + status + " total "
                + Money.format((BigDecimal) ws.get("total")));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policyId", Integer.valueOf(id));
        out.put("policyNo", policyNo);
        out.put("statusCode", status);
        out.put("worksheet", ws);
        return out;
    }

    /**
     * Re-rates a QUOTE or REFERRED policy with new values. Coverages are replaced, pending referrals are replaced by
     * the ones the new rating raises, and the status follows the outcome.
     */
    public static Map<String, Object> requote(Ctx ctx, int policyId, int rowVersion, QuoteRequest req)
            throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = lockVersion(ctx, policyId, rowVersion);
        String cur = (String) pol.get("statusCode");
        if (!"QUOTE".equals(cur) && !"REFERRED".equals(cur)) {
            throw ApiException.state("Only a quote or a referred quote can be requoted.");
        }
        Map<String, Object> ws = rateRequest(ctx, req, Integer.valueOf(policyId));
        String status = (String) ws.get("outcome");
        java.sql.Date expiration = Dates.addMonths(req.effectiveDate, req.termMonths);
        Sql.update(c, "UPDATE POLICY SET CUSTOMER_ID = ?, PROPERTY_ID = ?, AGENT_ID = ?, POLICY_TYPE = ?, EFFECTIVE_DATE = ?, "
                + "EXPIRATION_DATE = ?, TERM_MONTHS = ?, DEDUCTIBLE_AMT = ?, PAYMENT_PLAN_CODE = ?, BASE_PREMIUM = ?, "
                + "TAX_AMT = ?, FEE_AMT = ?, TOTAL_PREMIUM = ?, RATING_DETAIL = ?, UPDATED_AT = ?, UPDATED_BY = ? "
                + "WHERE POLICY_ID = ?", Integer.valueOf(req.customerId), Integer.valueOf(req.propertyId),
                Integer.valueOf(req.agentId), req.policyType, req.effectiveDate, expiration,
                Integer.valueOf(req.termMonths), new BigDecimal(req.deductible).setScale(2), req.paymentPlanCode,
                ws.get("base"), ws.get("tax"), ws.get("fee"), ws.get("total"), RatingEngine.toDetail(ws), ctx.now(),
                ctx.username(), Integer.valueOf(policyId));
        Sql.update(c, "DELETE FROM POLICY_COVERAGE WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        insertCoverages(c, policyId, ws);
        Sql.update(c, "DELETE FROM UW_REFERRAL WHERE POLICY_ID = ? AND STATUS_CODE = 'PENDING'", Integer.valueOf(policyId));
        if ("REFERRED".equals(status)) {
            insertReferrals(ctx, policyId, ws);
        }
        if (cur.equals(status)) {
            history(ctx, policyId, "REQUOTE", cur, status, outcomeNote(ws));
            ctx.audit("policy/requote", "POLICY", Integer.valueOf(policyId), status + " total "
                    + Money.format((BigDecimal) ws.get("total")));
        } else {
            moveTo(ctx, policyId, status, "REQUOTE", outcomeNote(ws));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policyId", Integer.valueOf(policyId));
        out.put("statusCode", status);
        out.put("worksheet", ws);
        return out;
    }

    /** Request values stored on a policy, with its current coverage limits. */
    public static QuoteRequest requestFrom(Connection c, Map<String, Object> pol) throws SQLException {
        QuoteRequest req = new QuoteRequest();
        req.customerId = ((Number) pol.get("customerId")).intValue();
        req.propertyId = ((Number) pol.get("propertyId")).intValue();
        req.agentId = ((Number) pol.get("agentId")).intValue();
        req.policyType = (String) pol.get("policyType");
        req.termMonths = ((Number) pol.get("termMonths")).intValue();
        req.deductible = ((BigDecimal) pol.get("deductibleAmt")).intValue();
        req.effectiveDate = (java.sql.Date) pol.get("effectiveDate");
        req.paymentPlanCode = (String) pol.get("paymentPlanCode");
        req.priorPolicyId = (Integer) pol.get("priorPolicyId");
        req.renewalCount = ((Number) pol.get("renewalCount")).intValue();
        for (Map<String, Object> cv : Sql.list(c, "SELECT COVERAGE_CODE, LIMIT_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "ORDER BY COVERAGE_ID", pol.get("policyId"))) {
            req.coverages.add(new RatingEngine.Coverage((String) cv.get("coverageCode"), (BigDecimal) cv.get("limitAmt")));
        }
        return req;
    }

    private static Map<String, Object> rateRequest(Ctx ctx, QuoteRequest req, Integer policyId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> cust = Sql.one(c, "SELECT CUSTOMER_ID, STATUS_CODE, CREDIT_SCORE, RISK_TIER FROM CUSTOMER "
                + "WHERE CUSTOMER_ID = ?", Integer.valueOf(req.customerId));
        if (cust == null) {
            throw RatingEngine.fieldError("customerId", "Customer was not found.");
        }
        if (!"ACTIVE".equals(cust.get("statusCode"))) {
            throw RatingEngine.fieldError("customerId", "Customer is inactive.");
        }
        Map<String, Object> prop = Sql.one(c, "SELECT * FROM PROPERTY WHERE PROPERTY_ID = ?", Integer.valueOf(req.propertyId));
        if (prop == null) {
            throw RatingEngine.fieldError("propertyId", "Property was not found.");
        }
        if (((Number) prop.get("customerId")).intValue() != req.customerId) {
            throw RatingEngine.fieldError("propertyId", "Property does not belong to this customer.");
        }
        Object agent = Sql.scalar(c, "SELECT STATUS_CODE FROM AGENT WHERE AGENT_ID = ?", Integer.valueOf(req.agentId));
        if (agent == null) {
            throw RatingEngine.fieldError("agentId", "Agent was not found.");
        }
        if (!"ACTIVE".equals(agent)) {
            throw RatingEngine.fieldError("agentId", "Agent is inactive.");
        }
        Object plan = Sql.scalar(c, "SELECT ACTIVE_FLAG FROM PAYMENT_PLAN WHERE PLAN_CODE = ?", req.paymentPlanCode);
        if (plan == null || ((Number) plan).intValue() != 1) {
            throw RatingEngine.fieldError("paymentPlanCode", "Payment plan is not available.");
        }
        RatingEngine.Input in = new RatingEngine.Input();
        in.policyType = req.policyType;
        in.stateCode = ((String) prop.get("stateCode")).trim();
        in.constructionType = (String) prop.get("constructionType");
        in.roofType = (String) prop.get("roofType");
        in.protectiveDevices = (String) prop.get("protectiveDevices");
        in.territoryCode = (String) prop.get("territoryCode");
        in.riskTier = (String) cust.get("riskTier");
        in.yearBuilt = ((Number) prop.get("yearBuilt")).intValue();
        in.roofYear = ((Number) prop.get("roofYear")).intValue();
        in.protectionClass = ((Number) prop.get("protectionClass")).intValue();
        in.priorClaims5yr = ((Number) prop.get("priorClaims5yr")).intValue();
        in.creditScore = ((Number) cust.get("creditScore")).intValue();
        in.customerId = req.customerId;
        in.policyId = policyId;
        in.priorPolicyId = req.priorPolicyId;
        in.termMonths = req.termMonths;
        in.deductible = req.deductible;
        in.replacementValue = (BigDecimal) prop.get("replacementValue");
        in.effectiveDate = req.effectiveDate;
        in.coverages = req.coverages;
        return RatingEngine.rate(ctx, in);
    }

    @SuppressWarnings("unchecked")
    private static void insertCoverages(Connection c, int policyId, Map<String, Object> ws) throws SQLException {
        for (Object o : (List<Object>) ws.get("lines")) {
            Map<String, Object> line = (Map<String, Object>) o;
            Sql.update(c, "INSERT INTO POLICY_COVERAGE (POLICY_ID, COVERAGE_CODE, LIMIT_AMT, PREMIUM_AMT) VALUES (?,?,?,?)",
                    Integer.valueOf(policyId), line.get("coverage"), line.get("limit"), line.get("premium"));
        }
    }

    private static void insertReferrals(Ctx ctx, int policyId, Map<String, Object> ws) throws SQLException {
        for (Object o : (List<?>) ws.get("referralReasons")) {
            Map<?, ?> r = (Map<?, ?>) o;
            Sql.update(ctx.connection(), "INSERT INTO UW_REFERRAL (POLICY_ID, REASON_CODE, REASON_TEXT, STATUS_CODE, "
                    + "REQUESTED_AT, REQUESTED_BY) VALUES (?,?,?,'PENDING',?,?)", Integer.valueOf(policyId),
                    r.get("code"), Audit.trunc((String) r.get("text"), 200), ctx.now(), ctx.username());
        }
    }

    private static String outcomeNote(Map<String, Object> ws) {
        StringBuilder sb = new StringBuilder((String) ws.get("outcome"));
        String sep = ": ";
        for (Object key : new Object[] {"declineReasons", "referralReasons"}) {
            for (Object o : (List<?>) ws.get((String) key)) {
                sb.append(sep).append(((Map<?, ?>) o).get("code"));
                sep = ", ";
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ bind and renewal

    /**
     * Binds a QUOTE policy. The row version must match (E_CONFLICT). The quote is re-rated: a moratorium on the
     * effective date refuses the bind (E_MORATORIUM), and an outcome other than QUOTE refuses it (E_STATE). The quoted
     * premium is kept as quoted. In one transaction: status BOUND (effective date after today) or ACTIVE, history,
     * invoices, commission (NEW, or RENEWAL for a renewal quote), ledger PREMIUM_BILLED, the prior policy's
     * RENEWAL_STATUS RENEWED for a renewal, the reinsurance premium cession, and the audit row.
     */
    public static void bind(Ctx ctx, int policyId, int rowVersion) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = lockVersion(ctx, policyId, rowVersion);
        if (!"QUOTE".equals(pol.get("statusCode"))) {
            throw ApiException.state("Only a quote can be bound.");
        }
        Map<String, Object> ws = rateRequest(ctx, requestFrom(c, pol), Integer.valueOf(policyId));
        Object mor = ws.get("moratorium");
        if (mor != null) {
            throw new ApiException(ApiProtocol.E_MORATORIUM, "A moratorium applies to this policy: "
                    + ((Map<?, ?>) mor).get("reasonText"));
        }
        if ("REFERRED".equals(ws.get("outcome"))) {
            // A referral the underwriter approved (or approved with conditions) lets the same reasons through again.
            String open = unapprovedReason(c, policyId, ws);
            if (open != null) {
                throw ApiException.state("Underwriter approval is required (" + open + "). Requote the policy before binding.");
            }
        } else if (!"QUOTE".equals(ws.get("outcome"))) {
            throw ApiException.state("Re-rating now gives " + ws.get("outcome") + ". Requote the policy before binding.");
        }
        String target = isFuture((java.sql.Date) pol.get("effectiveDate"), ctx) ? "BOUND" : "ACTIVE";
        Sql.update(c, "UPDATE POLICY SET BOUND_AT = ?, BOUND_BY = ? WHERE POLICY_ID = ?", ctx.now(), ctx.username(),
                Integer.valueOf(policyId));
        moveTo(ctx, policyId, target, "BIND", "bound as " + target);
        BillingService.generateInvoices(ctx, policyId);
        Integer prior = (Integer) pol.get("priorPolicyId");
        BillingService.recordCommission(ctx, policyId, prior == null ? "NEW" : "RENEWAL");
        ctx.failPoint("policy.bind.afterInvoices");
        Ledger.post(c, ctx.now(), Ledger.PREMIUM_BILLED, Integer.valueOf(policyId), null,
                (BigDecimal) pol.get("totalPremium"), (String) pol.get("policyNo"), ctx.username());
        if (prior != null) {
            Sql.update(c, "UPDATE POLICY SET RENEWAL_STATUS = 'RENEWED' WHERE POLICY_ID = ?", prior);
            ctx.audit("policy/renewed", "POLICY", prior, "renewal " + pol.get("policyNo") + " bound");
        }
        ReinsService.cedePolicyPremium(ctx, policyId);
    }

    /** The first referral reason in the worksheet that has no APPROVED or CONDITIONAL decision on this policy, or null. */
    private static String unapprovedReason(Connection c, int policyId, Map<String, Object> ws) throws SQLException {
        for (Object o : (List<?>) ws.get("referralReasons")) {
            Object code = ((Map<?, ?>) o).get("code");
            if (Sql.count(c, "SELECT COUNT(*) FROM UW_REFERRAL WHERE POLICY_ID = ? AND REASON_CODE = ? "
                    + "AND STATUS_CODE IN ('APPROVED','CONDITIONAL')", Integer.valueOf(policyId), code) == 0) {
                return String.valueOf(code);
            }
        }
        return null;
    }

    /**
     * SQL condition (outer policy alias P): the policy has a renewal that is still open. A renewal is open while it is
     * BOUND or ACTIVE, or a QUOTE/REFERRED that has not lapsed.
     */
    public static final String OPEN_RENEWAL_EXISTS = "EXISTS (SELECT 1 FROM POLICY R WHERE R.PRIOR_POLICY_ID = P.POLICY_ID "
            + "AND (R.STATUS_CODE IN ('BOUND','ACTIVE') OR (R.STATUS_CODE IN ('QUOTE','REFERRED') "
            + "AND (R.RENEWAL_STATUS IS NULL OR R.RENEWAL_STATUS <> 'LAPSED'))))";

    public static boolean hasOpenRenewal(Connection c, int policyId) throws SQLException {
        return Sql.count(c, "SELECT COUNT(*) FROM POLICY P WHERE P.POLICY_ID = ? AND " + OPEN_RENEWAL_EXISTS,
                Integer.valueOf(policyId)) > 0;
    }

    /**
     * Creates the renewal quote of an ACTIVE or EXPIRED policy and returns its id: effective on the expiration date,
     * same term and coverages, re-rated, renewal count + 1, linked through PRIOR_POLICY_ID. One open renewal per
     * policy (E_STATE). RENEWAL_STATUS is left unset; the renewal job marks the quote OFFERED.
     */
    public static int createRenewalQuote(Ctx ctx, int policyId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = lock(ctx, policyId);
        String st = (String) pol.get("statusCode");
        if (!"ACTIVE".equals(st) && !"EXPIRED".equals(st)) {
            throw ApiException.state("Only an active or expired policy can be renewed.");
        }
        if (hasOpenRenewal(c, policyId)) {
            throw ApiException.state("This policy already has an open renewal.");
        }
        QuoteRequest req = requestFrom(c, pol);
        req.effectiveDate = (java.sql.Date) pol.get("expirationDate");
        req.priorPolicyId = Integer.valueOf(policyId);
        req.renewalCount = ((Number) pol.get("renewalCount")).intValue() + 1;
        Map<String, Object> made = createQuote(ctx, req);
        ctx.audit("policy/renew", "POLICY", Integer.valueOf(policyId), "renewal quote " + made.get("policyNo"));
        return ((Number) made.get("policyId")).intValue();
    }

    // ------------------------------------------------------------------ endorse, cancel, reinstate

    /**
     * Changes the limit of one coverage that is already on an ACTIVE or BOUND policy. The line premium moves in
     * proportion to the limit; the change is charged pro rata for the days from the endorsement date to expiration.
     * Base (with the minimum-premium floor), tax and total move with it; the invoice and the ledger follow in the same
     * transaction. Returns the ENDORSEMENT row.
     */
    public static Map<String, Object> endorse(Ctx ctx, int policyId, String coverageCode, BigDecimal newLimit,
            java.sql.Date effective, String description) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = lock(ctx, policyId);
        String status = (String) pol.get("statusCode");
        if (!"ACTIVE".equals(status) && !"BOUND".equals(status)) {
            throw ApiException.state("Only an active or bound policy can be endorsed.");
        }
        java.sql.Date start = (java.sql.Date) pol.get("effectiveDate");
        java.sql.Date end = (java.sql.Date) pol.get("expirationDate");
        if (effective.before(start) || !effective.before(end)) {
            throw RatingEngine.fieldError("effectiveDate", "The endorsement date must fall within the policy term.");
        }
        Map<String, Object> cov = Sql.one(c, "SELECT LIMIT_AMT, PREMIUM_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "AND COVERAGE_CODE = ?", Integer.valueOf(policyId), coverageCode);
        if (cov == null) {
            throw RatingEngine.fieldError("coverageCode", "Coverage " + coverageCode + " is not on this policy.");
        }
        Map<String, Object> rc = Sql.one(c, "SELECT MIN_LIMIT, MAX_LIMIT FROM RATE_COVERAGE WHERE COVERAGE_CODE = ?",
                coverageCode);
        BigDecimal min = (BigDecimal) rc.get("minLimit");
        BigDecimal max = (BigDecimal) rc.get("maxLimit");
        if (newLimit.compareTo(min) < 0 || newLimit.compareTo(max) > 0) {
            throw RatingEngine.fieldError("newLimit", "Limit must be between " + min.toPlainString() + " and "
                    + max.toPlainString() + ".");
        }
        BigDecimal oldLimit = (BigDecimal) cov.get("limitAmt");
        if (newLimit.compareTo(oldLimit) == 0) {
            throw RatingEngine.fieldError("newLimit", "The new limit is the same as the current limit.");
        }
        BigDecimal oldPrem = (BigDecimal) cov.get("premiumAmt");
        BigDecimal newFull = oldPrem.multiply(newLimit).divide(oldLimit, 2, java.math.RoundingMode.HALF_UP);
        int termDays = Dates.daysBetween(start, end);
        int remaining = Dates.daysBetween(effective, end);
        BigDecimal share = BigDecimal.valueOf(remaining).divide(BigDecimal.valueOf(termDays), 6,
                java.math.RoundingMode.HALF_UP);
        BigDecimal lineChange = newFull.subtract(oldPrem).multiply(share).setScale(2, java.math.RoundingMode.HALF_UP);
        BigDecimal oldSubtotal = (BigDecimal) Sql.scalar(c, "SELECT SUM(PREMIUM_AMT) FROM POLICY_COVERAGE WHERE POLICY_ID = ?",
                Integer.valueOf(policyId));
        BigDecimal newSubtotal = oldSubtotal.add(lineChange);
        BigDecimal minPremium = minPremiumOf(pol);
        BigDecimal base = Money.round(newSubtotal.compareTo(minPremium) < 0 ? minPremium : newSubtotal);
        BigDecimal taxRate = ctx.settingDecimal("TAX_RATE", new BigDecimal("0.0300"));
        BigDecimal tax = Money.round(base.multiply(taxRate));
        BigDecimal total = base.add(tax).add((BigDecimal) pol.get("feeAmt"));
        BigDecimal premiumChange = total.subtract((BigDecimal) pol.get("totalPremium"));

        Sql.update(c, "UPDATE POLICY_COVERAGE SET LIMIT_AMT = ?, PREMIUM_AMT = ? WHERE POLICY_ID = ? AND COVERAGE_CODE = ?",
                newLimit, oldPrem.add(lineChange), Integer.valueOf(policyId), coverageCode);
        Sql.update(c, "UPDATE POLICY SET BASE_PREMIUM = ?, TAX_AMT = ?, TOTAL_PREMIUM = ?, UPDATED_AT = ?, UPDATED_BY = ? "
                + "WHERE POLICY_ID = ?", base, tax, total, ctx.now(), ctx.username(), Integer.valueOf(policyId));
        Object maxNo = Sql.scalar(c, "SELECT MAX(ENDORSEMENT_NO) FROM ENDORSEMENT WHERE POLICY_ID = ?",
                Integer.valueOf(policyId));
        int no = maxNo == null ? 1 : ((Number) maxNo).intValue() + 1;
        int endorsementId = Sql.insert(c, "INSERT INTO ENDORSEMENT (POLICY_ID, ENDORSEMENT_NO, EFFECTIVE_DATE, COVERAGE_CODE, "
                + "OLD_LIMIT, NEW_LIMIT, PREMIUM_CHANGE, DESCRIPTION, CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?)",
                Integer.valueOf(policyId), Integer.valueOf(no), effective, coverageCode, oldLimit, newLimit,
                premiumChange, Audit.trunc(description, 200), ctx.now(), ctx.username());
        history(ctx, policyId, "ENDORSE", status, status, coverageCode + " " + oldLimit.toPlainString() + " to "
                + newLimit.toPlainString() + ", premium " + Money.format(premiumChange));
        ctx.audit("policy/endorse", "POLICY", Integer.valueOf(policyId), "endorsement " + no + " " + coverageCode
                + ", premium " + Money.format(premiumChange));
        ctx.failPoint("policy.endorse.beforeBilling");
        BillingService.adjustPremium(ctx, policyId, premiumChange, effective, "endorsement " + no);
        return Sql.one(c, "SELECT * FROM ENDORSEMENT WHERE ENDORSEMENT_ID = ?", Integer.valueOf(endorsementId));
    }

    private static BigDecimal minPremiumOf(Map<String, Object> pol) {
        String detail = (String) pol.get("ratingDetail");
        if (detail == null) {
            return Money.ZERO;
        }
        Object m = RatingEngine.fromDetail(detail).get("minPremium");
        return m == null ? Money.ZERO : (BigDecimal) m;
    }

    /**
     * Cancels an ACTIVE or BOUND policy as of the given date (within the term). Billing settles the cancellation
     * (earned premium, voided invoices, refund request, commission chargeback). Returns the refund row, or null.
     */
    public static Map<String, Object> cancel(Ctx ctx, int policyId, java.sql.Date effective, String reason)
            throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = lock(ctx, policyId);
        String status = (String) pol.get("statusCode");
        if (!"ACTIVE".equals(status) && !"BOUND".equals(status)) {
            throw ApiException.state("Only an active or bound policy can be cancelled.");
        }
        if (effective.before((java.sql.Date) pol.get("effectiveDate"))
                || effective.after((java.sql.Date) pol.get("expirationDate"))) {
            throw RatingEngine.fieldError("effectiveDate", "The cancellation date must fall within the policy term.");
        }
        Map<String, Object> refund = BillingService.settleCancellation(ctx, policyId, effective, reason);
        ctx.failPoint("policy.cancel.afterSettle");
        Sql.update(c, "UPDATE POLICY SET CANCEL_DATE = ?, CANCEL_REASON = ? WHERE POLICY_ID = ?", effective,
                Audit.trunc(reason, 200), Integer.valueOf(policyId));
        moveTo(ctx, policyId, "CANCELLED", "CANCEL", reason);
        return refund;
    }

    /** True when a cancelled policy is still inside the reinstatement window and has not expired. */
    public static boolean canReinstate(Ctx ctx, Map<String, Object> pol) throws SQLException {
        java.sql.Date cancelDate = (java.sql.Date) pol.get("cancelDate");
        if (!"CANCELLED".equals(pol.get("statusCode")) || cancelDate == null) {
            return false;
        }
        int window = ctx.settingInt("REINSTATE_WINDOW_DAYS", 30);
        return Dates.daysBetween(cancelDate, ctx.today()) <= window
                && !isPast((java.sql.Date) pol.get("expirationDate"), ctx);
    }

    /**
     * Reinstates a CANCELLED policy (E_STATE when outside the window, past expiration, or a refund was ISSUED).
     * Invoices reopen, pending or approved refunds are rejected, the commission chargeback is reversed.
     */
    public static void reinstate(Ctx ctx, int policyId, String reason) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = lock(ctx, policyId);
        if (!"CANCELLED".equals(pol.get("statusCode"))) {
            throw ApiException.state("Only a cancelled policy can be reinstated.");
        }
        if (!canReinstate(ctx, pol)) {
            throw ApiException.state("The reinstatement window has closed or the policy has expired.");
        }
        if (Sql.count(c, "SELECT COUNT(*) FROM REFUND WHERE POLICY_ID = ? AND STATUS_CODE = 'ISSUED'",
                Integer.valueOf(policyId)) > 0) {
            throw ApiException.state("A refund has already been issued for this policy.");
        }
        Sql.update(c, "UPDATE REFUND SET STATUS_CODE = 'REJECTED', DECIDED_BY = ?, DECIDED_AT = ? WHERE POLICY_ID = ? "
                + "AND STATUS_CODE IN ('PENDING','APPROVED')", ctx.username(), ctx.now(), Integer.valueOf(policyId));
        BillingService.reopenForReinstatement(ctx, policyId);
        Sql.update(c, "UPDATE POLICY SET CANCEL_DATE = NULL, CANCEL_REASON = NULL WHERE POLICY_ID = ?",
                Integer.valueOf(policyId));
        moveTo(ctx, policyId, "ACTIVE", "REINSTATE", reason);
    }

    // ------------------------------------------------------------------ steps used by the expiration job

    /** BOUND to ACTIVE once the effective date has arrived. Returns false when the policy no longer qualifies. */
    public static boolean activateBound(Ctx ctx, int policyId) throws Exception {
        Map<String, Object> pol = lock(ctx, policyId);
        if (!"BOUND".equals(pol.get("statusCode")) || isFuture((java.sql.Date) pol.get("effectiveDate"), ctx)) {
            return false;
        }
        moveTo(ctx, policyId, "ACTIVE", "ACTIVATE", "effective date reached");
        return true;
    }

    /** ACTIVE to EXPIRED once the expiration date has passed. Returns false when the policy no longer qualifies. */
    public static boolean expire(Ctx ctx, int policyId) throws Exception {
        Map<String, Object> pol = lock(ctx, policyId);
        if (!"ACTIVE".equals(pol.get("statusCode")) || !isPast((java.sql.Date) pol.get("expirationDate"), ctx)) {
            return false;
        }
        moveTo(ctx, policyId, "EXPIRED", "EXPIRE", "expiration date passed");
        return true;
    }

    /** An offered renewal quote whose effective date has passed gets RENEWAL_STATUS LAPSED. */
    public static boolean lapseRenewal(Ctx ctx, int policyId) throws Exception {
        Map<String, Object> pol = lock(ctx, policyId);
        if (!"QUOTE".equals(pol.get("statusCode")) || !"OFFERED".equals(pol.get("renewalStatus"))
                || !isPast((java.sql.Date) pol.get("effectiveDate"), ctx)) {
            return false;
        }
        Sql.update(ctx.connection(), "UPDATE POLICY SET RENEWAL_STATUS = 'LAPSED', UPDATED_AT = ?, UPDATED_BY = ? "
                + "WHERE POLICY_ID = ?", ctx.now(), ctx.username(), Integer.valueOf(policyId));
        history(ctx, policyId, "LAPSE", "QUOTE", "QUOTE", "renewal offer lapsed");
        ctx.audit("policy/lapse", "POLICY", Integer.valueOf(policyId), "renewal offer lapsed");
        return true;
    }

    /** Marks a renewal quote OFFERED (renewal job). */
    public static void markOffered(Ctx ctx, int policyId) throws Exception {
        Sql.update(ctx.connection(), "UPDATE POLICY SET RENEWAL_STATUS = 'OFFERED', UPDATED_AT = ?, UPDATED_BY = ? "
                + "WHERE POLICY_ID = ?", ctx.now(), ctx.username(), Integer.valueOf(policyId));
        ctx.audit("policy/offer", "POLICY", Integer.valueOf(policyId), "renewal offered");
    }

    // ------------------------------------------------------------------ list responses

    /**
     * Runs a search and shapes the contract's list response {rows, count, truncated, limit}. It reads one row more
     * than the limit to know whether the list was cut.
     */
    public static Map<String, Object> listResponse(Connection c, String sql, int limit, List<Object> args)
            throws SQLException {
        List<Map<String, Object>> rows = Sql.listMax(c, sql, limit + 1, args.toArray());
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = new ArrayList<Map<String, Object>>(rows.subList(0, limit));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", rows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("limit", Integer.valueOf(limit));
        return out;
    }

    // ------------------------------------------------------------------ what the caller may do next

    /** Names among requote, bind, endorse, renew, cancel, reinstate that fit the status and the caller's permissions. */
    public static List<Object> allowedActions(Ctx ctx, Map<String, Object> pol) throws SQLException {
        String st = (String) pol.get("statusCode");
        boolean live = "ACTIVE".equals(st) || "BOUND".equals(st);
        List<Object> out = new ArrayList<Object>();
        if (("QUOTE".equals(st) || "REFERRED".equals(st)) && ctx.hasPermission("POLICY_QUOTE")) {
            out.add("requote");
        }
        if ("QUOTE".equals(st) && ctx.hasPermission("POLICY_BIND")) {
            out.add("bind");
        }
        if (live && ctx.hasPermission("POLICY_ENDORSE")) {
            out.add("endorse");
        }
        if (("ACTIVE".equals(st) || "EXPIRED".equals(st)) && ctx.hasPermission("POLICY_RENEW")
                && !hasOpenRenewal(ctx.connection(), ((Number) pol.get("policyId")).intValue())) {
            out.add("renew");
        }
        if (live && ctx.hasPermission("POLICY_CANCEL")) {
            out.add("cancel");
        }
        if (ctx.hasPermission("POLICY_CANCEL") && canReinstate(ctx, pol)) {
            out.add("reinstate");
        }
        return out;
    }
}
