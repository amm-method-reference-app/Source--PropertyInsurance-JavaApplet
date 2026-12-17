package com.pinsure.server.billing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.Ledger;
import com.pinsure.server.policy.PolicyFixture;

/**
 * billing/refundRequest, refundDecide, refundIssue and refunds on a real Derby database: the approval limit, the cash
 * that can still be refunded, separation of duties (the requester may not decide), the issue and its ledger entry,
 * permissions, audit rows and rollback of a failed issue.
 */
public class BillingRefundTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("billrefund");
        f.t.user("adj1", PolicyFixture.PW, false, "ADJUSTER");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
    }

    @After
    public void restore() throws Exception {
        f.t.env.clearFailures();
        setLimit("5000.00");
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private void setLimit(String value) throws Exception {
        f.exec("UPDATE APP_CONFIG SET CONFIG_VALUE = ? WHERE CONFIG_KEY = 'REFUND_APPROVAL_LIMIT'", value);
    }

    /** An ACTIVE policy of the given total on the given plan with the whole total paid. */
    private int paidPolicy(String plan, String total) throws Exception {
        int id = f.billedPolicy(plan, total, 12);
        f.pay(id, total);
        return id;
    }

    private Map<String, Object> request(String user, int policyId, String amount, String reason) {
        return f.call(user, "billing", "refundRequest", "policyId", n(policyId), "amount", amount, "reason", reason);
    }

    private Map<String, Object> refundOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "OK", PolicyFixture.code(envelope));
        return PolicyFixture.map(PolicyFixture.data(envelope).get("refund"));
    }

    private int idOf(Map<String, Object> refund) {
        return PolicyFixture.intOf(refund.get("refundId"));
    }

    private Map<String, Object> decide(String user, int refundId, boolean approve, String note) {
        if (note == null) {
            return f.call(user, "billing", "refundDecide", "refundId", n(refundId), "approve", Boolean.valueOf(approve));
        }
        return f.call(user, "billing", "refundDecide", "refundId", n(refundId), "approve", Boolean.valueOf(approve),
                "note", note);
    }

    private Map<String, Object> issue(String user, int refundId) {
        return f.call(user, "billing", "refundIssue", "refundId", n(refundId));
    }

    private String statusOfRefund(int refundId) throws Exception {
        return (String) f.scalar("SELECT STATUS_CODE FROM REFUND WHERE REFUND_ID = ?", n(refundId));
    }

    private long refundRows(int policyId) throws Exception {
        return f.count("SELECT COUNT(*) FROM REFUND WHERE POLICY_ID = ?", n(policyId));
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

    // ------------------------------------------------------------------ request

    @Test
    public void aRefundUpToTheApprovalLimitIsApprovedAtOnceAndAudited() throws Exception {
        int id = paidPolicy("ANNUAL", "12000.00");
        Map<String, Object> r = refundOf(request("bill1", id, "5000.00", "Overpayment"));
        assertEquals("APPROVED", r.get("statusCode"));
        assertEquals("5000.00", r.get("amount"));
        assertEquals("Overpayment", r.get("reasonText"));
        assertEquals("bill1", r.get("requestedBy"));
        assertNull(r.get("decidedBy"));
        assertNull(r.get("issuedAt"));
        assertTrue(String.valueOf(r.get("refundNo")).startsWith("RF"));
        assertEquals(id, PolicyFixture.intOf(r.get("policyId")));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/refundRequest' AND OUTCOME = "
                + "'SUCCESS' AND ENTITY_TYPE = 'POLICY' AND ENTITY_ID = ? AND USERNAME = 'bill1' AND DETAIL = ?",
                String.valueOf(id), r.get("refundNo") + " APPROVED 5000.00"));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.REFUND));
    }

    @Test
    public void aRefundAboveTheApprovalLimitStaysPendingByOneCent() throws Exception {
        int id = paidPolicy("ANNUAL", "12000.00");
        Map<String, Object> r = refundOf(request("bill1", id, "5000.01", "Overpayment"));
        assertEquals("PENDING", r.get("statusCode"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/refundRequest' AND ENTITY_ID = "
                + "? AND DETAIL = ?", String.valueOf(id), r.get("refundNo") + " PENDING 5000.01"));
    }

    @Test
    public void theApprovalLimitIsReadFromTheSettingEachTime() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        setLimit("100.00");
        assertEquals("APPROVED", refundOf(request("bill1", id, "100.00", "At the limit")).get("statusCode"));
        assertEquals("PENDING", refundOf(request("bill1", id, "100.01", "Over the limit")).get("statusCode"));
        setLimit("1000.00");
        assertEquals("APPROVED", refundOf(request("bill1", id, "300.00", "Under the new limit")).get("statusCode"));
    }

    @Test
    public void aRefundCannotExceedTheCashStillHeldLessWhatIsAlreadyReserved() throws Exception {
        int id = paidPolicy("ANNUAL", "12000.00");
        refundOf(request("bill1", id, "5000.00", "First"));
        refundOf(request("bill1", id, "5000.01", "Second"));
        long failures = f.auditCount("billing/refundRequest", "FAILURE");
        Map<String, Object> env = request("bill1", id, "2000.00", "Too much");
        assertEquals("E_LIMIT", PolicyFixture.code(env));
        assertEquals("The refund of 2000.00 is more than the 1999.99 that can still be refunded.",
                PolicyFixture.message(env));
        assertEquals(failures + 1, f.auditCount("billing/refundRequest", "FAILURE"));
        assertEquals(2, refundRows(id));
        assertEquals("OK", PolicyFixture.code(request("bill1", id, "1999.99", "The rest")));
        assertEquals("E_LIMIT", PolicyFixture.code(request("bill1", id, "0.01", "Nothing left")));
    }

    @Test
    public void aPolicyWithNoCashHeldHasNothingToRefund() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        Map<String, Object> env = request("bill1", id, "10.00", "Nothing paid");
        assertEquals("E_LIMIT", PolicyFixture.code(env));
        assertEquals("The refund of 10.00 is more than the 0.00 that can still be refunded.", PolicyFixture.message(env));
        assertEquals(0, refundRows(id));
    }

    @Test
    public void aRejectedRefundReleasesItsCashForANewRequest() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> pending = refundOf(request("bill1", id, "9000.00", "Everything"));
        assertEquals("PENDING", pending.get("statusCode"));
        assertEquals("E_LIMIT", PolicyFixture.code(request("bill1", id, "100.00", "Blocked while reserved")));
        refundOf(decide("bill2", idOf(pending), false, "Not justified"));
        assertEquals("APPROVED", refundOf(request("bill1", id, "100.00", "Free again")).get("statusCode"));
    }

    @Test
    public void requestValidationNamesEachFieldAndTheLimitsOfTheValues() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        Map<String, Object> none = PolicyFixture.fieldsOf(f.call("bill1", "billing", "refundRequest"));
        assertEquals("Required", none.get("policyId"));
        assertEquals("Required", none.get("amount"));
        assertEquals("Required", none.get("reason"));
        assertEquals("Must be at least 0.01", PolicyFixture.fieldsOf(request("bill1", id, "0.00", "x")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected",
                PolicyFixture.fieldsOf(request("bill1", id, "1.005", "x")).get("amount"));
        assertEquals("Must be at most 9999999.99",
                PolicyFixture.fieldsOf(request("bill1", id, "10000000.00", "x")).get("amount"));
        assertEquals("At most 200 characters",
                PolicyFixture.fieldsOf(request("bill1", id, "1.00", PolicyFixture.repeat('r', 201))).get("reason"));
        assertEquals(0, refundRows(id));
        assertEquals("OK", PolicyFixture.code(request("bill1", id, "1.00", PolicyFixture.repeat('r', 200))));
        Map<String, Object> unknown = request("bill1", 987654, "1.00", "x");
        assertEquals("E_NOT_FOUND", PolicyFixture.code(unknown));
        assertEquals("Policy was not found.", PolicyFixture.message(unknown));
    }

    @Test
    public void onlyBillingMayRequestARefundAndADeniedAttemptIsAudited() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "refundRequest", "BILLING_REFUND", "policyId", n(id), "amount", "10.00", "reason", "x");
        }
        assertEquals(0, refundRows(id));
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("billing", "refundRequest", "{\"policyId\":" + id + "}", null)));
    }

    // ------------------------------------------------------------------ decide

    @Test
    public void aDifferentBillingUserApprovesAPendingRefundAndItIsAudited() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> pending = refundOf(request("bill1", id, "6000.00", "Large overpayment"));
        assertEquals("PENDING", pending.get("statusCode"));
        Map<String, Object> approved = refundOf(decide("bill2", idOf(pending), true, "Checked the receipts"));
        assertEquals("APPROVED", approved.get("statusCode"));
        assertEquals("bill2", approved.get("decidedBy"));
        assertNotNull(approved.get("decidedAt"));
        assertEquals("bill1", approved.get("requestedBy"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/refundDecide' AND OUTCOME = "
                + "'SUCCESS' AND ENTITY_TYPE = 'REFUND' AND ENTITY_ID = ? AND USERNAME = 'bill2' AND DETAIL = ?",
                String.valueOf(idOf(pending)), "APPROVED: Checked the receipts"));
    }

    @Test
    public void aRefundCanBeRejectedWithOrWithoutANote() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> first = refundOf(request("bill1", id, "6000.00", "One"));
        Map<String, Object> rejected = refundOf(decide("bill2", idOf(first), false, "No receipt"));
        assertEquals("REJECTED", rejected.get("statusCode"));
        assertEquals("bill2", rejected.get("decidedBy"));
        Map<String, Object> second = refundOf(request("bill1", id, "6000.00", "Two"));
        assertEquals("REJECTED", refundOf(decide("bill2", idOf(second), false, null)).get("statusCode"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/refundDecide' AND ENTITY_ID = "
                + "? AND DETAIL = 'REJECTED: No receipt'", String.valueOf(idOf(first))));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/refundDecide' AND ENTITY_ID = "
                + "? AND DETAIL = 'REJECTED'", String.valueOf(idOf(second))));
    }

    @Test
    public void theUserWhoRequestedARefundMayNotDecideItAndNothingChanges() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> pending = refundOf(request("bill1", id, "6000.00", "Large"));
        long decisions = f.auditCount("billing/refundDecide", "SUCCESS");
        Map<String, Object> env = decide("bill1", idOf(pending), true, "Self approval");
        assertEquals("E_DENIED", PolicyFixture.code(env));
        assertEquals("approval requires a different user", PolicyFixture.message(env));
        assertEquals("PENDING", statusOfRefund(idOf(pending)));
        assertNull(f.scalar("SELECT DECIDED_BY FROM REFUND WHERE REFUND_ID = ?", n(idOf(pending))));
        assertEquals(decisions, f.auditCount("billing/refundDecide", "SUCCESS"));
        assertEquals("OK", PolicyFixture.code(decide("bill2", idOf(pending), true, null)));
    }

    @Test
    public void onlyAPendingRefundCanBeDecidedAndTheRefusalIsAudited() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> approvedAtOnce = refundOf(request("bill1", id, "100.00", "Small"));
        long failures = f.auditCount("billing/refundDecide", "FAILURE");
        Map<String, Object> env = decide("bill2", idOf(approvedAtOnce), false, "Too late");
        assertEquals("E_STATE", PolicyFixture.code(env));
        assertEquals("Only a pending refund can be decided.", PolicyFixture.message(env));
        assertEquals(failures + 1, f.auditCount("billing/refundDecide", "FAILURE"));
        assertEquals("APPROVED", statusOfRefund(idOf(approvedAtOnce)));

        Map<String, Object> pending = refundOf(request("bill1", id, "6000.00", "Large"));
        refundOf(decide("bill2", idOf(pending), true, null));
        assertEquals("E_STATE", PolicyFixture.code(decide("bill2", idOf(pending), true, null)));
    }

    @Test
    public void decideValidatesItsInputAndFindsTheRefund() throws Exception {
        Map<String, Object> none = PolicyFixture.fieldsOf(f.call("bill2", "billing", "refundDecide"));
        assertEquals("Required", none.get("refundId"));
        assertEquals("Required", none.get("approve"));
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> pending = refundOf(request("bill1", id, "6000.00", "Large"));
        Map<String, Object> noApprove = PolicyFixture.fieldsOf(f.call("bill2", "billing", "refundDecide", "refundId",
                n(idOf(pending))));
        assertEquals("Required", noApprove.get("approve"));
        Map<String, Object> longNote = PolicyFixture.fieldsOf(decide("bill2", idOf(pending), true,
                PolicyFixture.repeat('n', 201)));
        assertEquals("At most 200 characters", longNote.get("note"));
        assertEquals("PENDING", statusOfRefund(idOf(pending)));
        Map<String, Object> unknown = decide("bill2", 987654, true, null);
        assertEquals("E_NOT_FOUND", PolicyFixture.code(unknown));
        assertEquals("Refund was not found.", PolicyFixture.message(unknown));
        assertEquals("OK", PolicyFixture.code(decide("bill2", idOf(pending), true, PolicyFixture.repeat('n', 200))));
    }

    @Test
    public void onlyAUserWithTheApprovePermissionMayDecideARefund() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> pending = refundOf(request("bill1", id, "6000.00", "Large"));
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "refundDecide", "BILLING_APPROVE", "refundId", n(idOf(pending)), "approve", Boolean.TRUE);
        }
        assertEquals("PENDING", statusOfRefund(idOf(pending)));
    }

    // ------------------------------------------------------------------ issue

    @Test
    public void issuingAnApprovedRefundTakesTheCashPostsTheLedgerAndAudits() throws Exception {
        int id = paidPolicy("SEMI", "1000.00");
        Map<String, Object> r = refundOf(request("bill1", id, "200.00", "Overpayment"));
        assertEquals("APPROVED", r.get("statusCode"));
        Map<String, Object> issued = refundOf(issue("bill1", idOf(r)));
        assertEquals("ISSUED", issued.get("statusCode"));
        assertNotNull(issued.get("issuedAt"));
        PolicyFixture.assertMoney("200.00", f.ledger(id, Ledger.REFUND));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'REFUND' AND "
                + "REF_NO = ? AND AMOUNT = 200.00 AND CREATED_BY = 'bill1'", n(id), r.get("refundNo")));
        // The cash comes off the latest installment first.
        assertEquals("PAID", f.invoices(id).get(0).get("statusCode"));
        PolicyFixture.assertMoney("500.00", f.invoices(id).get(0).get("amountPaid"));
        assertEquals("PARTIAL", f.invoices(id).get(1).get("statusCode"));
        PolicyFixture.assertMoney("300.00", f.invoices(id).get(1).get("amountPaid"));
        Map<String, Object> account = PolicyFixture.data(f.call("bill1", "billing", "account", "policyId", n(id)));
        assertEquals("800.00", account.get("paid"));
        assertEquals("200.00", account.get("balance"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/refundIssue' AND OUTCOME = "
                + "'SUCCESS' AND ENTITY_TYPE = 'REFUND' AND ENTITY_ID = ? AND USERNAME = 'bill1' AND DETAIL = ?",
                String.valueOf(idOf(r)), "issued 200.00"));
    }

    @Test
    public void aRefundIsIssuedOnlyOnceAndOnlyWhenApproved() throws Exception {
        int id = paidPolicy("ANNUAL", "9000.00");
        Map<String, Object> pending = refundOf(request("bill1", id, "6000.00", "Large"));
        long failures = f.auditCount("billing/refundIssue", "FAILURE");
        Map<String, Object> early = issue("bill1", idOf(pending));
        assertEquals("E_STATE", PolicyFixture.code(early));
        assertEquals("Only an approved refund can be issued.", PolicyFixture.message(early));
        refundOf(decide("bill2", idOf(pending), false, null));
        assertEquals("E_STATE", PolicyFixture.code(issue("bill1", idOf(pending))));

        Map<String, Object> small = refundOf(request("bill1", id, "100.00", "Small"));
        refundOf(issue("bill1", idOf(small)));
        assertEquals("E_STATE", PolicyFixture.code(issue("bill1", idOf(small))));
        assertEquals(failures + 3, f.auditCount("billing/refundIssue", "FAILURE"));
        PolicyFixture.assertMoney("100.00", f.ledger(id, Ledger.REFUND));
        assertEquals("REJECTED", statusOfRefund(idOf(pending)));
    }

    @Test
    public void anApprovedRefundCannotBeIssuedWhenTheCashWasReturnedMeanwhile() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int payment = PolicyFixture.intOf(PolicyFixture.map(f.pay(id, "700.00").get("payment")).get("paymentId"));
        Map<String, Object> r = refundOf(request("bill1", id, "300.00", "Overpayment"));
        assertEquals("OK", PolicyFixture.code(f.call("bill1", "billing", "returnPayment", "paymentId", n(payment),
                "reason", "Insufficient funds")));
        Map<String, Object> env = issue("bill1", idOf(r));
        assertEquals("E_LIMIT", PolicyFixture.code(env));
        assertEquals("Not enough premium is held to issue this refund.", PolicyFixture.message(env));
        assertEquals("APPROVED", statusOfRefund(idOf(r)));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.REFUND));
    }

    @Test
    public void issuingDrawsTheCashFromAnInvoiceHoldingACreditBeforeTheOthers() throws Exception {
        int id = paidPolicy("SEMI", "1000.00");
        f.exec("UPDATE INVOICE SET AMOUNT_DUE = 400.00 WHERE POLICY_ID = ? AND INSTALLMENT_NO = 1", n(id));
        Map<String, Object> r = refundOf(request("bill1", id, "150.00", "Premium reduced"));
        refundOf(issue("bill1", idOf(r)));
        assertEquals("PARTIAL", f.invoices(id).get(0).get("statusCode"));
        PolicyFixture.assertMoney("350.00", f.invoices(id).get(0).get("amountPaid"));
        assertEquals("PAID", f.invoices(id).get(1).get("statusCode"));
        PolicyFixture.assertMoney("500.00", f.invoices(id).get(1).get("amountPaid"));
    }

    @Test
    public void issuingTakesCashFromAVoidedInvoiceAndKeepsItVoid() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        f.exec("UPDATE INVOICE SET STATUS_CODE = 'VOID' WHERE POLICY_ID = ?", n(id));
        Map<String, Object> r = refundOf(request("bill1", id, "700.00", "Cancelled policy"));
        refundOf(issue("bill1", idOf(r)));
        assertEquals("VOID", f.invoices(id).get(0).get("statusCode"));
        PolicyFixture.assertMoney("0.00", f.invoices(id).get(0).get("amountPaid"));
        PolicyFixture.assertMoney("700.00", f.ledger(id, Ledger.REFUND));
        assertEquals("E_LIMIT", PolicyFixture.code(request("bill1", id, "0.01", "Nothing left")));
    }

    @Test
    public void issueValidatesItsInputAndFindsTheRefund() throws Exception {
        assertEquals("Required", PolicyFixture.fieldsOf(f.call("bill1", "billing", "refundIssue")).get("refundId"));
        Map<String, Object> unknown = issue("bill1", 987654);
        assertEquals("E_NOT_FOUND", PolicyFixture.code(unknown));
        assertEquals("Refund was not found.", PolicyFixture.message(unknown));
    }

    @Test
    public void onlyAUserWithTheRefundPermissionMayIssueARefund() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        Map<String, Object> r = refundOf(request("bill1", id, "100.00", "Small"));
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "refundIssue", "BILLING_REFUND", "refundId", n(idOf(r)));
        }
        assertEquals("APPROVED", statusOfRefund(idOf(r)));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.REFUND));
    }

    @Test
    public void aFailureAfterTheCashIsTakenRollsTheIssueBack() throws Exception {
        int id = paidPolicy("SEMI", "1000.00");
        Map<String, Object> r = refundOf(request("bill1", id, "200.00", "Overpayment"));
        int version = f.rowVersion(id);
        long failures = f.auditCount("billing/refundIssue", "FAILURE");
        f.t.env.injectFailure("billing.refundIssue.afterCash");
        Map<String, Object> env = issue("bill1", idOf(r));
        f.t.env.clearFailures();
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals("APPROVED", statusOfRefund(idOf(r)));
        assertNull(f.scalar("SELECT ISSUED_AT FROM REFUND WHERE REFUND_ID = ?", n(idOf(r))));
        PolicyFixture.assertMoney("500.00", f.invoices(id).get(1).get("amountPaid"));
        assertEquals("PAID", f.invoices(id).get(1).get("statusCode"));
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.REFUND));
        assertEquals(version, f.rowVersion(id));
        assertEquals(failures + 1, f.auditCount("billing/refundIssue", "FAILURE"));
        assertEquals("OK", PolicyFixture.code(issue("bill1", idOf(r))));
    }

    // ------------------------------------------------------------------ list

    @Test
    public void theRefundListShowsNewestFirstWithThePolicyAndFiltersByStatus() throws Exception {
        int id = paidPolicy("ANNUAL", "12000.00");
        Map<String, Object> first = refundOf(request("bill1", id, "100.00", "First"));
        Map<String, Object> second = refundOf(request("bill1", id, "6000.00", "Second"));
        Map<String, Object> third = refundOf(request("bill1", id, "200.00", "Third"));
        refundOf(issue("bill1", idOf(first)));

        Map<String, Object> all = f.ok("aud1", "billing", "refunds");
        List<Object> rows = PolicyFixture.list(all.get("rows"));
        int a = -1;
        int b = -1;
        int c = -1;
        for (int i = 0; i < rows.size(); i++) {
            int rid = PolicyFixture.intOf(PolicyFixture.map(rows.get(i)).get("refundId"));
            if (rid == idOf(first)) {
                a = i;
            } else if (rid == idOf(second)) {
                b = i;
            } else if (rid == idOf(third)) {
                c = i;
            }
        }
        assertTrue("all three are listed", a >= 0 && b >= 0 && c >= 0);
        assertTrue("newest first", c < b && b < a);
        Map<String, Object> row = PolicyFixture.map(rows.get(c));
        assertEquals(f.policyNo(id), row.get("policyNo"));
        assertEquals("200.00", row.get("amount"));
        assertEquals("Third", row.get("reasonText"));
        assertEquals("bill1", row.get("requestedBy"));
        assertEquals(rows.size(), PolicyFixture.intOf(all.get("count")));
        assertEquals(Boolean.FALSE, all.get("truncated"));

        String[] statuses = { "PENDING", "APPROVED", "REJECTED", "ISSUED" };
        for (int i = 0; i < statuses.length; i++) {
            Map<String, Object> d = f.ok("bill1", "billing", "refunds", "status", statuses[i]);
            List<Object> filtered = PolicyFixture.list(d.get("rows"));
            for (int k = 0; k < filtered.size(); k++) {
                assertEquals(statuses[i], PolicyFixture.map(filtered.get(k)).get("statusCode"));
            }
        }
        List<Object> issuedRows = PolicyFixture.list(f.ok("bill1", "billing", "refunds", "status", "ISSUED").get("rows"));
        assertTrue(issuedRows.size() >= 1);
        List<Object> pendingRows = PolicyFixture.list(f.ok("bill1", "billing", "refunds", "status", "PENDING").get("rows"));
        boolean found = false;
        for (int k = 0; k < pendingRows.size(); k++) {
            found |= PolicyFixture.intOf(PolicyFixture.map(pendingRows.get(k)).get("refundId")) == idOf(second);
        }
        assertTrue(found);
    }

    @Test
    public void theRefundListHonoursTheLimitAndRefusesABadStatus() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        refundOf(request("bill1", id, "1.00", "One"));
        refundOf(request("bill1", id, "2.00", "Two"));
        refundOf(request("bill1", id, "3.00", "Three"));
        Map<String, Object> d = f.ok("bill1", "billing", "refunds", "limit", n(2));
        assertEquals(2, PolicyFixture.list(d.get("rows")).size());
        assertEquals(Boolean.TRUE, d.get("truncated"));
        assertEquals(2, PolicyFixture.intOf(d.get("limit")));
        assertEquals("Not an allowed value", PolicyFixture.fieldsOf(f.call("bill1", "billing", "refunds", "status",
                "DONE")).get("status"));
        // A limit outside the allowed range is not an error: the list falls back to the configured maximum.
        Map<String, Object> fallback = f.ok("bill1", "billing", "refunds", "limit", n(0));
        assertTrue(PolicyFixture.intOf(fallback.get("limit")) > 2);
    }

    @Test
    public void theRefundListNeedsTheViewPermissionAndASession() throws Exception {
        assertEquals("OK", PolicyFixture.code(f.call("agent1", "billing", "refunds")));
        assertEquals("OK", PolicyFixture.code(f.call("uw1", "billing", "refunds")));
        assertDenied("adj1", "refunds", "BILLING_VIEW");
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("billing", "refunds", "{}", null)));
    }

    @Test
    public void theAccountListsTheRefundsOfThePolicyInOrder() throws Exception {
        int id = paidPolicy("ANNUAL", "700.00");
        Map<String, Object> one = refundOf(request("bill1", id, "10.00", "One"));
        Map<String, Object> two = refundOf(request("bill1", id, "20.00", "Two"));
        Map<String, Object> account = PolicyFixture.data(f.call("aud1", "billing", "account", "policyId", n(id)));
        List<Object> refunds = PolicyFixture.list(account.get("refunds"));
        assertEquals(2, refunds.size());
        assertEquals(idOf(one), PolicyFixture.intOf(PolicyFixture.map(refunds.get(0)).get("refundId")));
        assertEquals(idOf(two), PolicyFixture.intOf(PolicyFixture.map(refunds.get(1)).get("refundId")));
        assertEquals("20.00", PolicyFixture.map(refunds.get(1)).get("amount"));
    }
}
