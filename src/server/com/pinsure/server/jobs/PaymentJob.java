package com.pinsure.server.jobs;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.Work;
import com.pinsure.server.billing.BillingService;

/**
 * PAYMENT: an open invoice past due by more than INVOICE_GRACE_DAYS gets the plan's late fee once (ledger LATE_FEE).
 * One past due by more than NONPAY_NOTICE_DAYS also gets a NONPAY correspondence and a task, once.
 *
 * <p>The item is the invoice id. Both steps are re-checked under the policy lock, so a second run finds nothing to do.
 * The correspondence row (template NONPAY, entity INVOICE, entity id = invoice id) is what marks the notice as sent.
 * The task goes to the first BILLING user; if there is none, to the agent's user or the first underwriter.
 */
public final class PaymentJob implements Job {
    static final String TEMPLATE = "NONPAY";
    static final String ENTITY = "INVOICE";

    public String name() {
        return "PAYMENT";
    }

    public String description() {
        return "Applies late fees and issues non-payment notices on overdue invoices";
    }

    public List<Object> select(Ctx ctx) throws Exception {
        Connection c = ctx.connection();
        List<Map<String, Object>> rows = Sql.list(c, "SELECT I.INVOICE_ID, I.DUE_DATE, I.AMOUNT_DUE, I.AMOUNT_PAID, "
                + "I.LATE_FEE_AMT, PP.LATE_FEE_AMT AS PLAN_FEE FROM INVOICE I JOIN POLICY P ON P.POLICY_ID = I.POLICY_ID "
                + "JOIN PAYMENT_PLAN PP ON PP.PLAN_CODE = P.PAYMENT_PLAN_CODE WHERE I.STATUS_CODE IN ('OPEN','PARTIAL') "
                + "AND I.DUE_DATE < ? ORDER BY I.DUE_DATE, I.INVOICE_ID", ctx.today());
        int grace = ctx.settingInt("INVOICE_GRACE_DAYS", 10);
        int notice = ctx.settingInt("NONPAY_NOTICE_DAYS", 30);
        List<Object> out = new ArrayList<Object>();
        for (Map<String, Object> r : rows) {
            int days = Dates.daysBetween((java.sql.Date) r.get("dueDate"), ctx.today());
            BigDecimal fee = (BigDecimal) r.get("lateFeeAmt");
            BigDecimal planFee = (BigDecimal) r.get("planFee");
            boolean needsFee = days > grace && fee.signum() == 0 && planFee.signum() > 0;
            Integer id = (Integer) r.get("invoiceId");
            boolean needsNotice = days > notice && !noticeSent(c, id.intValue());
            if (needsFee || needsNotice) {
                out.add(id);
            }
        }
        return out;
    }

    public void process(Ctx ctx, Object item) throws Exception {
        int invoiceId = ((Number) item).intValue();
        Connection c = ctx.connection();
        BillingService.applyLateFee(ctx, invoiceId);
        // applyLateFee holds the policy lock; read the invoice again for the notice decision.
        Map<String, Object> inv = Sql.one(c, "SELECT I.INVOICE_NO, I.POLICY_ID, I.DUE_DATE, I.AMOUNT_DUE, I.AMOUNT_PAID, "
                + "I.LATE_FEE_AMT, I.STATUS_CODE, P.POLICY_NO, P.AGENT_ID, CU.FIRST_NAME || ' ' || CU.LAST_NAME AS CUSTOMER_NAME "
                + "FROM INVOICE I JOIN POLICY P ON P.POLICY_ID = I.POLICY_ID JOIN CUSTOMER CU ON CU.CUSTOMER_ID = P.CUSTOMER_ID "
                + "WHERE I.INVOICE_ID = ?", Integer.valueOf(invoiceId));
        if (inv == null) {
            return;
        }
        String status = (String) inv.get("statusCode");
        BigDecimal balance = ((BigDecimal) inv.get("amountDue")).add((BigDecimal) inv.get("lateFeeAmt"))
                .subtract((BigDecimal) inv.get("amountPaid"));
        java.sql.Date due = (java.sql.Date) inv.get("dueDate");
        int days = Dates.daysBetween(due, ctx.today());
        if (!("OPEN".equals(status) || "PARTIAL".equals(status)) || balance.signum() <= 0
                || days <= ctx.settingInt("NONPAY_NOTICE_DAYS", 30) || noticeSent(c, invoiceId)) {
            return;
        }
        Map<String, Object> template = Sql.one(c, "SELECT SUBJECT_TEXT, BODY_TEXT FROM DOC_TEMPLATE WHERE TEMPLATE_CODE = ?",
                TEMPLATE);
        if (template == null) {
            throw new IllegalStateException("Document template " + TEMPLATE + " is missing");
        }
        String customer = (String) inv.get("customerName");
        String subject = Audit.trunc(merge((String) template.get("subjectText"), inv, balance, ctx), 120);
        String body = merge((String) template.get("bodyText"), inv, balance, ctx);
        Sql.update(c, "INSERT INTO CORRESPONDENCE (TEMPLATE_CODE, ENTITY_TYPE, ENTITY_ID, RECIPIENT_NAME, SUBJECT_TEXT, "
                + "BODY_TEXT, STATUS_CODE, CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,'GENERATED',?,?)", TEMPLATE, ENTITY,
                Integer.valueOf(invoiceId), Audit.trunc(customer, 100), subject, Audit.trunc(body, 3000), ctx.now(),
                ctx.username());
        String assignee = Work.firstUserWithRole(ctx, "BILLING");
        if (assignee == null) {
            assignee = RenewalJob.assigneeFor(ctx, ((Number) inv.get("agentId")).intValue());
        }
        if (assignee != null) {
            Work.createTask(ctx, "TASK", "Non-payment: " + inv.get("policyNo"), "Invoice " + inv.get("invoiceNo") + " is "
                    + days + " days past due, " + Money.format(balance) + " outstanding. A notice was generated.", "POLICY",
                    (Integer) inv.get("policyId"), assignee, Dates.addDays(ctx.today(), 3), "HIGH");
        }
        ctx.audit("job/nonpay", "INVOICE", Integer.valueOf(invoiceId), "notice for " + inv.get("policyNo") + ", " + days
                + " days past due, " + Money.format(balance) + (assignee == null ? ", no task assignee" : ", task for " + assignee));
    }

    private static boolean noticeSent(Connection c, int invoiceId) throws Exception {
        return Sql.count(c, "SELECT COUNT(*) FROM CORRESPONDENCE WHERE TEMPLATE_CODE = ? AND ENTITY_TYPE = ? AND ENTITY_ID = ?",
                TEMPLATE, ENTITY, Integer.valueOf(invoiceId)) > 0;
    }

    /** Fills the template's merge fields: customerName, policyNo, amountDue, dueDate, today. */
    static String merge(String text, Map<String, Object> inv, BigDecimal balance, Ctx ctx) {
        String out = text;
        out = out.replace("{{customerName}}", String.valueOf(inv.get("customerName")));
        out = out.replace("{{policyNo}}", String.valueOf(inv.get("policyNo")));
        out = out.replace("{{amountDue}}", Money.format(balance));
        out = out.replace("{{dueDate}}", Dates.format((java.sql.Date) inv.get("dueDate")));
        out = out.replace("{{today}}", Dates.format(ctx.today()));
        return out;
    }
}
