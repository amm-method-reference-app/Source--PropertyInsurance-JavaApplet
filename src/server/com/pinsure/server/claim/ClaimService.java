package com.pinsure.server.claim;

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
import com.pinsure.server.Work;
import com.pinsure.server.reins.ReinsService;

/**
 * The claim rules: first notice of loss, assignment, reserves, payments, status changes and the SIU disposition.
 * {@link ClaimModule} reads and validates the request; this class applies the rules and shapes the response.
 *
 * <p>Money rules: a reserve or payment up to its approval limit (RESERVE_APPROVAL_LIMIT, PAYMENT_APPROVAL_LIMIT) is
 * APPROVED at once and the requester is recorded as the decider; above the limit it stays PENDING until a different
 * user with CLAIM_APPROVE decides it. Every money action first takes the claim row (ROW_VERSION + 1) so concurrent
 * actions on one claim run one after the other, then changes the payment, the claim totals, the ledger and the loss
 * cession in the caller's single transaction. Nothing here commits.</p>
 *
 * <p>The schema has no note column on CLAIM_RESERVE and CLAIM_PAYMENT, so decision notes and void reasons are kept
 * in the audit row. Failure points ("claim.payment.afterTotals", "claim.payment.afterLedger",
 * "claim.payment.afterCession") let tests prove that a late failure leaves no partial update.</p>
 */
public final class ClaimService {
    public static final String[] LOSS_TYPES = {"FIRE", "WATER", "WIND", "HAIL", "THEFT", "VANDALISM", "LIABILITY",
        "OTHER"};
    public static final String[] STATUSES = {"FNOL", "ASSIGNED", "INVESTIGATING", "ASSESSED", "APPROVED", "SETTLED",
        "DENIED", "CLOSED", "REOPENED", "LITIGATION"};
    public static final String[] ACTIVITY_TYPES = {"NOTE", "INSPECTION", "CONTACT", "ESTIMATE", "PHOTO"};
    public static final String[] PAYEE_TYPES = {"INSURED", "VENDOR", "ATTORNEY", "CONTRACTOR"};
    public static final String[] PAYMENT_TYPES = {"INDEMNITY", "EXPENSE"};

    /** SQL fragment (alias CL) for claims that still need work: not closed, denied or settled. */
    public static final String OPEN_CLAIMS = "CL.STATUS_CODE NOT IN ('CLOSED','DENIED','SETTLED')";

    public static final BigDecimal COMPLEX_ABOVE = new BigDecimal("100000.00");
    public static final BigDecimal MODERATE_ABOVE = new BigDecimal("25000.00");

    private static final BigDecimal RESERVE_LIMIT_DEFAULT = new BigDecimal("50000.00");
    private static final BigDecimal PAYMENT_LIMIT_DEFAULT = new BigDecimal("10000.00");
    private static final BigDecimal FORM_1099_DEFAULT = new BigDecimal("600.00");
    private static final BigDecimal TWO = new BigDecimal("2");

    private static final Map<String, List<String>> TRANSITIONS;

    static {
        Map<String, List<String>> t = new LinkedHashMap<String, List<String>>();
        t.put("FNOL", Arrays.asList("ASSIGNED", "DENIED", "CLOSED"));
        t.put("ASSIGNED", Arrays.asList("INVESTIGATING", "DENIED", "CLOSED"));
        t.put("INVESTIGATING", Arrays.asList("ASSESSED", "DENIED", "CLOSED", "LITIGATION"));
        t.put("ASSESSED", Arrays.asList("APPROVED", "DENIED", "CLOSED"));
        t.put("APPROVED", Arrays.asList("SETTLED", "CLOSED"));
        t.put("DENIED", Arrays.asList("REOPENED", "CLOSED"));
        t.put("SETTLED", Arrays.asList("CLOSED", "REOPENED"));
        t.put("CLOSED", Arrays.asList("REOPENED"));
        t.put("REOPENED", Arrays.asList("INVESTIGATING", "ASSIGNED"));
        t.put("LITIGATION", Arrays.asList("SETTLED", "CLOSED", "DENIED"));
        TRANSITIONS = Collections.unmodifiableMap(t);
    }

    private ClaimService() {
    }

    // ------------------------------------------------------------------ small shared helpers

    /** SIMPLE up to 25,000.00, MODERATE up to 100,000.00, COMPLEX above. */
    public static String complexityFor(BigDecimal estimate) {
        if (estimate.compareTo(COMPLEX_ABOVE) > 0) {
            return "COMPLEX";
        }
        if (estimate.compareTo(MODERATE_ABOVE) > 0) {
            return "MODERATE";
        }
        return "SIMPLE";
    }

    /** Statuses a claim may move to from the given status (empty for an unknown status). */
    public static List<String> transitionsFrom(String status) {
        List<String> t = TRANSITIONS.get(status);
        return t == null ? Collections.<String>emptyList() : t;
    }

