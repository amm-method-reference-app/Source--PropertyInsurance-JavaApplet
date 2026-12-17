package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.fields;
import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.money;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/** Reserves and payments: approval thresholds, separation of duties, limits, 1099 flag, voids and the ledger. */
public class ClaimMoneyTest {
    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("claimmoney");
    }

    private Map<String, Object> reserveCall(String user, int claimId, String amount) {
        return f.call(user, "claim", "reserve", "claimId", Integer.valueOf(claimId), "amount", amount, "reason",
                "Test reserve");
    }

    private Map<String, Object> decideReserve(String user, Object reserveId, boolean approve) {
        return f.call(user, "claim", "reserveDecide", "reserveId", reserveId, "approve", Boolean.valueOf(approve),
                "note", "checked");
    }

    private Map<String, Object> decidePayment(String user, Object paymentId, boolean approve) {
        return f.call(user, "claim", "paymentDecide", "paymentId", paymentId, "approve", Boolean.valueOf(approve));
    }

    private String paymentStatus(int paymentId) throws Exception {
        return (String) f.scalar("SELECT STATUS_CODE FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", Integer.valueOf(paymentId));
    }

    private long ledger(int claimId, String type) throws Exception {
        return f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE CLAIM_ID = ? AND ENTRY_TYPE = ?",
                Integer.valueOf(claimId), type);
    }

    // ------------------------------------------------------------------ reserves

    @Test
    public void reserveAtTheApprovalLimitIsApprovedAtOnce() throws Exception {
        int claimId = f.assigned("60000.00");
        Map<String, Object> data = ok(reserveCall("adj1", claimId, "50000.00"));
        Map<String, Object> reserve = map(data.get("reserve"));
        assertEquals("APPROVED", reserve.get("statusCode"));
        assertEquals("50000.00", reserve.get("reserveAmt"));
        assertEquals("adj1", reserve.get("requestedBy"));
        assertEquals("adj1", reserve.get("decidedBy"));
        assertEquals("50000.00", map(data.get("claim")).get("totalReserve"));
        assertEquals("50000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals(1, f.auditCount("claim/reserve", "SUCCESS", "RESERVE", reserve.get("reserveId")));
        assertTrue(String.valueOf(f.row("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'claim/reserve'")
                .get("detail")).contains("50000.00"));
    }

    @Test
    public void reserveJustAboveTheLimitWaitsForAnotherUser() throws Exception {
        int claimId = f.assigned("60000.00");
        Map<String, Object> data = ok(reserveCall("adj1", claimId, "50000.01"));
        Map<String, Object> reserve = map(data.get("reserve"));
        assertEquals("PENDING", reserve.get("statusCode"));
        assertNull(reserve.get("decidedBy"));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_RESERVE"));

        // a second request while one is waiting is refused
        Map<String, Object> second = reserveCall("adj1", claimId, "100.00");
        assertEquals("E_STATE", TestEnv.codeOf(second));
        assertEquals(409, httpStatus(second));

        // the requester cannot be the approver, and a user without CLAIM_APPROVE is stopped at the door
        assertEquals("E_DENIED", TestEnv.codeOf(decideReserve("adj1", reserve.get("reserveId"), true)));
        ok(decideReserve("mgr1", reserve.get("reserveId"), true));
        assertEquals("50000.01", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals("mgr1", f.scalar("SELECT DECIDED_BY FROM CLAIM_RESERVE WHERE RESERVE_ID = ?", reserve.get("reserveId")));
        assertEquals(1, f.auditCount("claim/reserveDecide", "SUCCESS", "RESERVE", reserve.get("reserveId")));
    }

    @Test
    public void aManagerCannotApproveTheirOwnReserveRequest() throws Exception {
        int claimId = f.assigned("60000.00");
        Map<String, Object> reserve = map(ok(reserveCall("mgr1", claimId, "75000.00")).get("reserve"));
        assertEquals("PENDING", reserve.get("statusCode"));
        Map<String, Object> own = decideReserve("mgr1", reserve.get("reserveId"), true);
        assertEquals("E_DENIED", TestEnv.codeOf(own));
        assertEquals(403, httpStatus(own));
        assertTrue(message(own), message(own).contains("different user"));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE RESERVE_ID = ?",
                reserve.get("reserveId")));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        ok(decideReserve("mgr2", reserve.get("reserveId"), true));
        assertEquals("75000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
    }

    @Test
    public void aRejectedReserveLeavesTheTotalAndAllowsANewRequest() throws Exception {
        int claimId = f.assigned("60000.00");
        f.approvedReserve(claimId, "20000.00");
        Map<String, Object> reserve = map(ok(reserveCall("adj1", claimId, "90000.00")).get("reserve"));
        Map<String, Object> decided = ok(decideReserve("mgr1", reserve.get("reserveId"), false));
        assertEquals("REJECTED", map(decided.get("reserve")).get("statusCode"));
        assertEquals("20000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals("REJECTED", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE RESERVE_ID = ?",
                reserve.get("reserveId")));
        // already decided
        assertEquals("E_STATE", TestEnv.codeOf(decideReserve("mgr2", reserve.get("reserveId"), true)));
        // and a new request is possible again; an approved reserve replaces the total
        ok(reserveCall("adj1", claimId, "30000.00"));
        assertEquals("30000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
    }

    @Test
    public void reserveApprovalLimitComesFromTheSetting() throws Exception {
        f.setConfig("RESERVE_APPROVAL_LIMIT", "1000.00");
        int claimId = f.assigned("5000.00");
        assertEquals("APPROVED", map(ok(reserveCall("adj1", claimId, "1000.00")).get("reserve")).get("statusCode"));
        assertEquals("PENDING", map(ok(reserveCall("adj1", claimId, "1000.01")).get("reserve")).get("statusCode"));
    }

    @Test
    public void reserveIsCappedAtTwiceTheCoverageLimit() throws Exception {
        int claimId = f.assigned("60000.00");
        Map<String, Object> e = reserveCall("adj1", claimId, "600000.01");
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        assertTrue(String.valueOf(fields(e).get("amount")), String.valueOf(fields(e).get("amount")).contains("600000.00"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE"));
        // exactly twice the limit is accepted (it needs approval)
        assertEquals("PENDING", map(ok(reserveCall("adj1", claimId, "600000.00")).get("reserve")).get("statusCode"));
    }

    @Test
    public void reserveValidationNamesTheField() throws Exception {
        int claimId = f.assigned("60000.00");
        Map<String, Object> none = f.call("adj1", "claim", "reserve", "claimId", Integer.valueOf(claimId));
        assertEquals("E_VALIDATION", TestEnv.codeOf(none));
        assertEquals("Required", fields(none).get("amount"));
        assertEquals("Required", fields(none).get("reason"));
        assertEquals("Must be at least 0.00", fields(reserveCall("adj1", claimId, "-1.00")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected", fields(reserveCall("adj1", claimId, "1.234")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected", fields(reserveCall("adj1", claimId, "lots")).get("amount"));
        Map<String, Object> noApprove = f.call("mgr1", "claim", "reserveDecide", "reserveId", "1");
        assertEquals("Required", fields(noApprove).get("approve"));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(decideReserve("mgr1", "99999", true)));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(reserveCall("adj1", 99999, "10.00")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE"));
    }

    @Test
    public void reserveIsRefusedBeforeAssignmentAndOnDeniedOrClosedClaims() throws Exception {
        int fnol = f.fnol("5000.00");
        Map<String, Object> early = reserveCall("adj1", fnol, "100.00");
        assertEquals("E_STATE", TestEnv.codeOf(early));
        assertTrue(message(early).contains("FNOL"));
        int claimId = f.assigned("5000.00");
        ok(f.call("adj1", "claim", "status", "claimId", Integer.valueOf(claimId), "toStatus", "DENIED", "note",
                "Not covered", "rowVersion", Integer.valueOf(f.rowVersion(claimId))));
        assertEquals("E_STATE", TestEnv.codeOf(reserveCall("adj1", claimId, "100.00")));
    }

    // ------------------------------------------------------------------ payments

    @Test
    public void paymentAtTheApprovalLimitIsApprovedPostedAndTotalled() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        Map<String, Object> data = ok(f.payCall("adj1", claimId, "10000.00", "INSURED", "INDEMNITY"));
        Map<String, Object> payment = map(data.get("payment"));
        assertEquals("APPROVED", payment.get("statusCode"));
        assertTrue(String.valueOf(payment.get("paymentNo")).matches("CP\\d{8}"));
        assertEquals("10000.00", payment.get("paymentAmt"));
        assertEquals("adj1", payment.get("decidedBy"));
        assertEquals("10000.00", map(data.get("claim")).get("totalPaid"));
        assertEquals("10000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        Map<String, Object> entry = f.row("SELECT AMOUNT, REF_NO, CREATED_BY, POLICY_ID FROM LEDGER_ENTRY "
                + "WHERE CLAIM_ID = ? AND ENTRY_TYPE = 'CLAIM_PAYMENT'", Integer.valueOf(claimId));
        assertEquals("10000.00", money(entry.get("amount")));
        assertEquals(payment.get("paymentNo"), entry.get("refNo"));
        assertEquals("adj1", entry.get("createdBy"));
        assertEquals(f.policyId, id(entry.get("policyId")));
        assertEquals(1, f.auditCount("claim/payment", "SUCCESS", "PAYMENT", payment.get("paymentId")));
    }

    @Test
    public void paymentJustAboveTheLimitWaitsAndMovesNoMoney() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        Map<String, Object> data = ok(f.payCall("adj1", claimId, "10000.01", "INSURED", "INDEMNITY"));
        Map<String, Object> payment = map(data.get("payment"));
        assertEquals("PENDING", payment.get("statusCode"));
        assertNull(payment.get("decidedBy"));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(0, ledger(claimId, "CLAIM_PAYMENT"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));

        Map<String, Object> approved = ok(decidePayment("mgr1", payment.get("paymentId"), true));
        assertEquals("APPROVED", map(approved.get("payment")).get("statusCode"));
        assertEquals("mgr1", map(approved.get("payment")).get("decidedBy"));
        assertEquals("10000.01", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(1, ledger(claimId, "CLAIM_PAYMENT"));
        assertEquals("mgr1", f.scalar("SELECT CREATED_BY FROM LEDGER_ENTRY WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(1, f.auditCount("claim/paymentDecide", "SUCCESS", "PAYMENT", payment.get("paymentId")));
    }

    @Test
    public void paymentApprovalLimitComesFromTheSetting() throws Exception {
        f.setConfig("PAYMENT_APPROVAL_LIMIT", "500.00");
        int claimId = f.reserved("30000.00", "30000.00");
        assertEquals("APPROVED", map(ok(f.payCall("adj1", claimId, "500.00", "INSURED", "INDEMNITY")).get("payment"))
                .get("statusCode"));
        assertEquals("PENDING", map(ok(f.payCall("adj1", claimId, "500.01", "INSURED", "INDEMNITY")).get("payment"))
                .get("statusCode"));
    }

    @Test
    public void aPaymentCannotBeApprovedByItsRequesterOrWithoutThePermission() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        Object paymentId = map(ok(f.payCall("mgr1", claimId, "15000.00", "INSURED", "INDEMNITY")).get("payment"))
                .get("paymentId");
        Map<String, Object> own = decidePayment("mgr1", paymentId, true);
        assertEquals("E_DENIED", TestEnv.codeOf(own));
        assertTrue(message(own).contains("different user"));
        Map<String, Object> noPerm = decidePayment("adj2", paymentId, true);
        assertEquals("E_DENIED", TestEnv.codeOf(noPerm));
        assertTrue(message(noPerm).contains("CLAIM_APPROVE"));
        assertEquals(1, f.auditCount("claim/paymentDecide", "DENIED"));
        assertEquals("PENDING", paymentStatus(id(paymentId)));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_PAID"));
        ok(decidePayment("mgr2", paymentId, true));
        assertEquals("15000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        // deciding twice is a state error
        assertEquals("E_STATE", TestEnv.codeOf(decidePayment("mgr2", paymentId, true)));
    }

    @Test
    public void aRejectedPaymentIsVoidedWithoutMovingMoney() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        Object paymentId = map(ok(f.payCall("adj1", claimId, "12000.00", "INSURED", "INDEMNITY")).get("payment"))
                .get("paymentId");
        Map<String, Object> data = ok(decidePayment("mgr1", paymentId, false));
        assertEquals("VOIDED", map(data.get("payment")).get("statusCode"));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(0, ledger(claimId, "CLAIM_PAYMENT"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(1, f.auditCount("claim/paymentDecide", "SUCCESS"));
        // a rejected payment frees its share of the reserve
        ok(f.payCall("adj1", claimId, "10000.00", "INSURED", "INDEMNITY"));
        ok(f.payCall("adj1", claimId, "10000.00", "INSURED", "INDEMNITY"));
        ok(f.payCall("adj1", claimId, "10000.00", "INSURED", "INDEMNITY"));
        assertEquals("30000.00", f.claimMoney(claimId, "TOTAL_PAID"));
    }

    @Test
    public void indemnityCannotPassTheReserve() throws Exception {
        int claimId = f.reserved("5000.00", "5000.00");
        Map<String, Object> over = f.payCall("adj1", claimId, "5000.01", "INSURED", "INDEMNITY");
        assertEquals("E_LIMIT", TestEnv.codeOf(over));
        assertEquals(409, httpStatus(over));
        assertTrue(message(over), message(over).contains("outstanding reserve of 5000.00"));
        assertEquals(1, f.auditCount("claim/payment", "FAILURE"));
        ok(f.payCall("adj1", claimId, "3000.00", "INSURED", "INDEMNITY"));
        Map<String, Object> second = f.payCall("adj1", claimId, "2000.01", "INSURED", "INDEMNITY");
        assertEquals("E_LIMIT", TestEnv.codeOf(second));
        assertTrue(message(second), message(second).contains("outstanding reserve of 2000.00"));
        ok(f.payCall("adj1", claimId, "2000.00", "INSURED", "INDEMNITY"));
        Map<String, Object> none = f.payCall("adj1", claimId, "0.01", "INSURED", "INDEMNITY");
        assertEquals("E_LIMIT", TestEnv.codeOf(none));
        assertTrue(message(none).contains("0.00"));
        assertEquals("5000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(2, f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    @Test
    public void pendingPaymentsCountAgainstTheReserve() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        ok(f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY"));
        ok(f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY"));
        assertEquals("E_LIMIT", TestEnv.codeOf(f.payCall("adj1", claimId, "0.01", "INSURED", "INDEMNITY")));
    }

    @Test
    public void approvingRechecksTheReserve() throws Exception {
        int claimId = f.reserved("30000.00", "20000.00");
        Object paymentId = map(ok(f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY")).get("payment"))
                .get("paymentId");
        // the reserve is lowered while the payment waits
        ok(reserveCall("adj1", claimId, "10000.00"));
        Map<String, Object> e = decidePayment("mgr1", paymentId, true);
        assertEquals("E_LIMIT", TestEnv.codeOf(e));
        assertEquals("PENDING", paymentStatus(id(paymentId)));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(0, ledger(claimId, "CLAIM_PAYMENT"));
        ok(decidePayment("mgr1", paymentId, false));
        assertEquals("VOIDED", paymentStatus(id(paymentId)));
    }

    @Test
    public void indemnityCannotPassTheCoverageLimit() throws Exception {
        f.setCoverageLimit(f.policyId, "DWELL", "20000.00");
        int claimId = f.reserved("30000.00", "30000.00");
        ok(f.payCall("adj1", claimId, "10000.00", "INSURED", "INDEMNITY"));
        ok(f.payCall("adj1", claimId, "10000.00", "INSURED", "INDEMNITY"));
        Map<String, Object> e = f.payCall("adj1", claimId, "0.01", "INSURED", "INDEMNITY");
        assertEquals("E_LIMIT", TestEnv.codeOf(e));
        assertTrue(message(e), message(e).contains("DWELL limit of 20000.00"));
        // expense payments are not part of the indemnity limit
        ok(f.payCall("adj1", claimId, "250.00", "VENDOR", "EXPENSE"));
        assertEquals("20250.00", f.claimMoney(claimId, "TOTAL_PAID"));
    }

    @Test
    public void paymentFailsWhenThePolicyHasNoCoverageForTheLoss() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        f.exec("DELETE FROM POLICY_COVERAGE WHERE POLICY_ID = ? AND COVERAGE_CODE = 'DWELL'",
                Integer.valueOf(f.policyId));
        Map<String, Object> e = f.payCall("adj1", claimId, "100.00", "INSURED", "INDEMNITY");
        assertEquals("E_LIMIT", TestEnv.codeOf(e));
        assertTrue(message(e).contains("DWELL"));
    }

    @Test
    public void expensePaymentsNeedNoReserve() throws Exception {
        int claimId = f.assigned("5000.00");
        Map<String, Object> data = ok(f.payCall("adj1", claimId, "400.00", "VENDOR", "EXPENSE"));
        assertEquals("APPROVED", map(data.get("payment")).get("statusCode"));
        assertEquals("400.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals("E_LIMIT", TestEnv.codeOf(f.payCall("adj1", claimId, "400.00", "INSURED", "INDEMNITY")));
    }

    @Test
    public void paymentsAreRefusedOnFnolDeniedAndClosedClaims() throws Exception {
        int fnol = f.fnol("5000.00");
        Map<String, Object> early = f.payCall("adj1", fnol, "10.00", "INSURED", "EXPENSE");
        assertEquals("E_STATE", TestEnv.codeOf(early));
        assertTrue(message(early).contains("FNOL"));
        int denied = f.assigned("5000.00");
        ok(f.call("adj1", "claim", "status", "claimId", Integer.valueOf(denied), "toStatus", "DENIED", "note", "No cover",
                "rowVersion", Integer.valueOf(f.rowVersion(denied))));
        assertEquals("E_STATE", TestEnv.codeOf(f.payCall("adj1", denied, "10.00", "INSURED", "EXPENSE")));
        int closed = f.assigned("5000.00");
        ok(f.call("adj1", "claim", "status", "claimId", Integer.valueOf(closed), "toStatus", "CLOSED", "note", "Done",
                "rowVersion", Integer.valueOf(f.rowVersion(closed))));
        assertEquals("E_STATE", TestEnv.codeOf(f.payCall("adj1", closed, "10.00", "INSURED", "EXPENSE")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT"));
    }

    @Test
    public void paymentValidationNamesTheField() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        Map<String, Object> none = f.call("adj1", "claim", "payment", "claimId", Integer.valueOf(claimId));
        assertEquals("E_VALIDATION", TestEnv.codeOf(none));
        assertEquals("Required", fields(none).get("payeeName"));
        assertEquals("Required", fields(none).get("payeeType"));
        assertEquals("Required", fields(none).get("paymentType"));
        assertEquals("Required", fields(none).get("amount"));
        assertEquals("Must be at least 0.01", fields(f.payCall("adj1", claimId, "0.00", "INSURED", "INDEMNITY")).get("amount"));
        assertEquals("Must be at least 0.01", fields(f.payCall("adj1", claimId, "-5.00", "INSURED", "INDEMNITY")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected",
                fields(f.payCall("adj1", claimId, "1.001", "INSURED", "INDEMNITY")).get("amount"));
        assertEquals("Not an allowed value", fields(f.payCall("adj1", claimId, "1.00", "NEIGHBOUR", "INDEMNITY")).get("payeeType"));
        assertEquals("Not an allowed value", fields(f.payCall("adj1", claimId, "1.00", "INSURED", "GIFT")).get("paymentType"));
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 81; i++) {
            longName.append('n');
        }
        Map<String, Object> e = f.call("adj1", "claim", "payment", "claimId", Integer.valueOf(claimId), "payeeName",
                longName.toString(), "payeeType", "INSURED", "paymentType", "INDEMNITY", "amount", "1.00");
        assertEquals("At most 80 characters", fields(e).get("payeeName"));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.payCall("adj1", 99999, "1.00", "INSURED", "INDEMNITY")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT"));
    }

    @Test
    public void form1099IsFlaggedForNonInsuredPayeesAtOrAboveTheThreshold() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        String[][] cases = {{"VENDOR", "600.00", "1"}, {"VENDOR", "599.99", "0"}, {"ATTORNEY", "600.01", "1"},
            {"CONTRACTOR", "5000.00", "1"}, {"INSURED", "5000.00", "0"}, {"INSURED", "600.00", "0"}};
        for (int i = 0; i < cases.length; i++) {
            Map<String, Object> p = map(ok(f.payCall("adj1", claimId, cases[i][1], cases[i][0], "INDEMNITY")).get("payment"));
            assertEquals(cases[i][0] + " " + cases[i][1], Integer.parseInt(cases[i][2]),
                    id(f.scalar("SELECT FORM_1099_FLAG FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", p.get("paymentId"))));
        }
    }

    @Test
    public void form1099ThresholdComesFromTheSetting() throws Exception {
        f.setConfig("FORM_1099_THRESHOLD", "100.00");
        int claimId = f.reserved("30000.00", "30000.00");
        Map<String, Object> p = map(ok(f.payCall("adj1", claimId, "100.00", "VENDOR", "EXPENSE")).get("payment"));
        assertEquals(1, id(f.scalar("SELECT FORM_1099_FLAG FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", p.get("paymentId"))));
    }

    // ------------------------------------------------------------------ void

    @Test
    public void voidingAnApprovedPaymentReversesTotalsAndPostsToTheLedger() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        int paymentId = f.pay(claimId, "8000.00");
        f.pay(claimId, "2000.00");
        assertEquals("10000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        Map<String, Object> data = ok(f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId),
                "reason", "Issued to the wrong payee"));
        assertEquals("VOIDED", map(data.get("payment")).get("statusCode"));
        assertEquals("2000.00", map(data.get("claim")).get("totalPaid"));
        assertEquals("2000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        Map<String, Object> entry = f.row("SELECT AMOUNT, REF_NO, CREATED_BY FROM LEDGER_ENTRY WHERE CLAIM_ID = ? "
                + "AND ENTRY_TYPE = 'CLAIM_VOID'", Integer.valueOf(claimId));
        assertEquals("8000.00", money(entry.get("amount")));
        assertEquals(f.scalar("SELECT PAYMENT_NO FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", Integer.valueOf(paymentId)),
                entry.get("refNo"));
        assertEquals("mgr1", entry.get("createdBy"));
        assertEquals(1, f.auditCount("claim/paymentVoid", "SUCCESS", "PAYMENT", Integer.valueOf(paymentId)));
        assertTrue(String.valueOf(f.row("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'claim/paymentVoid'").get("detail"))
                .contains("Issued to the wrong payee"));
        // the voided amount can be paid again
        f.pay(claimId, "8000.00");
        assertEquals("10000.00", f.claimMoney(claimId, "TOTAL_PAID"));
    }

    @Test
    public void onlyAnApprovedPaymentCanBeVoided() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        int approved = f.pay(claimId, "100.00");
        ok(f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(approved), "reason", "first"));
        Map<String, Object> again = f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(approved), "reason",
                "second");
        assertEquals("E_STATE", TestEnv.codeOf(again));
        assertTrue(message(again).contains("VOIDED"));
        Object pending = map(ok(f.payCall("adj1", claimId, "12000.00", "INSURED", "INDEMNITY")).get("payment")).get("paymentId");
        Map<String, Object> notYet = f.call("mgr1", "claim", "paymentVoid", "paymentId", pending, "reason", "too early");
        assertEquals("E_STATE", TestEnv.codeOf(notYet));
        assertTrue(message(notYet).contains("PENDING"));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(1, ledger(claimId, "CLAIM_VOID"));
    }

    @Test
    public void voidNeedsAReasonAndThePermission() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        int paymentId = f.pay(claimId, "100.00");
        Map<String, Object> noReason = f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId));
        assertEquals("E_VALIDATION", TestEnv.codeOf(noReason));
        assertEquals("Required", fields(noReason).get("reason"));
        Map<String, Object> denied = f.call("adj1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId),
                "reason", "x");
        assertEquals("E_DENIED", TestEnv.codeOf(denied));
        assertTrue(message(denied).contains("CLAIM_APPROVE"));
        assertEquals(1, f.auditCount("claim/paymentVoid", "DENIED"));
        assertEquals("APPROVED", paymentStatus(paymentId));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("mgr1", "claim", "paymentVoid", "paymentId", "99999", "reason",
                "x")));
    }

    // ------------------------------------------------------------------ money on the wire and in the claim file

    @Test
    public void claimFileShowsReservesPaymentsAndTheOutstandingAmount() throws Exception {
        int claimId = f.reserved("30000.00", "20000.00");
        f.pay(claimId, "4000.00");
        Map<String, Object> data = ok(f.call("aud1", "claim", "get", "claimId", Integer.valueOf(claimId)));
        List<Map<String, Object>> reserves = ClaimFixture.list(data.get("reserves"));
        List<Map<String, Object>> payments = ClaimFixture.list(data.get("payments"));
        assertEquals(1, reserves.size());
        assertEquals(1, payments.size());
        assertEquals("20000.00", reserves.get(0).get("reserveAmt"));
        assertEquals("4000.00", payments.get(0).get("paymentAmt"));
        assertEquals("16000.00", data.get("outstanding"));
        assertEquals("20000.00", map(data.get("claim")).get("totalReserve"));
        assertEquals("4000.00", map(data.get("claim")).get("totalPaid"));
        assertNotNull(data.get("history"));
        assertFalse(String.valueOf(data).contains("E+"));
    }

    @Test
    public void everyMoneyActionWritesAnAuditRowWithoutSecrets() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        int paymentId = f.payApproved(claimId, "12000.00");
        ok(f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId), "reason", "audit check"));
        String[] actions = {"claim/reserve", "claim/payment", "claim/paymentDecide", "claim/paymentVoid"};
        for (int i = 0; i < actions.length; i++) {
            assertTrue(actions[i], f.auditCount(actions[i], "SUCCESS") >= 1);
        }
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE DETAIL LIKE ?", "%" + ClaimFixture.PW + "%"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE DETAIL LIKE ?", "%" + f.token("mgr1") + "%"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE LIKE 'claim/%' AND "
                + "(ENTITY_TYPE IS NULL OR ENTITY_ID IS NULL OR USERNAME IS NULL)"));
    }
}
