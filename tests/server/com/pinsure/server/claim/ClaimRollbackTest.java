package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/**
 * A payment, an approval or a void changes the payment row, the claim totals, the ledger and the loss cessions in one
 * transaction. Each test injects a failure at a step inside that transaction and checks that nothing is left behind.
 */
public class ClaimRollbackTest {
    private ClaimFixture f;
    private int claimId;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("claimrollback");
        claimId = f.reserved("200000.00", "200000.00");
    }

    /** The state that a payment, an approval or a void may change. */
    private String snapshot() throws Exception {
        return f.claimMoney(claimId, "TOTAL_PAID") + "|" + f.claimMoney(claimId, "TOTAL_RESERVE") + "|"
                + f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ?", Integer.valueOf(claimId)) + "|"
                + f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? AND STATUS_CODE = 'APPROVED'",
                        Integer.valueOf(claimId)) + "|"
                + f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? AND STATUS_CODE = 'PENDING'",
                        Integer.valueOf(claimId)) + "|"
                + f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? AND STATUS_CODE = 'VOIDED'",
                        Integer.valueOf(claimId)) + "|"
                + f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE CLAIM_ID = ?", Integer.valueOf(claimId)) + "|"
                + f.count("SELECT COUNT(*) FROM CESSION WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
    }

    private void assertInternalFailure(Map<String, Object> e, String action, String failPoint) throws Exception {
        assertEquals(failPoint, "E_INTERNAL", TestEnv.codeOf(e));
        assertEquals(failPoint, 500, httpStatus(e));
        assertTrue(failPoint, ClaimFixture.message(e).startsWith("An internal error occurred."));
        assertEquals(failPoint, 1, f.auditCount(action, "FAILURE"));
        assertEquals(failPoint, "internal error", f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = ? "
                + "AND OUTCOME = 'FAILURE'", action));
        assertEquals(failPoint, 1, f.count("SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = ?", action));
        assertEquals(failPoint, 0, f.auditCount(action, "SUCCESS"));
    }

    // ------------------------------------------------------------------ payment

    @Test
    public void anImmediatePaymentLeavesNothingWhenAnyStepFails() throws Exception {
        String[] points = {"claim.payment.afterInsert", "claim.payment.afterTotals", "claim.payment.afterLedger",
            "claim.payment.afterCession"};
        String before = snapshot();
        for (int i = 0; i < points.length; i++) {
            f.t.env.injectFailure(points[i]);
            try {
                Map<String, Object> e = f.payCall("adj1", claimId, "4000.00", "INSURED", "INDEMNITY");
                assertEquals(points[i], "E_INTERNAL", TestEnv.codeOf(e));
                assertEquals(points[i], 500, httpStatus(e));
            } finally {
                f.t.env.clearFailures();
            }
            assertEquals(points[i], before, snapshot());
            assertEquals(points[i], "0.00", f.claimMoney(claimId, "TOTAL_PAID"));
            assertEquals(points[i], 0, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CLAIM_PAYMENT'"));
            assertEquals(points[i], 0, f.count("SELECT COUNT(*) FROM CESSION WHERE CESSION_TYPE = 'LOSS'"));
            assertEquals(points[i], 0, f.auditCount("claim/payment", "SUCCESS"));
            assertEquals(points[i], i + 1, f.auditCount("claim/payment", "FAILURE"));
            assertEquals(points[i], i + 1, f.count("SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'claim/payment'"));
        }
        // with no failure armed the same request works and posts exactly once
        ok(f.payCall("adj1", claimId, "4000.00", "INSURED", "INDEMNITY"));
        assertEquals("4000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CLAIM_PAYMENT'"));
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE CESSION_TYPE = 'LOSS'"));
        assertEquals(1, f.auditCount("claim/payment", "SUCCESS", "PAYMENT", f.scalar("SELECT PAYMENT_ID FROM CLAIM_PAYMENT")));
    }

    @Test
    public void aFailedPaymentReportsTheSingleFailureWithItsReference() throws Exception {
        f.t.env.injectFailure("claim.payment.afterLedger");
        Map<String, Object> e;
        try {
            e = f.payCall("adj1", claimId, "4000.00", "INSURED", "INDEMNITY");
        } finally {
            f.t.env.clearFailures();
        }
        assertInternalFailure(e, "claim/payment", "claim.payment.afterLedger");
        String corr = String.valueOf(e.get("correlationId"));
        assertTrue(ClaimFixture.message(e), ClaimFixture.message(e).contains(corr));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'claim/payment' "
                + "AND CORRELATION_ID = ?", corr));
    }

    @Test
    public void aFailureOnOnePaymentDoesNotDisturbEarlierOnes() throws Exception {
        int first = f.pay(claimId, "1000.00");
        String before = snapshot();
        f.t.env.injectFailure("claim.payment.afterCession");
        try {
            assertEquals("E_INTERNAL", TestEnv.codeOf(f.payCall("adj2", claimId, "2000.00", "VENDOR", "EXPENSE")));
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals(before, snapshot());
        assertEquals("1000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?",
                Integer.valueOf(first)));
        // the loss cession snapshot is still the one for 1000.00
        Map<String, Object> latest = f.row("SELECT BASIS_AMT FROM CESSION WHERE CLAIM_ID = ? ORDER BY CESSION_ID DESC "
                + "FETCH FIRST 1 ROWS ONLY", Integer.valueOf(claimId));
        assertEquals("1000.00", ClaimFixture.money(latest.get("basisAmt")));
    }

    // ------------------------------------------------------------------ approval of a pending payment

    @Test
    public void approvingAPendingPaymentLeavesItPendingWhenAStepFails() throws Exception {
        String[] points = {"claim.payment.afterTotals", "claim.payment.afterLedger", "claim.payment.afterCession"};
        Map<String, Object> pending = map(ok(f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY"))
                .get("payment"));
        assertEquals("PENDING", pending.get("statusCode"));
        Object paymentId = pending.get("paymentId");
        String before = snapshot();
        for (int i = 0; i < points.length; i++) {
            f.t.env.injectFailure(points[i]);
            try {
                Map<String, Object> e = f.call("mgr1", "claim", "paymentDecide", "paymentId", paymentId, "approve",
                        Boolean.TRUE);
                assertEquals(points[i], "E_INTERNAL", TestEnv.codeOf(e));
                assertEquals(points[i], 500, httpStatus(e));
            } finally {
                f.t.env.clearFailures();
            }
            assertEquals(points[i], before, snapshot());
            assertEquals(points[i], "PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?",
                    paymentId));
            assertNullDecider(paymentId, points[i]);
            assertEquals(points[i], 0, f.auditCount("claim/paymentDecide", "SUCCESS"));
        }
        assertEquals(3, f.auditCount("claim/paymentDecide", "FAILURE"));
        ok(f.call("mgr1", "claim", "paymentDecide", "paymentId", paymentId, "approve", Boolean.TRUE));
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", paymentId));
        assertEquals("15000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CLAIM_PAYMENT'"));
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE CESSION_TYPE = 'LOSS'"));
    }

    private void assertNullDecider(Object paymentId, String label) throws Exception {
        Map<String, Object> row = f.row("SELECT DECIDED_BY, DECIDED_AT FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?", paymentId);
        assertEquals(label, null, row.get("decidedBy"));
        assertEquals(label, null, row.get("decidedAt"));
    }

    // ------------------------------------------------------------------ void

    @Test
    public void voidingAPaymentLeavesItApprovedWhenAStepFails() throws Exception {
        int paymentId = f.pay(claimId, "6000.00");
        String before = snapshot();
        f.t.env.injectFailure("claim.void.afterTotals");
        try {
            Map<String, Object> e = f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId),
                    "reason", "Issued in error");
            assertInternalFailure(e, "claim/paymentVoid", "claim.void.afterTotals");
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals(before, snapshot());
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM CLAIM_PAYMENT WHERE PAYMENT_ID = ?",
                Integer.valueOf(paymentId)));
        assertEquals("6000.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CLAIM_VOID'"));
        // cession snapshots still show the 6000.00 paid
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        ok(f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId), "reason", "Issued in error"));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_PAID"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CLAIM_VOID'"));
        assertEquals(6, f.count("SELECT COUNT(*) FROM CESSION WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    // ------------------------------------------------------------------ a failure that is not injected

    @Test
    public void aRefusedPaymentRollsBackToo() throws Exception {
        // 200000.01 passes the field checks but is more than the 200000.00 reserve: E_LIMIT, nothing changes
        String before = snapshot();
        Map<String, Object> e = f.payCall("adj1", claimId, "200000.01", "INSURED", "INDEMNITY");
        assertEquals("E_LIMIT", TestEnv.codeOf(e));
        assertEquals(before, snapshot());
        assertEquals(0, f.auditCount("claim/payment", "SUCCESS"));
        assertEquals(1, f.auditCount("claim/payment", "FAILURE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'claim/payment'"));
        assertTrue(id(f.scalar("SELECT COUNT(*) FROM CLAIM")) == 1);
    }
}