    static ApiException fieldError(String field, String message) {
        Map<String, String> f = new LinkedHashMap<String, String>();
        f.put(field, message);
        return new ApiException(ApiProtocol.E_VALIDATION, "Please correct the highlighted fields.", f);
    }

    static int intOf(Object o) {
        return o == null ? 0 : ((Number) o).intValue();
    }

    static BigDecimal moneyOf(Object o) {
        return o == null ? Money.ZERO : Money.round((BigDecimal) o);
    }

    /** The contract's list response {rows, count, truncated, limit}; it reads one row more than the limit. */
    static Map<String, Object> listResponse(Connection c, String sql, int limit, List<Object> args)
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

    /** The claim row, or E_NOT_FOUND. */
    static Map<String, Object> loadClaim(Connection c, int claimId) throws SQLException {
        Map<String, Object> claim = Sql.one(c, "SELECT * FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        if (claim == null) {
            throw ApiException.notFound("Claim");
        }
        return claim;
    }

    /**
     * Takes the claim row for this transaction (ROW_VERSION + 1) and returns it as it is after the bump. Every money
     * action calls this first so two actions on one claim never interleave.
     */
    static Map<String, Object> lockClaim(Ctx ctx, int claimId) throws SQLException {
        int n = Sql.update(ctx.connection(), "UPDATE CLAIM SET ROW_VERSION = ROW_VERSION + 1, UPDATED_AT = ?, "
                + "UPDATED_BY = ? WHERE CLAIM_ID = ?", ctx.now(), ctx.username(), Integer.valueOf(claimId));
        if (n == 0) {
            throw ApiException.notFound("Claim");
        }
        return loadClaim(ctx.connection(), claimId);
    }

    /** The claim joined with its policy number and type and the customer name, as the screens show it. */
    static Map<String, Object> claimView(Connection c, int claimId) throws SQLException {
        Map<String, Object> row = Sql.one(c, "SELECT CL.*, P.POLICY_NO, P.POLICY_TYPE, "
                + "CU.FIRST_NAME || ' ' || CU.LAST_NAME AS CUSTOMER_NAME FROM CLAIM CL "
                + "JOIN POLICY P ON P.POLICY_ID = CL.POLICY_ID JOIN CUSTOMER CU ON CU.CUSTOMER_ID = P.CUSTOMER_ID "
                + "WHERE CL.CLAIM_ID = ?", Integer.valueOf(claimId));
        if (row == null) {
            throw ApiException.notFound("Claim");
        }
        return row;
    }

    private static void checkVersion(Map<String, Object> claim, int rowVersion) {
        if (intOf(claim.get("rowVersion")) != rowVersion) {
            throw ApiException.conflict("This claim was changed by someone else. Reload it and try again.");
        }
    }

    /** DWELL for FIRE/WATER/WIND/HAIL/VANDALISM/OTHER, PERSPROP for THEFT, LIAB for LIABILITY. */
    static String coverageCodeFor(String lossType) {
        if ("THEFT".equals(lossType)) {
            return "PERSPROP";
        }
        if ("LIABILITY".equals(lossType)) {
            return "LIAB";
        }
        return "DWELL";
    }

    /** Limit of the coverage that answers this loss type, or null when the policy does not carry it. */
    static BigDecimal coverageLimit(Connection c, int policyId, String lossType) throws SQLException {
        Object v = Sql.scalar(c, "SELECT LIMIT_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? AND COVERAGE_CODE = ?",
                Integer.valueOf(policyId), coverageCodeFor(lossType));
        return v == null ? null : Money.round((BigDecimal) v);
    }

    private static void history(Ctx ctx, int claimId, String from, String to, String note) throws SQLException {
        Sql.update(ctx.connection(), "INSERT INTO CLAIM_STATUS_HISTORY (CLAIM_ID, EVENT_TIME, FROM_STATUS, TO_STATUS, "
                + "USERNAME, NOTE_TEXT) VALUES (?,?,?,?,?,?)", Integer.valueOf(claimId), ctx.now(), from, to,
                ctx.username(), Audit.trunc(note, 300));
    }

    private static Map<String, Object> reserveRow(Connection c, int reserveId) throws SQLException {
        return Sql.one(c, "SELECT * FROM CLAIM_RESERVE WHERE RESERVE_ID = ?", Integer.valueOf(reserveId));
    }

    private static Map<String, Object> paymentRow(Connection c, int paymentId) throws SQLException {
        return Sql.one(c, "SELECT * FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", Integer.valueOf(paymentId));
    }

    private static Map<String, Object> activityRow(Connection c, int activityId) throws SQLException {
        return Sql.one(c, "SELECT * FROM CLAIM_ACTIVITY WHERE ACTIVITY_ID = ?", Integer.valueOf(activityId));
    }

