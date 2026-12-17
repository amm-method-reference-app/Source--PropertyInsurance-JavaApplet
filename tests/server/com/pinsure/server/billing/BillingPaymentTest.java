package com.pinsure.server.billing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.Ledger;
import com.pinsure.server.policy.PolicyFixture;

/**
 * billing/pay and billing/returnPayment on a real Derby database: oldest-first allocation, the open-balance limit,
 * validation, permissions, the NSF fee on a return, audit rows, ledger entries and rollback of a failed payment.
 */
public class BillingPaymentTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("billpay");
        f.t.user("adj1", PolicyFixture.PW, false, "ADJUSTER");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
    }

    @After
    public void clearFailPoints() {
        f.t.env.clearFailures();
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private Map<String, Object> pay(int policyId, String amount) {
        return f.call("bill1", "billing", "pay", "policyId", n(policyId), "amount", amount, "methodCode", "CHECK",
                "paymentDate", "2026-06-01");
    }

    private static int paymentId(Map<String, Object> data) {
        return PolicyFixture.intOf(PolicyFixture.map(data.get("payment")).get("paymentId"));
    }

    private Map<String, Object> returnIt(int paymentId, String reason) {
        return f.call("bill1", "billing", "returnPayment", "paymentId", n(paymentId), "reason", reason);
    }

    private Map<String, Object> invoice(int policyId, int installment) throws Exception {
        return f.invoices(policyId).get(installment - 1);
    }

    private long paymentRows(int policyId) throws Exception {
        return f.count("SELECT COUNT(*) FROM PREMIUM_PAYMENT WHERE POLICY_ID = ?", n(policyId));
    }

    private void setNsfFee(String value) throws Exception {
        f.exec("UPDATE APP_CONFIG SET CONFIG_VALUE = ? WHERE CONFIG_KEY = 'NSF_FEE'", value);
    }

    private void assertDenied(String user, String action, String permission, Object... kv) throws Exception {
        String label = "billing/" + action;
        long before = f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' AND "
                + "USERNAME = ? AND DETAIL = ?", label, user, "missing permission " + permission);
        Map<String, Object> env = f.call(user, "billing", action, kv);
        assertEquals(user + " " + action + ": " + env, "E_DENIED", PolicyFixture.code(env));
        assertEquals(before + 1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' "
                + "AND USERNAME = ? AND DETAIL = ?", label, user, "missing permission " + permission));
    }

    // ------------------------------------------------------------------ pay

    @Test
    public void aPartialPaymentIsAllocatedPostedToTheLedgerAndAudited() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        Map<String, Object> env = pay(id, "300.00");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        Map<String, Object> d = PolicyFixture.data(env);
        Map<String, Object> payment = PolicyFixture.map(d.get("payment"));
        assertEquals("300.00", payment.get("amount"));
        assertEquals("POSTED", payment.get("statusCode"));
        assertEquals("CHECK", payment.get("methodCode"));
        assertEquals("2026-06-01", payment.get("paymentDate"));
        assertEquals("bill1", payment.get("recordedBy"));
        assertTrue(String.valueOf(payment.get("paymentRef")).startsWith("PP"));
        assertNull(payment.get("returnReason"));

        List<Object> allocations = PolicyFixture.list(d.get("allocations"));
        assertEquals(1, allocations.size());
        Map<String, Object> a = PolicyFixture.map(allocations.get(0));
        assertEquals("300.00", a.get("amount"));
        assertEquals("PARTIAL", a.get("statusCode"));

        Map<String, Object> account = PolicyFixture.map(d.get("account"));
        assertEquals("300.00", account.get("paid"));
        assertEquals("400.00", account.get("balance"));

        Map<String, Object> inv = invoice(id, 1);
        PolicyFixture.assertMoney("300.00", inv.get("amountPaid"));
        assertEquals("PARTIAL", inv.get("statusCode"));
        PolicyFixture.assertMoney("300.00", f.ledger(id, Ledger.PAYMENT));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'PAYMENT' AND "
                + "REF_NO = ? AND CREATED_BY = 'bill1'", n(id), payment.get("paymentRef")));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/pay' AND OUTCOME = 'SUCCESS' "
                + "AND ENTITY_TYPE = 'POLICY' AND ENTITY_ID = ? AND USERNAME = 'bill1' AND DETAIL = ?", String.valueOf(id),
                "payment " + payment.get("paymentRef") + " 300.00"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM PAYMENT_ALLOCATION WHERE PAYMENT_ID = ? AND AMOUNT = 300.00",
                payment.get("paymentId")));
    }

    @Test
    public void aPaymentFillsTheOldestInvoiceFirstAndSpillsToTheNext() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        Map<String, Object> d = PolicyFixture.data(pay(id, "700.00"));
        List<Object> allocations = PolicyFixture.list(d.get("allocations"));
        assertEquals(2, allocations.size());
        Map<String, Object> first = PolicyFixture.map(allocations.get(0));
        Map<String, Object> second = PolicyFixture.map(allocations.get(1));
        assertEquals("500.00", first.get("amount"));
        assertEquals("PAID", first.get("statusCode"));
        assertEquals(invoice(id, 1).get("invoiceNo"), first.get("invoiceNo"));
        assertEquals("200.00", second.get("amount"));
        assertEquals("PARTIAL", second.get("statusCode"));
        assertEquals("PAID", invoice(id, 1).get("statusCode"));
        assertEquals("PARTIAL", invoice(id, 2).get("statusCode"));
        PolicyFixture.assertMoney("200.00", invoice(id, 2).get("amountPaid"));
        assertEquals(2, f.count("SELECT COUNT(*) FROM PAYMENT_ALLOCATION WHERE PAYMENT_ID = ?",
                PolicyFixture.map(d.get("payment")).get("paymentId")));
        assertEquals("300.00", PolicyFixture.map(d.get("account")).get("balance"));
    }

    @Test
    public void paymentsAreAppliedInDueDateOrderAcrossSeveralPayments() throws Exception {
        // Four invoices of 250.00. 100 + 150 pays the first exactly; 300 then pays the second and 50 of the third.
        int id = f.billedPolicy("QUARTER", "1000.00", 12);
        pay(id, "100.00");
        assertEquals("PARTIAL", invoice(id, 1).get("statusCode"));
        pay(id, "150.00");
        assertEquals("PAID", invoice(id, 1).get("statusCode"));
        assertEquals("OPEN", invoice(id, 2).get("statusCode"));
        pay(id, "300.00");
        assertEquals("PAID", invoice(id, 1).get("statusCode"));
        assertEquals("PAID", invoice(id, 2).get("statusCode"));
        assertEquals("PARTIAL", invoice(id, 3).get("statusCode"));
        PolicyFixture.assertMoney("50.00", invoice(id, 3).get("amountPaid"));
        assertEquals("OPEN", invoice(id, 4).get("statusCode"));
        PolicyFixture.assertMoney("550.00", f.ledger(id, Ledger.PAYMENT));
        assertEquals(3, paymentRows(id));
    }

    @Test
    public void payingTheWholeBalanceClosesEveryInvoice() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.01", 12);
        Map<String, Object> d = PolicyFixture.data(pay(id, "1000.01"));
        assertEquals("0.00", PolicyFixture.map(d.get("account")).get("balance"));
        assertNull(PolicyFixture.map(d.get("account")).get("nextDue"));
        assertEquals("PAID", invoice(id, 1).get("statusCode"));
        assertEquals("PAID", invoice(id, 2).get("statusCode"));
        PolicyFixture.assertMoney("1000.01", f.ledger(id, Ledger.PAYMENT));
    }

    @Test
    public void aPaymentAboveTheOpenBalanceIsRefusedAndChangesNothing() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        pay(id, "200.00");
        long failures = f.auditCount("billing/pay", "FAILURE");
        int version = f.rowVersion(id);
        Map<String, Object> env = pay(id, "500.01");
        assertEquals("E_LIMIT", PolicyFixture.code(env));
        assertEquals("The payment of 500.01 is more than the open balance of 500.00.", PolicyFixture.message(env));
        assertEquals(failures + 1, f.auditCount("billing/pay", "FAILURE"));
        assertEquals(1, paymentRows(id));
        PolicyFixture.assertMoney("200.00", f.ledger(id, Ledger.PAYMENT));
        PolicyFixture.assertMoney("200.00", invoice(id, 1).get("amountPaid"));
        assertEquals(version, f.rowVersion(id));
        assertEquals("OK", PolicyFixture.code(pay(id, "500.00")));
    }

    @Test
    public void aPolicyWithNothingOpenTakesNoPayment() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        f.pay(id, "700.00");
        Map<String, Object> paid = pay(id, "0.01");
        assertEquals("E_LIMIT", PolicyFixture.code(paid));
        assertEquals("The payment of 0.01 is more than the open balance of 0.00.", PolicyFixture.message(paid));

        int voided = f.billedPolicy("ANNUAL", "700.00", 12);
        f.exec("UPDATE INVOICE SET STATUS_CODE = 'VOID' WHERE POLICY_ID = ?", n(voided));
        assertEquals("E_LIMIT", PolicyFixture.code(pay(voided, "10.00")));
        assertEquals(0, paymentRows(voided));
    }

    @Test
    public void aLateFeeOnTheInvoiceIsPartOfTheBalanceAPaymentMayCover() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        f.exec("UPDATE INVOICE SET LATE_FEE_AMT = 15.00 WHERE POLICY_ID = ?", n(id));
        assertEquals("E_LIMIT", PolicyFixture.code(pay(id, "715.01")));
        Map<String, Object> d = PolicyFixture.data(pay(id, "715.00"));
        assertEquals("PAID", PolicyFixture.map(PolicyFixture.list(d.get("allocations")).get(0)).get("statusCode"));
        assertEquals("0.00", PolicyFixture.map(d.get("account")).get("balance"));
    }

    @Test
    public void everyAllowedMethodIsAcceptedAndTheDateMayBeTodayOrEarlier() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        String[] methods = { "CHECK", "CARD", "ACH", "CASH" };
        for (int i = 0; i < methods.length; i++) {
            Map<String, Object> d = f.ok("bill1", "billing", "pay", "policyId", n(id), "amount", "10.00", "methodCode",
                    methods[i], "paymentDate", i == 0 ? "2026-06-01" : "2026-05-1" + i);
            assertEquals(methods[i], PolicyFixture.map(d.get("payment")).get("methodCode"));
        }
        assertEquals(4, paymentRows(id));
    }

    @Test
    public void thePaymentAmountIsMoneyWithTwoDecimalsBetweenOneCentAndTheMaximum() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        assertEquals("OK", PolicyFixture.code(pay(id, "0.01")));
        assertEquals("Must be at least 0.01", PolicyFixture.fieldsOf(pay(id, "0.00")).get("amount"));
        assertEquals("Must be at least 0.01", PolicyFixture.fieldsOf(pay(id, "-5.00")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected", PolicyFixture.fieldsOf(pay(id, "10.001")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected", PolicyFixture.fieldsOf(pay(id, "ten")).get("amount"));
        assertEquals("Must be at most 9999999.99", PolicyFixture.fieldsOf(pay(id, "10000000.00")).get("amount"));
        assertEquals("Required", PolicyFixture.fieldsOf(pay(id, "")).get("amount"));
        assertEquals(1, paymentRows(id));
    }

    @Test
    public void everyRequiredPaymentFieldIsNamedWhenMissing() throws Exception {
        Map<String, Object> fields = PolicyFixture.fieldsOf(f.call("bill1", "billing", "pay"));
        assertEquals("Required", fields.get("policyId"));
        assertEquals("Required", fields.get("amount"));
        assertEquals("Required", fields.get("methodCode"));
        assertEquals("Required", fields.get("paymentDate"));
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        Map<String, Object> bad = PolicyFixture.fieldsOf(f.call("bill1", "billing", "pay", "policyId", n(0), "amount",
                "10.00", "methodCode", "BITCOIN", "paymentDate", "06/01/2026"));
        assertEquals("Must be between 1 and 2147483647", bad.get("policyId"));
        assertEquals("Not an allowed value", bad.get("methodCode"));
        assertEquals("Date as yyyy-MM-dd expected", bad.get("paymentDate"));
        assertFalse(bad.containsKey("amount"));
        assertEquals(0, paymentRows(id));
    }

    @Test
    public void aPaymentDatedInTheFutureIsRefusedButTodayIsAccepted() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        Map<String, Object> future = f.call("bill1", "billing", "pay", "policyId", n(id), "amount", "10.00",
                "methodCode", "CASH", "paymentDate", "2026-06-02");
        assertEquals("The payment date cannot be in the future", PolicyFixture.fieldsOf(future).get("paymentDate"));
        assertEquals(0, paymentRows(id));
        f.setDate(2026, 6, 1);
        Map<String, Object> today = f.call("bill1", "billing", "pay", "policyId", n(id), "amount", "10.00",
                "methodCode", "CASH", "paymentDate", "2026-06-01");
        assertEquals("OK", PolicyFixture.code(today));
        f.setDate(2026, 6, 30);
        assertEquals("OK", PolicyFixture.code(f.call("bill1", "billing", "pay", "policyId", n(id), "amount", "10.00",
                "methodCode", "CASH", "paymentDate", "2026-06-30")));
    }

    @Test
    public void aPaymentForAnUnknownPolicyIsNotFound() throws Exception {
        Map<String, Object> env = pay(987654, "10.00");
        assertEquals("E_NOT_FOUND", PolicyFixture.code(env));
        assertEquals("Policy was not found.", PolicyFixture.message(env));
    }

    @Test
    public void onlyBillingMayRecordAPaymentAndADeniedAttemptIsAudited() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "pay", "BILLING_PAY", "policyId", n(id), "amount", "10.00", "methodCode", "CHECK",
                    "paymentDate", "2026-06-01");
        }
        assertEquals(0, paymentRows(id));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.PAYMENT));
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("billing", "pay", "{\"policyId\":" + id + "}", null)));
        assertEquals("OK", PolicyFixture.code(f.call("bill2", "billing", "pay", "policyId", n(id), "amount", "10.00",
                "methodCode", "CHECK", "paymentDate", "2026-06-01")));
    }

    @Test
    public void aFailureAfterTheAllocationRollsTheWholePaymentBack() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int version = f.rowVersion(id);
        long failures = f.auditCount("billing/pay", "FAILURE");
        long successes = f.auditCount("billing/pay", "SUCCESS");
        f.t.env.injectFailure("billing.pay.afterAllocate");
        Map<String, Object> env = pay(id, "700.00");
        f.t.env.clearFailures();
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals(0, paymentRows(id));
        assertEquals(0, f.count("SELECT COUNT(*) FROM PAYMENT_ALLOCATION A JOIN INVOICE I ON I.INVOICE_ID = A.INVOICE_ID "
                + "WHERE I.POLICY_ID = ?", n(id)));
        assertEquals("OPEN", invoice(id, 1).get("statusCode"));
        PolicyFixture.assertMoney("0.00", invoice(id, 1).get("amountPaid"));
        PolicyFixture.assertMoney("0.00", invoice(id, 2).get("amountPaid"));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.PAYMENT));
        assertEquals(version, f.rowVersion(id));
        assertEquals(failures + 1, f.auditCount("billing/pay", "FAILURE"));
        assertEquals(successes, f.auditCount("billing/pay", "SUCCESS"));
        assertEquals("OK", PolicyFixture.code(pay(id, "700.00")));
    }

    // ------------------------------------------------------------------ return

    @Test
    public void aReturnedPaymentReopensTheInvoiceChargesTheNsfFeeAndPostsTheLedger() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        String ref = (String) f.scalar("SELECT PAYMENT_REF FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?", n(paymentId));
        f.setDate(2026, 6, 5);
        Map<String, Object> env = returnIt(paymentId, "Insufficient funds");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        Map<String, Object> d = PolicyFixture.data(env);
        Map<String, Object> payment = PolicyFixture.map(d.get("payment"));
        assertEquals("RETURNED", payment.get("statusCode"));
        assertEquals("Insufficient funds", payment.get("returnReason"));
        Map<String, Object> account = PolicyFixture.map(d.get("account"));
        assertEquals("725.00", account.get("billed"));
        assertEquals("0.00", account.get("paid"));
        assertEquals("725.00", account.get("balance"));

        Map<String, Object> inv = invoice(id, 1);
        assertEquals("OPEN", inv.get("statusCode"));
        PolicyFixture.assertMoney("725.00", inv.get("amountDue"));
        PolicyFixture.assertMoney("0.00", inv.get("amountPaid"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM PAYMENT_ALLOCATION WHERE PAYMENT_ID = ?", n(paymentId)));
        PolicyFixture.assertMoney("725.00", f.ledger(id, Ledger.PREMIUM_BILLED));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PAYMENT));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PAYMENT_RETURN));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'PREMIUM_BILLED' "
                + "AND REF_NO = ? AND AMOUNT = 25.00", n(id), "NSF-" + ref));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'PAYMENT_RETURN' "
                + "AND REF_NO = ?", n(id), ref));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/returnPayment' AND OUTCOME = "
                + "'SUCCESS' AND ENTITY_TYPE = 'POLICY' AND ENTITY_ID = ? AND USERNAME = 'bill1' AND DETAIL = ?",
                String.valueOf(id), "returned " + ref + ": Insufficient funds"));
    }

    @Test
    public void theNsfFeeComesFromTheSettingAndLandsOnTheFirstInvoiceTheCashWasAppliedTo() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        setNsfFee("30.00");
        try {
            assertEquals("OK", PolicyFixture.code(returnIt(paymentId, "Stop payment")));
        } finally {
            setNsfFee("25.00");
        }
        PolicyFixture.assertMoney("530.00", invoice(id, 1).get("amountDue"));
        PolicyFixture.assertMoney("500.00", invoice(id, 2).get("amountDue"));
        assertEquals("OPEN", invoice(id, 1).get("statusCode"));
        assertEquals("OPEN", invoice(id, 2).get("statusCode"));
        PolicyFixture.assertMoney("1030.00", f.ledger(id, Ledger.PREMIUM_BILLED));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PAYMENT_RETURN));
    }

    @Test
    public void returningOneOfTwoPaymentsLeavesTheInvoicePartlyPaid() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int first = paymentId(PolicyFixture.data(pay(id, "300.00")));
        int second = paymentId(PolicyFixture.data(pay(id, "400.00")));
        assertEquals("PAID", invoice(id, 1).get("statusCode"));
        assertEquals("OK", PolicyFixture.code(returnIt(first, "Account closed")));
        assertEquals("PARTIAL", invoice(id, 1).get("statusCode"));
        PolicyFixture.assertMoney("400.00", invoice(id, 1).get("amountPaid"));
        PolicyFixture.assertMoney("725.00", invoice(id, 1).get("amountDue"));
        Map<String, Object> account = PolicyFixture.data(f.call("bill1", "billing", "account", "policyId", n(id)));
        PolicyFixture.assertMoney("325.00", account.get("balance"));
        assertEquals("OK", PolicyFixture.code(returnIt(second, "Account closed")));
        PolicyFixture.assertMoney("750.00", invoice(id, 1).get("amountDue"));
        assertEquals("OPEN", invoice(id, 1).get("statusCode"));
        PolicyFixture.assertMoney("750.00", f.ledger(id, Ledger.PREMIUM_BILLED));
    }

    @Test
    public void aReturnedPaymentCanBePaidAgainForTheNewBalance() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        assertEquals("OK", PolicyFixture.code(returnIt(paymentId, "Insufficient funds")));
        assertEquals("E_LIMIT", PolicyFixture.code(pay(id, "725.01")));
        Map<String, Object> d = PolicyFixture.data(pay(id, "725.00"));
        assertEquals("0.00", PolicyFixture.map(d.get("account")).get("balance"));
        assertEquals("PAID", invoice(id, 1).get("statusCode"));
    }

    @Test
    public void aPaymentCanBeReturnedOnlyOnce() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        assertEquals("OK", PolicyFixture.code(returnIt(paymentId, "Insufficient funds")));
        long failures = f.auditCount("billing/returnPayment", "FAILURE");
        Map<String, Object> again = returnIt(paymentId, "Insufficient funds");
        assertEquals("E_STATE", PolicyFixture.code(again));
        assertEquals("This payment has already been returned.", PolicyFixture.message(again));
        assertEquals(failures + 1, f.auditCount("billing/returnPayment", "FAILURE"));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PAYMENT_RETURN));
        PolicyFixture.assertMoney("725.00", f.ledger(id, Ledger.PREMIUM_BILLED));
        PolicyFixture.assertMoney("725.00", invoice(id, 1).get("amountDue"));
    }

    @Test
    public void aReturnOnAVoidedInvoiceChargesNoFeeAndKeepsItVoid() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        f.exec("UPDATE INVOICE SET STATUS_CODE = 'VOID' WHERE POLICY_ID = ?", n(id));
        assertEquals("OK", PolicyFixture.code(returnIt(paymentId, "Insufficient funds")));
        Map<String, Object> inv = invoice(id, 1);
        assertEquals("VOID", inv.get("statusCode"));
        PolicyFixture.assertMoney("700.00", inv.get("amountDue"));
        PolicyFixture.assertMoney("0.00", inv.get("amountPaid"));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PREMIUM_BILLED));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PAYMENT_RETURN));
    }

    @Test
    public void returnValidatesItsInputAndFindsThePayment() throws Exception {
        Map<String, Object> none = PolicyFixture.fieldsOf(f.call("bill1", "billing", "returnPayment"));
        assertEquals("Required", none.get("paymentId"));
        assertEquals("Required", none.get("reason"));
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        Map<String, Object> longReason = PolicyFixture.fieldsOf(returnIt(paymentId, PolicyFixture.repeat('x', 101)));
        assertEquals("At most 100 characters", longReason.get("reason"));
        assertEquals("POSTED", f.scalar("SELECT STATUS_CODE FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?", n(paymentId)));
        Map<String, Object> unknown = returnIt(987654, "No such payment");
        assertEquals("E_NOT_FOUND", PolicyFixture.code(unknown));
        assertEquals("Payment was not found.", PolicyFixture.message(unknown));
        assertEquals("OK", PolicyFixture.code(returnIt(paymentId, PolicyFixture.repeat('x', 100))));
        assertEquals(PolicyFixture.repeat('x', 100),
                f.scalar("SELECT RETURN_REASON FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?", n(paymentId)));
    }

    @Test
    public void onlyBillingMayReturnAPaymentAndADeniedAttemptIsAudited() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "returnPayment", "BILLING_PAY", "paymentId", n(paymentId), "reason", "Test");
        }
        assertEquals("POSTED", f.scalar("SELECT STATUS_CODE FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?", n(paymentId)));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.PAYMENT_RETURN));
    }

    @Test
    public void aFailureBeforeTheLedgerRollsTheWholeReturnBack() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int paymentId = paymentId(PolicyFixture.data(pay(id, "700.00")));
        int version = f.rowVersion(id);
        long failures = f.auditCount("billing/returnPayment", "FAILURE");
        f.t.env.injectFailure("billing.returnPayment.beforeLedger");
        Map<String, Object> env = returnIt(paymentId, "Insufficient funds");
        f.t.env.clearFailures();
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals("POSTED", f.scalar("SELECT STATUS_CODE FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?", n(paymentId)));
        assertNull(f.scalar("SELECT RETURN_REASON FROM PREMIUM_PAYMENT WHERE PAYMENT_ID = ?", n(paymentId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM PAYMENT_ALLOCATION WHERE PAYMENT_ID = ?", n(paymentId)));
        Map<String, Object> inv = invoice(id, 1);
        assertEquals("PAID", inv.get("statusCode"));
        PolicyFixture.assertMoney("700.00", inv.get("amountDue"));
        PolicyFixture.assertMoney("700.00", inv.get("amountPaid"));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.PREMIUM_BILLED));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.PAYMENT_RETURN));
        assertEquals(version, f.rowVersion(id));
        assertEquals(failures + 1, f.auditCount("billing/returnPayment", "FAILURE"));
        assertEquals("OK", PolicyFixture.code(returnIt(paymentId, "Insufficient funds")));
    }

    @Test
    public void theLedgerNetsToTheCashAndTheBilledPremiumAfterPaymentsAndAReturn() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        pay(id, "500.00");
        int second = paymentId(PolicyFixture.data(pay(id, "300.00")));
        returnIt(second, "Insufficient funds");
        BigDecimal billed = f.ledger(id, Ledger.PREMIUM_BILLED);
        BigDecimal cash = f.ledger(id, Ledger.PAYMENT).subtract(f.ledger(id, Ledger.PAYMENT_RETURN));
        Map<String, Object> account = PolicyFixture.data(f.call("bill1", "billing", "account", "policyId", n(id)));
        assertEquals(billed.toPlainString(), account.get("billed"));
        assertEquals(cash.toPlainString(), account.get("paid"));
        assertEquals(billed.subtract(cash).toPlainString(), account.get("balance"));
    }
}
