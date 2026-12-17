package com.pinsure.server.claim;

import java.math.BigDecimal;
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

/**
 * Claim actions. The rules live in {@link ClaimService}; this class reads and validates the request and shapes the
 * list responses. The dispatcher has already checked the permission named in {@link #actions()}; the finer rules
 * (approval limits, separation of duties, status transitions, ROW_VERSION) are enforced in the service.
 *
 * <p>Assumptions where the contract is silent: the status note is required only for DENIED and CLOSED; a loss date in
 * the future is refused with a field message; the fraud queue lists every claim (highest score first) unless
 * {@code onlySiu} is set; my queue lists claims assigned to the caller that are not CLOSED, DENIED or SETTLED.</p>
 */
public final class ClaimModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("search", "CLAIM_VIEW");
        a.put("get", "CLAIM_VIEW");
        a.put("myQueue", "CLAIM_VIEW");
        a.put("fnol", "CLAIM_EDIT");
        a.put("assign", "CLAIM_ASSIGN");
        a.put("activityAdd", "CLAIM_EDIT");
        a.put("activityDone", "CLAIM_EDIT");
        a.put("reserve", "CLAIM_RESERVE");
        a.put("reserveDecide", "CLAIM_APPROVE");
        a.put("payment", "CLAIM_PAY");
        a.put("paymentDecide", "CLAIM_APPROVE");
        a.put("paymentVoid", "CLAIM_APPROVE");
        a.put("status", "CLAIM_EDIT");
        a.put("fraudScore", "CLAIM_FRAUD");
        a.put("fraudQueue", "CLAIM_FRAUD");
        a.put("fraudDisposition", "CLAIM_FRAUD");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal MONEY_MIN = new BigDecimal("0.01");
    private static final BigDecimal MONEY_MAX = new BigDecimal("99999999.99");

    private static final String CLAIM_LIST = "SELECT CL.CLAIM_ID, CL.CLAIM_NO, P.POLICY_NO, "
            + "CU.FIRST_NAME || ' ' || CU.LAST_NAME AS CUSTOMER_NAME, CL.STATUS_CODE AS STATUS, CL.STATUS_CODE, "
            + "CL.LOSS_TYPE, CL.LOSS_DATE, CL.ASSIGNED_TO, CL.COMPLEXITY, CL.TOTAL_RESERVE, CL.TOTAL_PAID, "
            + "CL.FRAUD_SCORE, CL.SIU_FLAG FROM CLAIM CL JOIN POLICY P ON P.POLICY_ID = CL.POLICY_ID "
            + "JOIN CUSTOMER CU ON CU.CUSTOMER_ID = P.CUSTOMER_ID WHERE 1 = 1";

    public String name() {
        return "claim";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("search".equals(action)) {
            return search(ctx, p);
        }
        if ("get".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            p.check();
            return ClaimService.get(ctx, id.intValue());
        }
        if ("myQueue".equals(action)) {
            return myQueue(ctx, p);
        }
        if ("fnol".equals(action)) {
            return fnol(ctx, p);
        }
        if ("assign".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            String to = p.str("assignedTo", true, 30);
            Integer version = p.integer("rowVersion", true, 1, Integer.MAX_VALUE);
            p.check();
            return ClaimService.assign(ctx, id.intValue(), to, version.intValue());
        }
        if ("activityAdd".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            String type = p.oneOf("activityType", true, ClaimService.ACTIVITY_TYPES);
            String description = p.str("description", true, 300);
            java.sql.Date due = p.date("dueDate", false);
            p.check();
            return ClaimService.activityAdd(ctx, id.intValue(), type, description, due);
        }
        if ("activityDone".equals(action)) {
            Integer id = p.integer("activityId", true, 1, Integer.MAX_VALUE);
            p.check();
            return ClaimService.activityDone(ctx, id.intValue());
        }
        if ("reserve".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            BigDecimal amount = p.money("amount", true, ZERO, MONEY_MAX);
            String reason = p.str("reason", true, 200);
            p.check();
            return ClaimService.requestReserve(ctx, id.intValue(), amount, reason);
        }
        if ("reserveDecide".equals(action)) {
            Integer id = p.integer("reserveId", true, 1, Integer.MAX_VALUE);
            if (!p.has("approve")) {
                p.error("approve", "Required");
            }
            String note = p.str("note", false, 200);
            p.check();
            return ClaimService.reserveDecide(ctx, id.intValue(), p.bool("approve"), note);
        }
        if ("payment".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            String payee = p.str("payeeName", true, 80);
            String payeeType = p.oneOf("payeeType", true, ClaimService.PAYEE_TYPES);
            String paymentType = p.oneOf("paymentType", true, ClaimService.PAYMENT_TYPES);
            BigDecimal amount = p.money("amount", true, MONEY_MIN, MONEY_MAX);
            p.check();
            return ClaimService.payment(ctx, id.intValue(), payee, payeeType, paymentType, amount);
        }
        if ("paymentDecide".equals(action)) {
            Integer id = p.integer("paymentId", true, 1, Integer.MAX_VALUE);
            if (!p.has("approve")) {
                p.error("approve", "Required");
            }
            String note = p.str("note", false, 200);
            p.check();
            return ClaimService.paymentDecide(ctx, id.intValue(), p.bool("approve"), note);
        }
        if ("paymentVoid".equals(action)) {
            Integer id = p.integer("paymentId", true, 1, Integer.MAX_VALUE);
            String reason = p.str("reason", true, 200);
            p.check();
            return ClaimService.paymentVoid(ctx, id.intValue(), reason);
        }
        if ("status".equals(action)) {
            return status(ctx, p);
        }
        if ("fraudScore".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            p.check();
            return ClaimService.fraudScore(ctx, id.intValue());
        }
        if ("fraudQueue".equals(action)) {
            return fraudQueue(ctx, p);
        }
        if ("fraudDisposition".equals(action)) {
            Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
            String disposition = p.oneOf("disposition", true, "CLEARED", "CONFIRMED");
            String note = p.str("note", true, 250);
            p.check();
            return ClaimService.fraudDisposition(ctx, id.intValue(), disposition, note);
        }
        throw ApiException.notFound("Operation claim/" + action);
    }

    private Map<String, Object> fnol(Ctx ctx, Params p) throws Exception {
        Integer policyId = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        java.sql.Date lossDate = p.date("lossDate", true);
        String lossType = p.oneOf("lossType", true, ClaimService.LOSS_TYPES);
        String description = p.str("lossDescription", true, 500);
        BigDecimal estimate = p.money("lossEstimate", true, ZERO, MONEY_MAX);
        boolean police = p.bool("policeReportFlag");
        if (lossDate != null && lossDate.after(ctx.today())) {
            p.error("lossDate", "Must not be in the future");
        }
        p.check();
        return ClaimService.fnol(ctx, policyId.intValue(), lossDate, lossType, description, estimate, police);
    }

    private Map<String, Object> status(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("claimId", true, 1, Integer.MAX_VALUE);
        String to = p.oneOf("toStatus", true, ClaimService.STATUSES);
        String note = p.str("note", false, 250);
        Integer version = p.integer("rowVersion", true, 1, Integer.MAX_VALUE);
        if (note == null && ("DENIED".equals(to) || "CLOSED".equals(to))) {
            p.error("note", "Required when the new status is DENIED or CLOSED");
        }
        p.check();
        return ClaimService.status(ctx, id.intValue(), to, note, version.intValue());
    }

    private Map<String, Object> search(Ctx ctx, Params p) throws Exception {
        String claimNo = p.str("claimNo", false, 20);
        String policyNo = p.str("policyNo", false, 20);
        String status = p.oneOf("status", false, ClaimService.STATUSES);
        String assignedTo = p.str("assignedTo", false, 30);
        String lossType = p.oneOf("lossType", false, ClaimService.LOSS_TYPES);
        java.sql.Date from = p.date("fromDate", false);
        java.sql.Date to = p.date("toDate", false);
        if (from != null && to != null && to.before(from)) {
            p.error("toDate", "Must not be before the from date");
        }
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder(CLAIM_LIST);
        List<Object> args = new ArrayList<Object>();
        if (claimNo != null) {
            sql.append(" AND UPPER(CL.CLAIM_NO) LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(claimNo));
        }
        if (policyNo != null) {
            sql.append(" AND UPPER(P.POLICY_NO) LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(policyNo));
        }
        if (status != null) {
            sql.append(" AND CL.STATUS_CODE = ?");
            args.add(status);
        }
        if (assignedTo != null) {
            sql.append(" AND UPPER(CL.ASSIGNED_TO) LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(assignedTo));
        }
        if (lossType != null) {
            sql.append(" AND CL.LOSS_TYPE = ?");
            args.add(lossType);
        }
        if (from != null) {
            sql.append(" AND CL.LOSS_DATE >= ?");
            args.add(from);
        }
        if (to != null) {
            sql.append(" AND CL.LOSS_DATE <= ?");
            args.add(to);
        }
        sql.append(" ORDER BY CL.CLAIM_ID DESC");
        return ClaimService.listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    private Map<String, Object> myQueue(Ctx ctx, Params p) throws Exception {
        int limit = p.limit(ctx.env().config());
        p.check();
        List<Object> args = new ArrayList<Object>();
        args.add(ctx.username());
        String sql = CLAIM_LIST + " AND CL.ASSIGNED_TO = ? AND " + ClaimService.OPEN_CLAIMS
                + " ORDER BY CL.CLAIM_ID";
        return ClaimService.listResponse(ctx.connection(), sql, limit, args);
    }

    private Map<String, Object> fraudQueue(Ctx ctx, Params p) throws Exception {
        boolean onlySiu = p.bool("onlySiu");
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder(CLAIM_LIST);
        if (onlySiu) {
            sql.append(" AND CL.SIU_FLAG = 1");
        }
        sql.append(" ORDER BY CL.FRAUD_SCORE DESC, CL.CLAIM_ID");
        return ClaimService.listResponse(ctx.connection(), sql.toString(), limit, new ArrayList<Object>());
    }
}