    private static Map<String, Object> pair(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    // ------------------------------------------------------------------ claim/get

    public static Map<String, Object> get(Ctx ctx, int claimId) throws SQLException {
        Connection c = ctx.connection();
        Integer id = Integer.valueOf(claimId);
        Map<String, Object> claim = claimView(c, claimId);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("claim", claim);
        Map<String, Object> cover = new LinkedHashMap<String, Object>();
        cover.put("limit", coverageLimit(c, intOf(claim.get("policyId")), (String) claim.get("lossType")));
        cover.put("deductible", claim.get("deductibleAmt"));
        out.put("coverageSummary", cover);
        out.put("reserves", Sql.list(c, "SELECT * FROM CLAIM_RESERVE WHERE CLAIM_ID = ? ORDER BY RESERVE_ID DESC", id));
        out.put("payments", Sql.list(c, "SELECT * FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? ORDER BY PAYMENT_ID DESC", id));
        out.put("activities", Sql.list(c, "SELECT * FROM CLAIM_ACTIVITY WHERE CLAIM_ID = ? ORDER BY ACTIVITY_ID DESC",
                id));
        out.put("history", Sql.list(c, "SELECT * FROM CLAIM_STATUS_HISTORY WHERE CLAIM_ID = ? ORDER BY HISTORY_ID", id));
        out.put("fraudScores", Sql.list(c, "SELECT * FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ? ORDER BY SCORE_ID DESC",
                id));
        out.put("subrogation", Sql.list(c, "SELECT * FROM SUBROGATION WHERE CLAIM_ID = ? ORDER BY SUBRO_ID", id));
        out.put("recoveries", Sql.list(c, "SELECT * FROM SUBRO_RECOVERY WHERE CLAIM_ID = ? ORDER BY RECOVERY_ID", id));
        out.put("allowedTransitions", new ArrayList<Object>(transitionsFrom((String) claim.get("statusCode"))));
        BigDecimal outstanding = moneyOf(claim.get("totalReserve")).subtract(moneyOf(claim.get("totalPaid")));
        out.put("outstanding", outstanding.signum() < 0 ? Money.ZERO : outstanding);
        return out;
    }

    // ------------------------------------------------------------------ claim/fnol

    public static Map<String, Object> fnol(Ctx ctx, int policyId, java.sql.Date lossDate, String lossType,
            String description, BigDecimal estimate, boolean policeReport) throws Exception {
        Connection c = ctx.connection();
        if (lossDate.after(ctx.today())) {
            throw fieldError("lossDate", "Must not be in the future");
        }
        Map<String, Object> policy = Sql.one(c, "SELECT POLICY_ID, POLICY_NO, STATUS_CODE, EFFECTIVE_DATE, "
                + "EXPIRATION_DATE, DEDUCTIBLE_AMT FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        if (policy == null) {
            throw ApiException.notFound("Policy");
        }
        if (!"ACTIVE".equals(policy.get("statusCode"))) {
            throw ApiException.state("Policy " + policy.get("policyNo") + " is " + policy.get("statusCode")
                    + "; a claim can only be reported on an ACTIVE policy.");
        }
        java.sql.Date effective = (java.sql.Date) policy.get("effectiveDate");
        java.sql.Date expiration = (java.sql.Date) policy.get("expirationDate");
        if (lossDate.before(effective) || lossDate.after(expiration)) {
            throw ApiException.state("The loss date is outside the policy term " + Dates.format(effective) + " to "
                    + Dates.format(expiration) + ".");
        }
        String complexity = complexityFor(estimate);
        String claimNo = ctx.nextNumber("CLAIM");
        int claimId = Sql.insert(c, "INSERT INTO CLAIM (CLAIM_NO, POLICY_ID, LOSS_DATE, REPORTED_DATE, LOSS_TYPE, "
                + "LOSS_DESCRIPTION, LOSS_ESTIMATE, STATUS_CODE, COMPLEXITY, POLICE_REPORT_FLAG, DEDUCTIBLE_AMT, "
                + "ROW_VERSION, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY) "
                + "VALUES (?,?,?,?,?,?,?,'FNOL',?,?,?,1,?,?,?,?)", claimNo, Integer.valueOf(policyId), lossDate,
                ctx.today(), lossType, description, estimate, complexity, Integer.valueOf(policeReport ? 1 : 0),
                policy.get("deductibleAmt"), ctx.now(), ctx.username(), ctx.now(), ctx.username());
        history(ctx, claimId, null, "FNOL", "First notice of loss");
        Sql.update(c, "INSERT INTO CLAIM_ACTIVITY (CLAIM_ID, ACTIVITY_TYPE, DESCRIPTION, DUE_DATE, STATUS_CODE, "
                + "CREATED_AT, CREATED_BY, COMPLETED_AT) VALUES (?,'NOTE',?,NULL,'DONE',?,?,?)",
                Integer.valueOf(claimId), Audit.trunc("First notice of loss: " + lossType + " loss on "
                + Dates.format(lossDate), 300), ctx.now(), ctx.username(), ctx.now());
        FraudEngine.Result fraud = FraudEngine.score(ctx, claimId);
        String manager = Work.firstUserWithRole(ctx, "CLAIMS_MGR");
        if (manager != null) {
            Work.createTask(ctx, "TASK", "Assign claim " + claimNo, "New " + complexity + " " + lossType
                    + " claim on policy " + policy.get("policyNo") + " needs an adjuster.", "CLAIM",
                    Integer.valueOf(claimId), manager, ctx.today(), fraud.siuReferred() ? "HIGH" : "NORMAL");
        }
        ctx.audit("claim/fnol", "CLAIM", Integer.valueOf(claimId), claimNo + " " + lossType + " estimate "
                + Money.format(estimate) + " " + complexity + " fraud " + fraud.score());
        return pair("claim", claimView(c, claimId), "fraud", fraud.toMap());
    }

    // ------------------------------------------------------------------ claim/assign

    public static Map<String, Object> assign(Ctx ctx, int claimId, String assignee, int rowVersion)
            throws SQLException {
        Connection c = ctx.connection();
        Map<String, Object> claim = loadClaim(c, claimId);
        checkVersion(claim, rowVersion);
        String status = (String) claim.get("statusCode");
        if ("CLOSED".equals(status)) {
            throw ApiException.state("A closed claim cannot be assigned. Reopen it first.");
        }
        if (!Work.userHasRole(ctx, assignee, "ADJUSTER") && !Work.userHasRole(ctx, assignee, "CLAIMS_MGR")) {
            throw fieldError("assignedTo", "Must be an active user with the ADJUSTER or CLAIMS_MGR role");
        }
        String next = "FNOL".equals(status) ? "ASSIGNED" : status;
        int n = Sql.update(c, "UPDATE CLAIM SET ASSIGNED_TO = ?, STATUS_CODE = ?, ROW_VERSION = ROW_VERSION + 1, "
                + "UPDATED_AT = ?, UPDATED_BY = ? WHERE CLAIM_ID = ? AND ROW_VERSION = ?", assignee, next, ctx.now(),
                ctx.username(), Integer.valueOf(claimId), Integer.valueOf(rowVersion));
        if (n != 1) {
            throw ApiException.conflict("This claim was changed by someone else. Reload it and try again.");
        }
        if (!next.equals(status)) {
            history(ctx, claimId, status, next, "Assigned to " + assignee);
        }
        Sql.update(c, "UPDATE TASK SET STATUS_CODE = 'DONE', COMPLETED_AT = ? WHERE ENTITY_TYPE = 'CLAIM' "
                + "AND ENTITY_ID = ? AND TASK_KIND = 'TASK' AND STATUS_CODE = 'OPEN' AND TITLE LIKE 'Assign claim%'",
                ctx.now(), Integer.valueOf(claimId));
        String claimNo = (String) claim.get("claimNo");
        Work.notifyUser(ctx, assignee, "Claim " + claimNo + " assigned to you", "You were assigned claim " + claimNo
                + " (" + claim.get("lossType") + ", " + claim.get("complexity") + ").", claimNo);
        ctx.audit("claim/assign", "CLAIM", Integer.valueOf(claimId), claimNo + " assigned to " + assignee);
        return pair("claim", claimView(c, claimId), "assignedTo", assignee);
    }

    // ------------------------------------------------------------------ activities

    public static Map<String, Object> activityAdd(Ctx ctx, int claimId, String type, String description,
            java.sql.Date dueDate) throws SQLException {
        Connection c = ctx.connection();
        Map<String, Object> claim = loadClaim(c, claimId);
        boolean note = "NOTE".equals(type);
        int id = Sql.insert(c, "INSERT INTO CLAIM_ACTIVITY (CLAIM_ID, ACTIVITY_TYPE, DESCRIPTION, DUE_DATE, "
                + "STATUS_CODE, CREATED_AT, CREATED_BY, COMPLETED_AT) VALUES (?,?,?,?,?,?,?,?)",
                Integer.valueOf(claimId), type, description, dueDate, note ? "DONE" : "OPEN", ctx.now(),
                ctx.username(), note ? ctx.now() : null);
        ctx.audit("claim/activityAdd", "CLAIM", Integer.valueOf(claimId), claim.get("claimNo") + " " + type);
        return pair("activity", activityRow(c, id), "claimId", Integer.valueOf(claimId));
    }

    public static Map<String, Object> activityDone(Ctx ctx, int activityId) throws SQLException {
        Connection c = ctx.connection();
        Map<String, Object> activity = activityRow(c, activityId);
        if (activity == null) {
            throw ApiException.notFound("Activity");
        }
        if ("DONE".equals(activity.get("statusCode"))) {
            throw ApiException.state("This activity is already done.");
        }
        Sql.update(c, "UPDATE CLAIM_ACTIVITY SET STATUS_CODE = 'DONE', COMPLETED_AT = ? WHERE ACTIVITY_ID = ? "
                + "AND STATUS_CODE = 'OPEN'", ctx.now(), Integer.valueOf(activityId));
        ctx.audit("claim/activityDone", "CLAIM", activity.get("claimId"), "activity " + activityId + " "
                + activity.get("activityType") + " done");
        return pair("activity", activityRow(c, activityId), "claimId", activity.get("claimId"));
    }

    // ------------------------------------------------------------------ reserves

    private static boolean reservable(String status) {
        return "ASSIGNED".equals(status) || "INVESTIGATING".equals(status) || "ASSESSED".equals(status)
                || "APPROVED".equals(status) || "REOPENED".equals(status) || "LITIGATION".equals(status);
    }

    /**
     * Requests a reserve (the claim's total reserve becomes {@code amount}). At or below RESERVE_APPROVAL_LIMIT it is
     * approved at once, above it stays PENDING for a different user to decide. Used by claim/reserve and by the
     * reserve review job.
     */
    public static Map<String, Object> requestReserve(Ctx ctx, int claimId, BigDecimal amount, String reason)
            throws SQLException {
        Connection c = ctx.connection();
        Map<String, Object> claim = lockClaim(ctx, claimId);
        String status = (String) claim.get("statusCode");
        if (!reservable(status)) {
            throw ApiException.state("A reserve cannot be set while the claim is " + status + ".");
        }
        BigDecimal limit = coverageLimit(c, intOf(claim.get("policyId")), (String) claim.get("lossType"));
        if (limit != null && amount.compareTo(limit.multiply(TWO)) > 0) {
            throw fieldError("amount", "Must be at most " + Money.format(limit.multiply(TWO))
                    + " (twice the coverage limit)");
        }
        Integer id = Integer.valueOf(claimId);
        if (Sql.count(c, "SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ? AND STATUS_CODE = 'PENDING'", id) > 0) {
            throw ApiException.state("A reserve request is already waiting for approval on this claim.");
        }
        boolean immediate = amount.compareTo(ctx.settingDecimal("RESERVE_APPROVAL_LIMIT", RESERVE_LIMIT_DEFAULT)) <= 0;
        int reserveId = Sql.insert(c, "INSERT INTO CLAIM_RESERVE (CLAIM_ID, RESERVE_AMT, REASON_TEXT, STATUS_CODE, "
                + "REQUESTED_BY, REQUESTED_AT, DECIDED_BY, DECIDED_AT) VALUES (?,?,?,?,?,?,?,?)", id, amount,
                Audit.trunc(reason, 200), immediate ? "APPROVED" : "PENDING", ctx.username(), ctx.now(),
                immediate ? ctx.username() : null, immediate ? ctx.now() : null);
        if (immediate) {
            Sql.update(c, "UPDATE CLAIM SET TOTAL_RESERVE = ? WHERE CLAIM_ID = ?", amount, id);
        }
        ctx.audit("claim/reserve", "RESERVE", Integer.valueOf(reserveId), claim.get("claimNo") + " reserve "
                + Money.format(amount) + (immediate ? " approved" : " pending approval"));
        return pair("reserve", reserveRow(c, reserveId), "claim", claimView(c, claimId));
    }

    public static Map<String, Object> reserveDecide(Ctx ctx, int reserveId, boolean approve, String note)
            throws SQLException {
        Connection c = ctx.connection();
        Map<String, Object> reserve = reserveRow(c, reserveId);
        if (reserve == null) {
            throw ApiException.notFound("Reserve");
        }
        int claimId = intOf(reserve.get("claimId"));
        Map<String, Object> claim = lockClaim(ctx, claimId);
        reserve = reserveRow(c, reserveId);
        if (!"PENDING".equals(reserve.get("statusCode"))) {
            throw ApiException.state("This reserve was already decided (" + reserve.get("statusCode") + ").");
        }
        if (ctx.username().equals(reserve.get("requestedBy"))) {
            throw ApiException.denied("approval requires a different user");
        }
        BigDecimal amount = moneyOf(reserve.get("reserveAmt"));
        if (approve) {
            String status = (String) claim.get("statusCode");
            if (!reservable(status)) {
                throw ApiException.state("A reserve cannot be approved while the claim is " + status + ".");
            }
        }
        int n = Sql.update(c, "UPDATE CLAIM_RESERVE SET STATUS_CODE = ?, DECIDED_BY = ?, DECIDED_AT = ? "
                + "WHERE RESERVE_ID = ? AND STATUS_CODE = 'PENDING'", approve ? "APPROVED" : "REJECTED",
                ctx.username(), ctx.now(), Integer.valueOf(reserveId));
        if (n != 1) {
            throw ApiException.conflict("This reserve was decided by someone else.");
        }
        if (approve) {
            Sql.update(c, "UPDATE CLAIM SET TOTAL_RESERVE = ? WHERE CLAIM_ID = ?", amount, Integer.valueOf(claimId));
        }
        ctx.audit("claim/reserveDecide", "RESERVE", Integer.valueOf(reserveId), claim.get("claimNo") + " reserve "
                + Money.format(amount) + (approve ? " approved" : " rejected") + noteSuffix(note));
        return pair("reserve", reserveRow(c, reserveId), "claim", claimView(c, claimId));
    }

    private static String noteSuffix(String note) {
        return note == null ? "" : ": " + note;
    }

    // ------------------------------------------------------------------ payments

    private static boolean payable(String status) {
        return !"FNOL".equals(status) && !"DENIED".equals(status) && !"CLOSED".equals(status);
    }

    /**
     * The reserve and coverage checks for an indemnity payment. {@code excludeId} is the payment being approved (0
     * for a new one) so it is not counted twice.
     */
    private static void checkPaymentLimits(Connection c, Map<String, Object> claim, BigDecimal amount,
            String paymentType, int excludeId) throws SQLException {
        if (!"INDEMNITY".equals(paymentType)) {
            return;
        }
        Integer id = (Integer) claim.get("claimId");
        Integer exclude = Integer.valueOf(excludeId);
        BigDecimal pending = moneyOf(Sql.scalar(c, "SELECT SUM(PAYMENT_AMT) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? "
                + "AND STATUS_CODE = 'PENDING' AND PAYMENT_ID <> ?", id, exclude));
        BigDecimal reserve = moneyOf(claim.get("totalReserve"));
        BigDecimal committed = moneyOf(claim.get("totalPaid")).add(pending);
        if (committed.add(amount).compareTo(reserve) > 0) {
            BigDecimal room = reserve.subtract(committed);
            throw ApiException.limit("The payment of " + Money.format(amount) + " is more than the outstanding reserve of "
                    + Money.format(room.signum() < 0 ? Money.ZERO : room) + ".");
        }
        BigDecimal limit = coverageLimit(c, intOf(claim.get("policyId")), (String) claim.get("lossType"));
        String code = coverageCodeFor((String) claim.get("lossType"));
        if (limit == null) {
            throw ApiException.limit("The policy has no " + code + " coverage to pay this claim from.");
        }
        BigDecimal indemnity = moneyOf(Sql.scalar(c, "SELECT SUM(PAYMENT_AMT) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? "
                + "AND PAYMENT_TYPE = 'INDEMNITY' AND STATUS_CODE IN ('APPROVED','PENDING') AND PAYMENT_ID <> ?", id,
                exclude));
        if (indemnity.add(amount).compareTo(limit) > 0) {
            throw ApiException.limit("Indemnity payments of " + Money.format(indemnity.add(amount)) + " would pass the "
                    + code + " limit of " + Money.format(limit) + ".");
        }
    }

    public static Map<String, Object> payment(Ctx ctx, int claimId, String payeeName, String payeeType,
            String paymentType, BigDecimal amount) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> claim = lockClaim(ctx, claimId);
        String status = (String) claim.get("statusCode");
        if (!payable(status)) {
            throw ApiException.state("A payment cannot be requested while the claim is " + status + ".");
        }
        checkPaymentLimits(c, claim, amount, paymentType, 0);
        boolean immediate = amount.compareTo(ctx.settingDecimal("PAYMENT_APPROVAL_LIMIT", PAYMENT_LIMIT_DEFAULT)) <= 0;
        boolean form1099 = !"INSURED".equals(payeeType)
                && amount.compareTo(ctx.settingDecimal("FORM_1099_THRESHOLD", FORM_1099_DEFAULT)) >= 0;
        String paymentNo = ctx.nextNumber("CLAIM_PAYMENT");
        int paymentId = Sql.insert(c, "INSERT INTO CLAIM_PAYMENT (PAYMENT_NO, CLAIM_ID, PAYEE_NAME, PAYEE_TYPE, "
                + "PAYMENT_TYPE, PAYMENT_AMT, STATUS_CODE, FORM_1099_FLAG, REQUESTED_BY, REQUESTED_AT, DECIDED_BY, "
                + "DECIDED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", paymentNo, Integer.valueOf(claimId), payeeName,
                payeeType, paymentType, amount, immediate ? "APPROVED" : "PENDING", Integer.valueOf(form1099 ? 1 : 0),
                ctx.username(), ctx.now(), immediate ? ctx.username() : null, immediate ? ctx.now() : null);
        ctx.failPoint("claim.payment.afterInsert");
        if (immediate) {
            settleApproved(ctx, claim, paymentNo, amount);
        }
        ctx.audit("claim/payment", "PAYMENT", Integer.valueOf(paymentId), paymentNo + " " + paymentType + " "
                + Money.format(amount) + " on " + claim.get("claimNo") + (immediate ? " approved" : " pending approval"));
        return pair("payment", paymentRow(c, paymentId), "claim", claimView(c, claimId));
    }

