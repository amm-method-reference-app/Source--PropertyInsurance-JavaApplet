package com.pinsure.server.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Ledger;
import com.pinsure.server.Sql;
import com.pinsure.server.policy.PolicyService;

/**
 * Premium money movements: the invoice schedule, payments and their returns, refunds, late fees, premium
 * adjustments and the cancellation settlement. Every public method that changes money first locks the policy row
 * (ROW_VERSION + 1), then reads, then writes, and writes its own audit row. Nothing here commits; the dispatcher or
 * the job runner does.
 *
 * <p>Invoice amounts: a line is owed as AMOUNT_DUE + LATE_FEE_AMT. The balance of a policy is the owed amount of its
 * non-void invoices minus the amount paid on them (negative means credit). Cash held by the policy is the sum of
 * AMOUNT_PAID over all invoices, voided ones included. An issued refund takes its cash back off AMOUNT_PAID, so cash
 * held and balance stay consistent; refunds not yet issued are reserved against cash held.
 */
public final class BillingService {
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal ONE = BigDecimal.ONE;

    private BillingService() {
    }

    // ------------------------------------------------------------------ read models

    /** Account summary for one policy: invoices, payments, refunds, billed, paid, balance, nextDue. */
    public static Map<String, Object> account(Ctx ctx, int policyId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = Sql.one(c, "SELECT POLICY_ID, POLICY_NO, STATUS_CODE, TOTAL_PREMIUM, EFFECTIVE_DATE, "
                + "EXPIRATION_DATE, PAYMENT_PLAN_CODE FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        if (pol == null) {
            throw ApiException.notFound("Policy");
        }
        List<Map<String, Object>> invoices = Sql.list(c, "SELECT INVOICE_ID, INVOICE_NO, INSTALLMENT_NO, DUE_DATE, "
                + "AMOUNT_DUE, AMOUNT_PAID, LATE_FEE_AMT, STATUS_CODE, ISSUED_AT FROM INVOICE WHERE POLICY_ID = ? "
                + "ORDER BY INSTALLMENT_NO", Integer.valueOf(policyId));
        List<Map<String, Object>> payments = Sql.list(c, "SELECT PAYMENT_ID, PAYMENT_REF, PAYMENT_DATE, AMOUNT, "
                + "METHOD_CODE, STATUS_CODE, RETURN_REASON, RECORDED_BY, RECORDED_AT FROM PREMIUM_PAYMENT "
                + "WHERE POLICY_ID = ? ORDER BY PAYMENT_ID", Integer.valueOf(policyId));
        List<Map<String, Object>> refunds = Sql.list(c, "SELECT REFUND_ID, REFUND_NO, AMOUNT, REASON_TEXT, STATUS_CODE, "
                + "REQUESTED_BY, REQUESTED_AT, DECIDED_BY, DECIDED_AT, ISSUED_AT FROM REFUND WHERE POLICY_ID = ? "
                + "ORDER BY REFUND_ID", Integer.valueOf(policyId));
        BigDecimal billed = Money.ZERO;
        BigDecimal paid = Money.ZERO;
        java.sql.Date nextDue = null;
        for (Map<String, Object> inv : invoices) {
            String st = (String) inv.get("statusCode");
            if ("VOID".equals(st)) {
                continue;
            }
            billed = billed.add(money(inv.get("amountDue"))).add(money(inv.get("lateFeeAmt")));
            paid = paid.add(money(inv.get("amountPaid")));
            if ("OPEN".equals(st) || "PARTIAL".equals(st)) {
                java.sql.Date due = (java.sql.Date) inv.get("dueDate");
                if (nextDue == null || due.before(nextDue)) {
                    nextDue = due;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("policy", pol);
        out.put("invoices", invoices);
        out.put("payments", payments);
        out.put("refunds", refunds);
        out.put("billed", Money.round(billed));
        out.put("paid", Money.round(paid));
        out.put("balance", Money.round(billed.subtract(paid)));
        out.put("nextDue", nextDue);
        return out;
    }

    /** Open invoices (OPEN or PARTIAL) whose due date is before today, oldest first, with balance and days past due. */
    public static List<Map<String, Object>> overdueInvoices(Ctx ctx) throws Exception {
        List<Map<String, Object>> rows = Sql.list(ctx.connection(), "SELECT I.INVOICE_ID, I.INVOICE_NO, I.POLICY_ID, "
                + "P.POLICY_NO, I.INSTALLMENT_NO, I.DUE_DATE, I.AMOUNT_DUE, I.AMOUNT_PAID, I.LATE_FEE_AMT, I.STATUS_CODE "
                + "FROM INVOICE I JOIN POLICY P ON P.POLICY_ID = I.POLICY_ID "
                + "WHERE I.STATUS_CODE IN ('OPEN','PARTIAL') AND I.DUE_DATE < ? ORDER BY I.DUE_DATE, I.INVOICE_ID",
                ctx.today());
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> r : rows) {
            BigDecimal balance = outstanding(r);
            if (balance.signum() <= 0) {
                continue;
            }
            r.put("balance", balance);
            r.put("daysPastDue", Integer.valueOf(Dates.daysBetween((java.sql.Date) r.get("dueDate"), ctx.today())));
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------ invoice schedule

    /**
     * Creates the invoice schedule for a policy at bind. Installment 1 is the down payment (total x downPaymentPct,
     * rounded to 2 decimals) due on the effective date. The rest is split evenly over the other installments, and the
     * last one absorbs the rounding. Installment i (1-based) is due round((i-1) x termMonths / installments) months
     * after the effective date.
     */
    public static void generateInvoices(Ctx ctx, int policyId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = Sql.one(c, "SELECT POLICY_NO, TOTAL_PREMIUM, EFFECTIVE_DATE, TERM_MONTHS, "
                + "PAYMENT_PLAN_CODE FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        if (pol == null) {
            throw ApiException.notFound("Policy");
        }
        Map<String, Object> plan = Sql.one(c, "SELECT INSTALLMENTS, DOWN_PAYMENT_PCT FROM PAYMENT_PLAN WHERE PLAN_CODE = ?",
                pol.get("paymentPlanCode"));
        if (plan == null) {
            throw ApiException.notFound("Payment plan");
        }
        int n = ((Number) plan.get("installments")).intValue();
        int term = ((Number) pol.get("termMonths")).intValue();
        java.sql.Date effective = (java.sql.Date) pol.get("effectiveDate");
        BigDecimal total = money(pol.get("totalPremium"));
        BigDecimal down = total.multiply((BigDecimal) plan.get("downPaymentPct")).divide(HUNDRED, 2, RoundingMode.HALF_UP);

        BigDecimal[] amounts = new BigDecimal[n];
        if (n == 1) {
            amounts[0] = total;
        } else {
            amounts[0] = down;
            BigDecimal remainder = total.subtract(down);
            int others = n - 1;
            BigDecimal per = remainder.divide(BigDecimal.valueOf(others), 2, RoundingMode.HALF_UP);
            for (int i = 1; i < n - 1; i++) {
                amounts[i] = per;
            }
            amounts[n - 1] = remainder.subtract(per.multiply(BigDecimal.valueOf(n - 2)));
        }

        for (int i = 0; i < n; i++) {
            int months = (int) ((((long) i) * term * 2 + n) / (2L * n));
            java.sql.Date due = Dates.addMonths(effective, months);
            // A plan with no down payment makes a zero first installment; it owes nothing, so it starts PAID.
            String status = amounts[i].signum() == 0 ? "PAID" : "OPEN";
            Sql.update(c, "INSERT INTO INVOICE (INVOICE_NO, POLICY_ID, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, "
                    + "LATE_FEE_AMT, STATUS_CODE, ISSUED_AT) VALUES (?,?,?,?,?,0,0,?,?)",
                    ctx.nextNumber("INVOICE"), Integer.valueOf(policyId), Integer.valueOf(i + 1), due, amounts[i],
                    status, ctx.now());
        }
        ctx.audit("billing/schedule", "POLICY", Integer.valueOf(policyId), n + " installments");
    }

    /** New-business or renewal commission at the scheduled rate; basis is the base premium. */
    public static void recordCommission(Ctx ctx, int policyId, String txnType) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = Sql.one(c, "SELECT AGENT_ID, POLICY_TYPE, BASE_PREMIUM FROM POLICY WHERE POLICY_ID = ?",
                Integer.valueOf(policyId));
        if (pol == null) {
            throw ApiException.notFound("Policy");
        }
        Object rate = Sql.scalar(c, "SELECT RATE_PCT FROM COMMISSION_SCHEDULE WHERE POLICY_TYPE = ? AND TXN_TYPE = ?",
                pol.get("policyType"), txnType);
        if (rate == null) {
            throw ApiException.validation("No commission is scheduled for this policy type and transaction.");
        }
        BigDecimal basis = money(pol.get("basePremium"));
        BigDecimal amount = basis.multiply((BigDecimal) rate).setScale(2, RoundingMode.HALF_UP);
        Sql.update(c, "INSERT INTO COMMISSION_TXN (AGENT_ID, POLICY_ID, TXN_TYPE, BASIS_AMT, COMMISSION_AMT, CREATED_AT) "
                + "VALUES (?,?,?,?,?,?)", pol.get("agentId"), Integer.valueOf(policyId), txnType, basis, amount,
                ctx.now());
        ctx.audit("comm/record", "POLICY", Integer.valueOf(policyId), txnType + " commission " + Money.format(amount));
    }

    // ------------------------------------------------------------------ payments

    /** Applies a payment to the oldest open invoices first. A payment above the open balance is refused (E_LIMIT). */
    public static Map<String, Object> recordPayment(Ctx ctx, int policyId, BigDecimal amount, String method,
            java.sql.Date paymentDate) throws Exception {
        Connection c = ctx.connection();
        PolicyService.lock(ctx, policyId);
        List<Map<String, Object>> open = openInvoices(c, policyId);
        BigDecimal balance = Money.ZERO;
        for (Map<String, Object> inv : open) {
            balance = balance.add(outstanding(inv));
        }
        if (amount.compareTo(balance) > 0) {
            throw ApiException.limit("The payment of " + Money.format(amount) + " is more than the open balance of "
                    + Money.format(balance) + ".");
        }
        String ref = ctx.nextNumber("PREMIUM_PAYMENT");
        int paymentId = Sql.insert(c, "INSERT INTO PREMIUM_PAYMENT (PAYMENT_REF, POLICY_ID, PAYMENT_DATE, AMOUNT, "
                + "METHOD_CODE, STATUS_CODE, RECORDED_BY, RECORDED_AT) VALUES (?,?,?,?,?,'POSTED',?,?)", ref,
                Integer.valueOf(policyId), paymentDate, amount, method, ctx.username(), ctx.now());
        List<Object> allocations = new ArrayList<Object>();
        BigDecimal remaining = amount;
        for (Map<String, Object> inv : open) {
            if (remaining.signum() <= 0) {
                break;
            }
            BigDecimal due = outstanding(inv);
            if (due.signum() <= 0) {
                continue;
            }
            BigDecimal take = due.min(remaining);
            BigDecimal paidNow = money(inv.get("amountPaid")).add(take);
            String status = statusFor(paidNow, owed(inv));
            Integer invId = (Integer) inv.get("invoiceId");
            Sql.update(c, "UPDATE INVOICE SET AMOUNT_PAID = ?, STATUS_CODE = ? WHERE INVOICE_ID = ?", paidNow, status,
                    invId);
            Sql.update(c, "INSERT INTO PAYMENT_ALLOCATION (PAYMENT_ID, INVOICE_ID, AMOUNT) VALUES (?,?,?)",
                    Integer.valueOf(paymentId), invId, take);
            Map<String, Object> a = new LinkedHashMap<String, Object>();
            a.put("invoiceId", invId);
            a.put("invoiceNo", inv.get("invoiceNo"));
            a.put("amount", take);
            a.put("statusCode", status);
            allocations.add(a);
            remaining = remaining.subtract(take);
        }
        ctx.failPoint("billing.pay.afterAllocate");
        Ledger.post(c, ctx.now(), Ledger.PAYMENT, Integer.valueOf(policyId), null, amount, ref, ctx.username());
        ctx.audit("billing/pay", "POLICY", Integer.valueOf(policyId), "payment " + ref + " " + Money.format(amount));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("payment", paymentRow(c, paymentId));
        out.put("allocations", allocations);
        out.put("account", account(ctx, policyId));
        return out;
    }

    /** Reverses a posted payment: allocations are removed, invoices reopen, the NSF fee is added to the first one. */
    public static Map<String, Object> returnPayment(Ctx ctx, int paymentId, String reason) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> head = paymentRow(c, paymentId);
        if (head == null) {
            throw ApiException.notFound("Payment");
        }
        int policyId = ((Number) head.get("policyId")).intValue();
        PolicyService.lock(ctx, policyId);
        Map<String, Object> pay = paymentRow(c, paymentId);
        if (!"POSTED".equals(pay.get("statusCode"))) {
            throw ApiException.state("This payment has already been returned.");
        }
        List<Map<String, Object>> allocs = Sql.list(c, "SELECT A.INVOICE_ID, A.AMOUNT, I.DUE_DATE FROM PAYMENT_ALLOCATION A "
                + "JOIN INVOICE I ON I.INVOICE_ID = A.INVOICE_ID WHERE A.PAYMENT_ID = ? ORDER BY I.DUE_DATE, I.INVOICE_ID",
                Integer.valueOf(paymentId));
        BigDecimal fee = ctx.settingDecimal("NSF_FEE", new BigDecimal("25.00"));
        String ref = (String) pay.get("paymentRef");
        BigDecimal amount = money(pay.get("amount"));
        boolean feeApplied = false;
        for (Map<String, Object> a : allocs) {
            Integer invId = (Integer) a.get("invoiceId");
            Map<String, Object> inv = Sql.one(c, "SELECT AMOUNT_DUE, AMOUNT_PAID, LATE_FEE_AMT, STATUS_CODE FROM INVOICE "
                    + "WHERE INVOICE_ID = ?", invId);
            BigDecimal paidNow = money(inv.get("amountPaid")).subtract(money(a.get("amount")));
            BigDecimal due = money(inv.get("amountDue"));
            String status = (String) inv.get("statusCode");
            // A voided invoice keeps its status: cancellation voided it, and only reinstatement reopens it.
            if (!"VOID".equals(status)) {
                if (!feeApplied) {
                    due = due.add(fee);
                    feeApplied = true;
                }
                status = statusFor(paidNow, due.add(money(inv.get("lateFeeAmt"))));
            }
            Sql.update(c, "UPDATE INVOICE SET AMOUNT_DUE = ?, AMOUNT_PAID = ?, STATUS_CODE = ? WHERE INVOICE_ID = ?", due,
                    paidNow, status, invId);
        }
        Sql.update(c, "DELETE FROM PAYMENT_ALLOCATION WHERE PAYMENT_ID = ?", Integer.valueOf(paymentId));
        Sql.update(c, "UPDATE PREMIUM_PAYMENT SET STATUS_CODE = 'RETURNED', RETURN_REASON = ? WHERE PAYMENT_ID = ?",
                Audit.trunc(reason, 100), Integer.valueOf(paymentId));
        ctx.failPoint("billing.returnPayment.beforeLedger");
        if (feeApplied) {
            // The NSF fee is a new billed amount, so it posts as PREMIUM_BILLED; the returned cash posts below.
            Ledger.post(c, ctx.now(), Ledger.PREMIUM_BILLED, Integer.valueOf(policyId), null, fee, "NSF-" + ref,
                    ctx.username());
        }
        Ledger.post(c, ctx.now(), Ledger.PAYMENT_RETURN, Integer.valueOf(policyId), null, amount, ref, ctx.username());
        ctx.audit("billing/returnPayment", "POLICY", Integer.valueOf(policyId), "returned " + ref + ": "
                + Audit.trunc(reason, 100));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("payment", paymentRow(c, paymentId));
        out.put("account", account(ctx, policyId));
        return out;
    }

    // ------------------------------------------------------------------ refunds

    /** Refund request. The amount may not exceed the cash held less refunds already pending, approved or issued. */
    public static Map<String, Object> requestRefund(Ctx ctx, int policyId, BigDecimal amount, String reason)
            throws Exception {
        Connection c = ctx.connection();
        PolicyService.lock(ctx, policyId);
        BigDecimal available = cashHeld(c, policyId).subtract(refundsHeld(c, policyId));
        if (amount.compareTo(available) > 0) {
            throw ApiException.limit("The refund of " + Money.format(amount) + " is more than the " + Money.format(
                    available.signum() < 0 ? Money.ZERO : available) + " that can still be refunded.");
        }
        BigDecimal approvalLimit = ctx.settingDecimal("REFUND_APPROVAL_LIMIT", new BigDecimal("5000.00"));
        String status = amount.compareTo(approvalLimit) > 0 ? "PENDING" : "APPROVED";
        String refundNo = ctx.nextNumber("REFUND");
        Sql.update(c, "INSERT INTO REFUND (REFUND_NO, POLICY_ID, AMOUNT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, "
                + "REQUESTED_AT) VALUES (?,?,?,?,?,?,?)", refundNo, Integer.valueOf(policyId), amount,
                Audit.trunc(reason, 200), status, ctx.username(), ctx.now());
        ctx.audit("billing/refundRequest", "POLICY", Integer.valueOf(policyId), refundNo + " " + status + " "
                + Money.format(amount));
        return refundByNo(c, refundNo);
    }

    /** Approves or rejects a pending refund. The requester may not decide it (E_DENIED). */
    public static Map<String, Object> decideRefund(Ctx ctx, int refundId, boolean approve, String note) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> r = refundRow(c, refundId);
        if (r == null) {
            throw ApiException.notFound("Refund");
        }
        int policyId = ((Number) r.get("policyId")).intValue();
        PolicyService.lock(ctx, policyId);
        r = refundRow(c, refundId);
        if (!"PENDING".equals(r.get("statusCode"))) {
            throw ApiException.state("Only a pending refund can be decided.");
        }
        if (ctx.username().equals(r.get("requestedBy"))) {
            throw ApiException.denied("approval requires a different user");
        }
        String status = approve ? "APPROVED" : "REJECTED";
        Sql.update(c, "UPDATE REFUND SET STATUS_CODE = ?, DECIDED_BY = ?, DECIDED_AT = ? WHERE REFUND_ID = ?", status,
                ctx.username(), ctx.now(), Integer.valueOf(refundId));
        ctx.audit("billing/refundDecide", "REFUND", Integer.valueOf(refundId), status
                + (note == null ? "" : ": " + Audit.trunc(note, 200)));
        return refundRow(c, refundId);
    }

    /** Issues an approved refund: ledger REFUND, status ISSUED. Cash held must cover it. */
    public static Map<String, Object> issueRefund(Ctx ctx, int refundId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> r = refundRow(c, refundId);
        if (r == null) {
            throw ApiException.notFound("Refund");
        }
        int policyId = ((Number) r.get("policyId")).intValue();
        PolicyService.lock(ctx, policyId);
        r = refundRow(c, refundId);
        if (!"APPROVED".equals(r.get("statusCode"))) {
            throw ApiException.state("Only an approved refund can be issued.");
        }
        BigDecimal amount = money(r.get("amount"));
        takeCash(c, policyId, amount);
        Sql.update(c, "UPDATE REFUND SET STATUS_CODE = 'ISSUED', ISSUED_AT = ? WHERE REFUND_ID = ?", ctx.now(),
                Integer.valueOf(refundId));
        ctx.failPoint("billing.refundIssue.afterCash");
        Ledger.post(c, ctx.now(), Ledger.REFUND, Integer.valueOf(policyId), null, amount, (String) r.get("refundNo"),
                ctx.username());
        ctx.audit("billing/refundIssue", "REFUND", Integer.valueOf(refundId), "issued " + Money.format(amount));
        return refundRow(c, refundId);
    }

    // ------------------------------------------------------------------ late fees

    /**
     * Adds the plan's late fee once to an open invoice that is past due by more than INVOICE_GRACE_DAYS. Returns the
     * fee applied, or zero when nothing applies (the job selects only invoices where this will apply).
     */
    public static BigDecimal applyLateFee(Ctx ctx, int invoiceId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> head = Sql.one(c, "SELECT I.POLICY_ID, I.INVOICE_NO FROM INVOICE I WHERE I.INVOICE_ID = ?",
                Integer.valueOf(invoiceId));
        if (head == null) {
            throw ApiException.notFound("Invoice");
        }
        int policyId = ((Number) head.get("policyId")).intValue();
        PolicyService.lock(ctx, policyId);
        Map<String, Object> inv = Sql.one(c, "SELECT I.INVOICE_NO, I.DUE_DATE, I.STATUS_CODE, I.LATE_FEE_AMT, P.LATE_FEE_AMT "
                + "AS PLAN_FEE FROM INVOICE I JOIN POLICY PO ON PO.POLICY_ID = I.POLICY_ID "
                + "JOIN PAYMENT_PLAN P ON P.PLAN_CODE = PO.PAYMENT_PLAN_CODE WHERE I.INVOICE_ID = ?",
                Integer.valueOf(invoiceId));
        if (inv == null) {
            throw ApiException.notFound("Invoice");
        }
        int grace = ctx.settingInt("INVOICE_GRACE_DAYS", 10);
        BigDecimal planFee = money(inv.get("planFee"));
        String st = (String) inv.get("statusCode");
        if (!("OPEN".equals(st) || "PARTIAL".equals(st)) || money(inv.get("lateFeeAmt")).signum() != 0
                || planFee.signum() <= 0
                || Dates.daysBetween((java.sql.Date) inv.get("dueDate"), ctx.today()) <= grace) {
            return Money.ZERO;
        }
        Sql.update(c, "UPDATE INVOICE SET LATE_FEE_AMT = ? WHERE INVOICE_ID = ?", planFee, Integer.valueOf(invoiceId));
        Ledger.post(c, ctx.now(), Ledger.LATE_FEE, Integer.valueOf(policyId), null, planFee,
                (String) inv.get("invoiceNo"), ctx.username());
        ctx.audit("billing/lateFee", "POLICY", Integer.valueOf(policyId), "late fee " + Money.format(planFee)
                + " on " + inv.get("invoiceNo"));
        return planFee;
    }

    // ------------------------------------------------------------------ premium changes and cancellation

    /**
     * Moves premium by change (negative for a reduction). An increase adds to the oldest open invoice, or creates a
     * new installment (due on the later of the effective date and today) when none is open. A reduction comes off the
     * unpaid part of the open invoices from the latest one back (normally a single invoice); any part the open
     * invoices cannot absorb becomes a PENDING refund request for the cash already held. Ledger PREMIUM_BILLED carries
     * the signed change (negative for a reduction).
     */
    public static void adjustPremium(Ctx ctx, int policyId, BigDecimal change, java.sql.Date effective, String note)
            throws Exception {
        if (change.signum() == 0) {
            return;
        }
        Connection c = ctx.connection();
        PolicyService.lock(ctx, policyId);
        List<Map<String, Object>> open = openInvoices(c, policyId);
        if (change.signum() > 0) {
            if (open.isEmpty()) {
                Object max = Sql.scalar(c, "SELECT MAX(INSTALLMENT_NO) FROM INVOICE WHERE POLICY_ID = ?",
                        Integer.valueOf(policyId));
                int next = max == null ? 1 : ((Number) max).intValue() + 1;
                java.sql.Date due = PolicyService.isPast(effective, ctx) ? ctx.today() : effective;
                Sql.update(c, "INSERT INTO INVOICE (INVOICE_NO, POLICY_ID, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, "
                        + "LATE_FEE_AMT, STATUS_CODE, ISSUED_AT) VALUES (?,?,?,?,?,0,0,'OPEN',?)", ctx.nextNumber("INVOICE"),
                        Integer.valueOf(policyId), Integer.valueOf(next), due, change, ctx.now());
            } else {
                Map<String, Object> first = open.get(0);
                Sql.update(c, "UPDATE INVOICE SET AMOUNT_DUE = AMOUNT_DUE + ? WHERE INVOICE_ID = ?", change,
                        first.get("invoiceId"));
            }
        } else {
            BigDecimal left = change.negate();
            for (int i = open.size() - 1; i >= 0 && left.signum() > 0; i--) {
                Map<String, Object> inv = open.get(i);
                BigDecimal room = money(inv.get("amountDue")).subtract(money(inv.get("amountPaid")));
                if (room.signum() <= 0) {
                    continue;
                }
                BigDecimal take = room.min(left);
                BigDecimal newDue = money(inv.get("amountDue")).subtract(take);
                Sql.update(c, "UPDATE INVOICE SET AMOUNT_DUE = ?, STATUS_CODE = ? WHERE INVOICE_ID = ?", newDue,
                        statusFor(money(inv.get("amountPaid")), newDue.add(money(inv.get("lateFeeAmt")))),
                        inv.get("invoiceId"));
                left = left.subtract(take);
            }
            if (left.signum() > 0) {
                // The unpaid part is used up. The rest comes off the latest billed invoice, which may now hold more
                // cash than it owes; that surplus is a credit and becomes a refund request.
                List<Map<String, Object>> billed = Sql.list(c, "SELECT INVOICE_ID, AMOUNT_DUE, AMOUNT_PAID, LATE_FEE_AMT "
                        + "FROM INVOICE WHERE POLICY_ID = ? AND STATUS_CODE <> 'VOID' AND AMOUNT_DUE > 0 "
                        + "ORDER BY INSTALLMENT_NO DESC", Integer.valueOf(policyId));
                BigDecimal credit = Money.ZERO;
                for (Map<String, Object> inv : billed) {
                    if (left.signum() <= 0) {
                        break;
                    }
                    BigDecimal dueNow = money(inv.get("amountDue"));
                    BigDecimal paid = money(inv.get("amountPaid"));
                    BigDecimal oldOwed = dueNow.add(money(inv.get("lateFeeAmt")));
                    BigDecimal take = dueNow.min(left);
                    BigDecimal newDue = dueNow.subtract(take);
                    BigDecimal newOwed = newDue.add(money(inv.get("lateFeeAmt")));
                    Sql.update(c, "UPDATE INVOICE SET AMOUNT_DUE = ?, STATUS_CODE = ? WHERE INVOICE_ID = ?", newDue,
                            statusFor(paid, newOwed), inv.get("invoiceId"));
                    left = left.subtract(take);
                    // Only the surplus this reduction created counts; a credit that was already there is untouched.
                    credit = credit.add(paid.subtract(newOwed).max(Money.ZERO)
                            .subtract(paid.subtract(oldOwed).max(Money.ZERO)));
                }
                if (credit.signum() > 0) {
                    insertRefund(ctx, c, policyId, credit, "Premium reduction credit: " + Audit.trunc(note, 150));
                }
                if (left.signum() > 0) {
                    throw ApiException.limit("The reduction of " + Money.format(change.negate())
                            + " is more than the premium billed.");
                }
            }
        }
        Ledger.post(c, ctx.now(), Ledger.PREMIUM_BILLED, Integer.valueOf(policyId), null, change, "ADJ",
                ctx.username());
        ctx.audit("billing/adjust", "POLICY", Integer.valueOf(policyId), "premium change " + Money.format(change));
    }

    /**
     * Cancellation settlement. Earned premium is the total times the elapsed share of the term (whole days from the
     * effective date to the cancel date, over the term days). OPEN and PARTIAL invoices become VOID (paid amounts stay
     * on them). Cash held above the earned premium becomes a PENDING refund request. Commission NEW and RENEWAL rows
     * are netted and the net commission is charged back by the unearned share (negative CHARGEBACK row). Returns the refund row or null.
     */
    public static Map<String, Object> settleCancellation(Ctx ctx, int policyId, java.sql.Date cancelDate, String reason)
            throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> pol = PolicyService.lock(ctx, policyId);
        java.sql.Date effective = (java.sql.Date) pol.get("effectiveDate");
        java.sql.Date expiration = (java.sql.Date) pol.get("expirationDate");
        int termDays = Dates.daysBetween(effective, expiration);
        int elapsed = Math.max(0, Math.min(termDays, Dates.daysBetween(effective, cancelDate)));
        BigDecimal earnedShare = termDays <= 0 ? ONE : BigDecimal.valueOf(elapsed).divide(BigDecimal.valueOf(termDays), 6,
                RoundingMode.HALF_UP);
        BigDecimal unearnedShare = ONE.subtract(earnedShare);
        BigDecimal earned = money(pol.get("totalPremium")).multiply(earnedShare).setScale(2, RoundingMode.HALF_UP);

        Sql.update(c, "UPDATE INVOICE SET STATUS_CODE = 'VOID' WHERE POLICY_ID = ? AND STATUS_CODE IN ('OPEN','PARTIAL')",
                Integer.valueOf(policyId));

        BigDecimal excess = cashHeld(c, policyId).subtract(earned).subtract(refundsHeld(c, policyId));
        Map<String, Object> refund = null;
        if (excess.signum() > 0) {
            String refundNo = ctx.nextNumber("REFUND");
            Sql.update(c, "INSERT INTO REFUND (REFUND_NO, POLICY_ID, AMOUNT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, "
                    + "REQUESTED_AT) VALUES (?,?,?,?,'PENDING',?,?)", refundNo, Integer.valueOf(policyId), excess,
                    "Cancellation refund: " + Audit.trunc(reason, 170), ctx.username(), ctx.now());
            refund = refundByNo(c, refundNo);
        }

        // Net of every commission row (NEW, RENEWAL, CHARGEBACK), so a reinstated policy is charged back only on
        // what it currently holds.
        Map<String, Object> comm = Sql.one(c, "SELECT SUM(BASIS_AMT) AS BASIS, SUM(COMMISSION_AMT) AS COMM "
                + "FROM COMMISSION_TXN WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        if (comm != null && comm.get("comm") != null && unearnedShare.signum() > 0) {
            BigDecimal basis = money(comm.get("basis")).multiply(unearnedShare).setScale(2, RoundingMode.HALF_UP).negate();
            BigDecimal amount = money(comm.get("comm")).multiply(unearnedShare).setScale(2, RoundingMode.HALF_UP).negate();
            if (amount.signum() != 0) {
                Sql.update(c, "INSERT INTO COMMISSION_TXN (AGENT_ID, POLICY_ID, TXN_TYPE, BASIS_AMT, COMMISSION_AMT, "
                        + "CREATED_AT) VALUES (?,?,'CHARGEBACK',?,?,?)", pol.get("agentId"), Integer.valueOf(policyId),
                        basis, amount, ctx.now());
            }
        }
        ctx.audit("billing/cancelSettle", "POLICY", Integer.valueOf(policyId), "earned " + Money.format(earned)
                + ", refund " + (refund == null ? "none" : Money.format(excess)));
        return refund;
    }

