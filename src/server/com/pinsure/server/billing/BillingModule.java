package com.pinsure.server.billing;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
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
import com.pinsure.server.policy.PolicyService;

/**
 * Billing actions. The money rules live in {@link BillingService}; this class reads and validates the request,
 * enforces the field rules and shapes the response.
 *
 * <p>Assumptions where the contract is silent: a payment date in the future is refused; a refund decision note is
 * optional; a payment plan with one installment must have a 100 percent down payment and a plan with more than one
 * installment must have less than 100 percent.
 */
public final class BillingModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("account", "BILLING_VIEW");
        a.put("invoices", "BILLING_VIEW");
        a.put("pay", "BILLING_PAY");
        a.put("returnPayment", "BILLING_PAY");
        a.put("refundRequest", "BILLING_REFUND");
        a.put("refundDecide", "BILLING_APPROVE");
        a.put("refundIssue", "BILLING_REFUND");
        a.put("refunds", "BILLING_VIEW");
        a.put("planSave", "BILLING_APPROVE");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final BigDecimal MONEY_MIN = new BigDecimal("0.01");
    private static final BigDecimal MONEY_MAX = new BigDecimal("9999999.99");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    public String name() {
        return "billing";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("account".equals(action)) {
            Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
            p.check();
            return BillingService.account(ctx, id.intValue());
        }
        if ("invoices".equals(action)) {
            return invoices(ctx, p);
        }
        if ("pay".equals(action)) {
            return pay(ctx, p);
        }
        if ("returnPayment".equals(action)) {
            Integer id = p.integer("paymentId", true, 1, Integer.MAX_VALUE);
            String reason = p.str("reason", true, 100);
            p.check();
            return BillingService.returnPayment(ctx, id.intValue(), reason);
        }
        if ("refundRequest".equals(action)) {
            Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
            BigDecimal amount = p.money("amount", true, MONEY_MIN, MONEY_MAX);
            String reason = p.str("reason", true, 200);
            p.check();
            return wrap("refund", BillingService.requestRefund(ctx, id.intValue(), amount, reason));
        }
        if ("refundDecide".equals(action)) {
            Integer id = p.integer("refundId", true, 1, Integer.MAX_VALUE);
            if (!p.has("approve")) {
                p.error("approve", "Required");
            }
            String note = p.str("note", false, 200);
            p.check();
            return wrap("refund", BillingService.decideRefund(ctx, id.intValue(), p.bool("approve"), note));
        }
        if ("refundIssue".equals(action)) {
            Integer id = p.integer("refundId", true, 1, Integer.MAX_VALUE);
            p.check();
            return wrap("refund", BillingService.issueRefund(ctx, id.intValue()));
        }
        if ("refunds".equals(action)) {
            return refunds(ctx, p);
        }
        if ("planSave".equals(action)) {
            return planSave(ctx, p);
        }
        throw ApiException.notFound("Operation billing/" + action);
    }

    private static Map<String, Object> wrap(String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put(key, value);
        return out;
    }

    private Map<String, Object> invoices(Ctx ctx, Params p) throws Exception {
        String status = p.oneOf("status", false, "OPEN", "PARTIAL", "PAID", "VOID");
        boolean overdueOnly = p.bool("overdueOnly");
        String policyNo = p.str("policyNo", false, 20);
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder("SELECT I.INVOICE_ID, I.INVOICE_NO, I.POLICY_ID, P.POLICY_NO, "
                + "C.FIRST_NAME || ' ' || C.LAST_NAME AS CUSTOMER_NAME, I.INSTALLMENT_NO, I.DUE_DATE, I.AMOUNT_DUE, "
                + "I.AMOUNT_PAID, I.LATE_FEE_AMT, I.STATUS_CODE, I.ISSUED_AT FROM INVOICE I "
                + "JOIN POLICY P ON P.POLICY_ID = I.POLICY_ID JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID "
                + "WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (status != null) {
            sql.append(" AND I.STATUS_CODE = ?");
            args.add(status);
        }
        if (overdueOnly) {
            sql.append(" AND I.STATUS_CODE IN ('OPEN','PARTIAL') AND I.DUE_DATE < ?");
            args.add(ctx.today());
        }
        if (policyNo != null) {
            sql.append(" AND UPPER(P.POLICY_NO) LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(policyNo));
        }
        sql.append(" ORDER BY I.DUE_DATE, I.INVOICE_ID");
        return PolicyService.listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    private Map<String, Object> pay(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        BigDecimal amount = p.money("amount", true, MONEY_MIN, MONEY_MAX);
        String method = p.oneOf("methodCode", true, "CHECK", "CARD", "ACH", "CASH");
        java.sql.Date date = p.date("paymentDate", true);
        if (date != null && date.after(ctx.today())) {
            p.error("paymentDate", "The payment date cannot be in the future");
        }
        p.check();
        return BillingService.recordPayment(ctx, id.intValue(), amount, method, date);
    }

    private Map<String, Object> refunds(Ctx ctx, Params p) throws Exception {
        String status = p.oneOf("status", false, "PENDING", "APPROVED", "REJECTED", "ISSUED");
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder("SELECT R.REFUND_ID, R.REFUND_NO, R.POLICY_ID, P.POLICY_NO, R.AMOUNT, "
                + "R.REASON_TEXT, R.STATUS_CODE, R.REQUESTED_BY, R.REQUESTED_AT, R.DECIDED_BY, R.DECIDED_AT, R.ISSUED_AT "
                + "FROM REFUND R JOIN POLICY P ON P.POLICY_ID = R.POLICY_ID");
        List<Object> args = new ArrayList<Object>();
        if (status != null) {
            sql.append(" WHERE R.STATUS_CODE = ?");
            args.add(status);
        }
        sql.append(" ORDER BY R.REFUND_ID DESC");
        return PolicyService.listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    private Map<String, Object> planSave(Ctx ctx, Params p) throws Exception {
        String code = p.str("planCode", true, 10);
        String name = p.str("planName", true, 60);
        Integer installments = p.integer("installments", true, 1, 12);
        BigDecimal pct = p.money("downPaymentPct", true, BigDecimal.ZERO, HUNDRED);
        BigDecimal lateFee = p.money("lateFeeAmt", true, BigDecimal.ZERO, new BigDecimal("1000.00"));
        boolean active = !p.has("activeFlag") || p.bool("activeFlag");
        if (code != null && !code.matches("[A-Z0-9_]+")) {
            p.error("planCode", "Use capital letters, digits and underscore only");
        }
        if (installments != null && pct != null) {
            if (installments.intValue() == 1 && pct.compareTo(HUNDRED) != 0) {
                p.error("downPaymentPct", "A one-installment plan needs a 100 percent down payment");
            }
            if (installments.intValue() > 1 && pct.compareTo(HUNDRED) >= 0) {
                p.error("downPaymentPct", "Must be less than 100 when there is more than one installment");
            }
        }
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> old = Sql.one(c, "SELECT * FROM PAYMENT_PLAN WHERE PLAN_CODE = ?", code);
        Integer flag = Integer.valueOf(active ? 1 : 0);
        String detail;
        if (old == null) {
            Sql.update(c, "INSERT INTO PAYMENT_PLAN (PLAN_CODE, PLAN_NAME, INSTALLMENTS, DOWN_PAYMENT_PCT, LATE_FEE_AMT, "
                    + "ACTIVE_FLAG) VALUES (?,?,?,?,?,?)", code, name, installments, pct, lateFee, flag);
            detail = "new plan " + installments + " installments, down " + pct.toPlainString() + "%, late fee "
                    + Money.format(lateFee);
        } else {
            Sql.update(c, "UPDATE PAYMENT_PLAN SET PLAN_NAME = ?, INSTALLMENTS = ?, DOWN_PAYMENT_PCT = ?, LATE_FEE_AMT = ?, "
                    + "ACTIVE_FLAG = ? WHERE PLAN_CODE = ?", name, installments, pct, lateFee, flag, code);
            detail = "plan changed to " + installments + " installments, down " + pct.toPlainString() + "%, late fee "
                    + Money.format(lateFee) + ", active " + flag;
        }
        ctx.audit("billing/planSave", "PAYMENT_PLAN", code, detail);
        return Sql.one(c, "SELECT * FROM PAYMENT_PLAN WHERE PLAN_CODE = ?", code);
    }
}