    /** Totals, ledger and loss cession for a payment that is APPROVED (its row already says so). */
    private static void settleApproved(Ctx ctx, Map<String, Object> claim, String paymentNo, BigDecimal amount)
            throws Exception {
        Connection c = ctx.connection();
        Integer claimId = (Integer) claim.get("claimId");
        Sql.update(c, "UPDATE CLAIM SET TOTAL_PAID = TOTAL_PAID + ? WHERE CLAIM_ID = ?", amount, claimId);
        ctx.failPoint("claim.payment.afterTotals");
        Ledger.post(c, ctx.now(), Ledger.CLAIM_PAYMENT, (Integer) claim.get("policyId"), claimId, amount, paymentNo,
                ctx.username());
        ctx.failPoint("claim.payment.afterLedger");
        ReinsService.cedeLoss(ctx, claimId.intValue());
        ctx.failPoint("claim.payment.afterCession");
    }

    public static Map<String, Object> paymentDecide(Ctx ctx, int paymentId, boolean approve, String note)
            throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> payment = paymentRow(c, paymentId);
        if (payment == null) {
            throw ApiException.notFound("Payment");
        }
        int claimId = intOf(payment.get("claimId"));
        Map<String, Object> claim = lockClaim(ctx, claimId);
        payment = paymentRow(c, paymentId);
        if (!"PENDING".equals(payment.get("statusCode"))) {
            throw ApiException.state("This payment was already decided (" + payment.get("statusCode") + ").");
        }
        if (ctx.username().equals(payment.get("requestedBy"))) {
            throw ApiException.denied("approval requires a different user");
        }
        BigDecimal amount = moneyOf(payment.get("paymentAmt"));
        String paymentNo = (String) payment.get("paymentNo");
        if (approve) {
            String status = (String) claim.get("statusCode");
            if (!payable(status)) {
                throw ApiException.state("A payment cannot be approved while the claim is " + status + ".");
            }
            checkPaymentLimits(c, claim, amount, (String) payment.get("paymentType"), paymentId);
        }
        int n = Sql.update(c, "UPDATE CLAIM_PAYMENT SET STATUS_CODE = ?, DECIDED_BY = ?, DECIDED_AT = ? "
                + "WHERE PAYMENT_ID = ? AND STATUS_CODE = 'PENDING'", approve ? "APPROVED" : "VOIDED", ctx.username(),
                ctx.now(), Integer.valueOf(paymentId));
        if (n != 1) {
            throw ApiException.conflict("This payment was decided by someone else.");
        }
        if (approve) {
            settleApproved(ctx, claim, paymentNo, amount);
        }
        ctx.audit("claim/paymentDecide", "PAYMENT", Integer.valueOf(paymentId), paymentNo + " "
                + Money.format(amount) + (approve ? " approved" : " rejected") + noteSuffix(note));
        return pair("payment", paymentRow(c, paymentId), "claim", claimView(c, claimId));
    }

    public static Map<String, Object> paymentVoid(Ctx ctx, int paymentId, String reason) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> payment = paymentRow(c, paymentId);
        if (payment == null) {
            throw ApiException.notFound("Payment");
        }
        int claimId = intOf(payment.get("claimId"));
        Map<String, Object> claim = lockClaim(ctx, claimId);
        payment = paymentRow(c, paymentId);
        if (!"APPROVED".equals(payment.get("statusCode"))) {
            throw ApiException.state("Only an APPROVED payment can be voided; this one is "
                    + payment.get("statusCode") + ".");
        }
        BigDecimal amount = moneyOf(payment.get("paymentAmt"));
        String paymentNo = (String) payment.get("paymentNo");
        Sql.update(c, "UPDATE CLAIM_PAYMENT SET STATUS_CODE = 'VOIDED', DECIDED_BY = ?, DECIDED_AT = ? "
                + "WHERE PAYMENT_ID = ?", ctx.username(), ctx.now(), Integer.valueOf(paymentId));
        BigDecimal paid = moneyOf(claim.get("totalPaid")).subtract(amount);
        Sql.update(c, "UPDATE CLAIM SET TOTAL_PAID = ? WHERE CLAIM_ID = ?", paid.signum() < 0 ? Money.ZERO : paid,
                Integer.valueOf(claimId));
        ctx.failPoint("claim.void.afterTotals");
        Ledger.post(c, ctx.now(), Ledger.CLAIM_VOID, (Integer) claim.get("policyId"), Integer.valueOf(claimId), amount,
                paymentNo, ctx.username());
        ReinsService.cedeLoss(ctx, claimId);
        ctx.audit("claim/paymentVoid", "PAYMENT", Integer.valueOf(paymentId), paymentNo + " " + Money.format(amount)
                + " voided: " + reason);
        return pair("payment", paymentRow(c, paymentId), "claim", claimView(c, claimId));
    }

    // ------------------------------------------------------------------ claim/status

    public static Map<String, Object> status(Ctx ctx, int claimId, String toStatus, String note, int rowVersion)
            throws SQLException {
        Connection c = ctx.connection();
        Integer id = Integer.valueOf(claimId);
        Map<String, Object> claim = loadClaim(c, claimId);
        checkVersion(claim, rowVersion);
        String from = (String) claim.get("statusCode");
        if (!transitionsFrom(from).contains(toStatus)) {
            throw ApiException.state("A claim cannot move from " + from + " to " + toStatus + ".");
        }
        if ("SETTLED".equals(toStatus)) {
            long reserves = Sql.count(c, "SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ? "
                    + "AND STATUS_CODE = 'APPROVED'", id);
            long payments = Sql.count(c, "SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? "
                    + "AND STATUS_CODE = 'APPROVED'", id);
            if (reserves == 0 || payments == 0) {
                throw ApiException.state("A claim can only be settled with an approved reserve and at least one "
                        + "approved payment.");
            }
        }
        if ("CLOSED".equals(toStatus)) {
            long pending = Sql.count(c, "SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? "
                    + "AND STATUS_CODE = 'PENDING'", id)
                    + Sql.count(c, "SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ? AND STATUS_CODE = 'PENDING'",
                            id);
            if (pending > 0) {
                throw ApiException.state("The claim cannot be closed while a payment or reserve is waiting for approval.");
            }
        }
        int n;
        if ("CLOSED".equals(toStatus)) {
            n = Sql.update(c, "UPDATE CLAIM SET STATUS_CODE = ?, CLOSED_DATE = ?, CLOSE_REASON = ?, "
                    + "ROW_VERSION = ROW_VERSION + 1, UPDATED_AT = ?, UPDATED_BY = ? WHERE CLAIM_ID = ? "
                    + "AND ROW_VERSION = ?", toStatus, ctx.today(), Audit.trunc(note, 200), ctx.now(),
                    ctx.username(), id, Integer.valueOf(rowVersion));
        } else if ("REOPENED".equals(toStatus)) {
            n = Sql.update(c, "UPDATE CLAIM SET STATUS_CODE = ?, CLOSED_DATE = NULL, CLOSE_REASON = NULL, "
                    + "ROW_VERSION = ROW_VERSION + 1, UPDATED_AT = ?, UPDATED_BY = ? WHERE CLAIM_ID = ? "
                    + "AND ROW_VERSION = ?", toStatus, ctx.now(), ctx.username(), id, Integer.valueOf(rowVersion));
        } else {
            n = Sql.update(c, "UPDATE CLAIM SET STATUS_CODE = ?, ROW_VERSION = ROW_VERSION + 1, UPDATED_AT = ?, "
                    + "UPDATED_BY = ? WHERE CLAIM_ID = ? AND ROW_VERSION = ?", toStatus, ctx.now(), ctx.username(),
                    id, Integer.valueOf(rowVersion));
        }
        if (n != 1) {
            throw ApiException.conflict("This claim was changed by someone else. Reload it and try again.");
        }
        history(ctx, claimId, from, toStatus, note);
        ctx.audit("claim/status", "CLAIM", id, claim.get("claimNo") + " " + from + " to " + toStatus
                + noteSuffix(note == null ? null : Audit.trunc(note, 200)));
        return pair("claim", claimView(c, claimId), "previousStatus", from);
    }

    // ------------------------------------------------------------------ fraud

    public static Map<String, Object> fraudScore(Ctx ctx, int claimId) throws SQLException {
        FraudEngine.Result r = FraudEngine.score(ctx, claimId);
        ctx.audit("claim/fraudScore", "CLAIM", Integer.valueOf(claimId), "score " + r.score()
                + (r.siuReferred() ? " referred to SIU" : ""));
        return pair("score", r.toMap(), "claim", claimView(ctx.connection(), claimId));
    }

    public static Map<String, Object> fraudDisposition(Ctx ctx, int claimId, String disposition, String note)
            throws SQLException {
        Connection c = ctx.connection();
        Integer id = Integer.valueOf(claimId);
        Map<String, Object> claim = lockClaim(ctx, claimId);
        if (intOf(claim.get("siuFlag")) != 1) {
            throw ApiException.state("This claim is not referred to SIU.");
        }
        boolean cleared = "CLEARED".equals(disposition);
        if (cleared) {
            Sql.update(c, "UPDATE CLAIM SET SIU_FLAG = 0 WHERE CLAIM_ID = ?", id);
        } else {
            Sql.update(c, "INSERT INTO CLAIM_ACTIVITY (CLAIM_ID, ACTIVITY_TYPE, DESCRIPTION, DUE_DATE, STATUS_CODE, "
                    + "CREATED_AT, CREATED_BY, COMPLETED_AT) VALUES (?,'INSPECTION',?,NULL,'OPEN',?,?,NULL)", id,
                    Audit.trunc("SIU confirmed the fraud referral: " + note, 300), ctx.now(), ctx.username());
        }
        Sql.update(c, "UPDATE TASK SET STATUS_CODE = 'DONE', COMPLETED_AT = ? WHERE ENTITY_TYPE = 'CLAIM' "
                + "AND ENTITY_ID = ? AND TASK_KIND = 'TASK' AND STATUS_CODE = 'OPEN' AND TITLE LIKE 'SIU review%'",
                ctx.now(), id);
        ctx.audit("claim/fraudDisposition", "CLAIM", id, claim.get("claimNo") + " " + disposition + ": " + note);
        return pair("claim", claimView(c, claimId), "disposition", disposition);
    }
}