    /** Reinstatement: VOID invoices reopen with their paid amounts, and the chargebacks are reversed as NEW rows. */
    public static void reopenForReinstatement(Ctx ctx, int policyId) throws Exception {
        Connection c = ctx.connection();
        List<Map<String, Object>> voided = Sql.list(c, "SELECT INVOICE_ID, AMOUNT_DUE, AMOUNT_PAID, LATE_FEE_AMT "
                + "FROM INVOICE WHERE POLICY_ID = ? AND STATUS_CODE = 'VOID'", Integer.valueOf(policyId));
        for (Map<String, Object> inv : voided) {
            Sql.update(c, "UPDATE INVOICE SET STATUS_CODE = ? WHERE INVOICE_ID = ?",
                    statusFor(money(inv.get("amountPaid")), owed(inv)), inv.get("invoiceId"));
        }
        Map<String, Object> cb = Sql.one(c, "SELECT SUM(BASIS_AMT) AS BASIS, SUM(COMMISSION_AMT) AS COMM "
                + "FROM COMMISSION_TXN WHERE POLICY_ID = ? AND TXN_TYPE = 'CHARGEBACK'", Integer.valueOf(policyId));
        if (cb != null && cb.get("comm") != null) {
            Object agent = Sql.scalar(c, "SELECT AGENT_ID FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
            Sql.update(c, "INSERT INTO COMMISSION_TXN (AGENT_ID, POLICY_ID, TXN_TYPE, BASIS_AMT, COMMISSION_AMT, "
                    + "CREATED_AT) VALUES (?,?,'NEW',?,?,?)", agent, Integer.valueOf(policyId),
                    money(cb.get("basis")).negate(), money(cb.get("comm")).negate(), ctx.now());
        }
        ctx.audit("billing/reinstate", "POLICY", Integer.valueOf(policyId), "invoices reopened");
    }

    // ------------------------------------------------------------------ helpers shared with other modules

    /** Cash applied to all invoices of the policy (voided included). */
    public static BigDecimal cashHeld(Connection c, int policyId) throws Exception {
        Object v = Sql.scalar(c, "SELECT SUM(AMOUNT_PAID) FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        return money(v);
    }

    /** Refunds not yet issued (PENDING or APPROVED). Their cash is still held but already reserved. */
    public static BigDecimal refundsHeld(Connection c, int policyId) throws Exception {
        Object v = Sql.scalar(c, "SELECT SUM(AMOUNT) FROM REFUND WHERE POLICY_ID = ? AND STATUS_CODE IN ('PENDING','APPROVED')",
                Integer.valueOf(policyId));
        return money(v);
    }

    /** Creates a refund request. Above REFUND_APPROVAL_LIMIT it stays PENDING, otherwise it is APPROVED. */
    static void insertRefund(Ctx ctx, Connection c, int policyId, BigDecimal amount, String reason) throws Exception {
        BigDecimal limit = ctx.settingDecimal("REFUND_APPROVAL_LIMIT", new BigDecimal("5000.00"));
        String status = amount.compareTo(limit) > 0 ? "PENDING" : "APPROVED";
        Sql.update(c, "INSERT INTO REFUND (REFUND_NO, POLICY_ID, AMOUNT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, "
                + "REQUESTED_AT) VALUES (?,?,?,?,?,?,?)", ctx.nextNumber("REFUND"), Integer.valueOf(policyId), amount,
                Audit.trunc(reason, 200), status, ctx.username(), ctx.now());
    }

    /**
     * Takes cash back off the policy's invoices when a refund is issued. The order is: invoices holding more than they
     * owe (credit) first, then voided invoices, then the rest, latest installment first. A voided invoice keeps its
     * status. Fails with E_LIMIT when the cash held is not enough.
     */
    static void takeCash(Connection c, int policyId, BigDecimal amount) throws Exception {
        List<Map<String, Object>> rows = Sql.list(c, "SELECT INVOICE_ID, INVOICE_NO, AMOUNT_DUE, AMOUNT_PAID, LATE_FEE_AMT, "
                + "STATUS_CODE FROM INVOICE WHERE POLICY_ID = ? AND AMOUNT_PAID > 0 ORDER BY INSTALLMENT_NO DESC",
                Integer.valueOf(policyId));
        List<Map<String, Object>> credit = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> voided = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> rest = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> inv : rows) {
            if ("VOID".equals(inv.get("statusCode"))) {
                voided.add(inv);
            } else if (money(inv.get("amountPaid")).compareTo(owed(inv)) > 0) {
                credit.add(inv);
            } else {
                rest.add(inv);
            }
        }
        List<Map<String, Object>> order = new ArrayList<Map<String, Object>>();
        order.addAll(credit);
        order.addAll(voided);
        order.addAll(rest);
        BigDecimal left = amount;
        for (Map<String, Object> inv : order) {
            if (left.signum() <= 0) {
                break;
            }
            BigDecimal paid = money(inv.get("amountPaid"));
            BigDecimal take = paid.min(left);
            BigDecimal paidNow = paid.subtract(take);
            String status = "VOID".equals(inv.get("statusCode")) ? "VOID" : statusFor(paidNow, owed(inv));
            Sql.update(c, "UPDATE INVOICE SET AMOUNT_PAID = ?, STATUS_CODE = ? WHERE INVOICE_ID = ?", paidNow, status,
                    inv.get("invoiceId"));
            left = left.subtract(take);
        }
        if (left.signum() > 0) {
            throw ApiException.limit("Not enough premium is held to issue this refund.");
        }
    }

    /** Open invoices oldest first (OPEN or PARTIAL). */
    static List<Map<String, Object>> openInvoices(Connection c, int policyId) throws Exception {
        return Sql.list(c, "SELECT INVOICE_ID, INVOICE_NO, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, LATE_FEE_AMT, "
                + "STATUS_CODE FROM INVOICE WHERE POLICY_ID = ? AND STATUS_CODE IN ('OPEN','PARTIAL') "
                + "ORDER BY DUE_DATE, INSTALLMENT_NO", Integer.valueOf(policyId));
    }

    static Map<String, Object> paymentRow(Connection c, int paymentId) throws Exception {
        return Sql.one(c, "SELECT PAYMENT_ID, PAYMENT_REF, POLICY_ID, PAYMENT_DATE, AMOUNT, METHOD_CODE, STATUS_CODE, "
                + "RETURN_REASON, RECORDED_BY, RECORDED_AT FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?",
                Integer.valueOf(paymentId));
    }

    static Map<String, Object> refundRow(Connection c, int refundId) throws Exception {
        return Sql.one(c, "SELECT REFUND_ID, REFUND_NO, POLICY_ID, AMOUNT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, "
                + "REQUESTED_AT, DECIDED_BY, DECIDED_AT, ISSUED_AT FROM REFUND WHERE REFUND_ID = ?", Integer.valueOf(refundId));
    }

    private static Map<String, Object> refundByNo(Connection c, String refundNo) throws Exception {
        Map<String, Object> r = Sql.one(c, "SELECT REFUND_ID FROM REFUND WHERE REFUND_NO = ?", refundNo);
        return refundRow(c, ((Number) r.get("refundId")).intValue());
    }

    /** Owed on an invoice: the amount due plus the late fee. */
    static BigDecimal owed(Map<String, Object> inv) {
        return money(inv.get("amountDue")).add(money(inv.get("lateFeeAmt")));
    }

    static BigDecimal outstanding(Map<String, Object> inv) {
        return owed(inv).subtract(money(inv.get("amountPaid")));
    }

    /** PAID when paid covers the owed amount, OPEN when nothing is paid, otherwise PARTIAL. */
    static String statusFor(BigDecimal paid, BigDecimal owed) {
        if (paid.compareTo(owed) >= 0) {
            return "PAID";
        }
        return paid.signum() <= 0 ? "OPEN" : "PARTIAL";
    }

    static BigDecimal money(Object o) {
        return o == null ? Money.ZERO : (BigDecimal) o;
    }
}
