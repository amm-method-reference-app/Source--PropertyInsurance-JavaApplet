package com.pinsure.server.policy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.Ledger;

/**
 * Endorse, cancel, reinstate and renew through the policy module. Policies are created on 2026-06-01 (term to
 * 2027-06-01, 365 days) with the default premium: base 1336.37, tax 40.09, fee 25.00, total 1401.46, lines DWELL
 * 933.98, OTHSTR 32.69, PERSPROP 256.84, LOSSUSE 37.36, LIAB 74.72, MEDPAY 0.78, and new-business commission
 * 160.36 (12% of the base). Every test uses its own customer.
 */
public class PolicyLifecycleTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("policylife");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
        f.t.env.clearFailures();
    }

    @After
    public void restore() {
        f.t.env.clearFailures();
        f.setDate(2026, 6, 1);
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private void pay(int policyId, String amount) {
        f.ok("bill1", "billing", "pay", "policyId", n(policyId), "amount", amount, "methodCode", "CHECK", "paymentDate",
                "2026-06-01");
    }

    private Map<String, Object> endorse(String user, int id, String coverage, String limit, String date) {
        return f.call(user, "policy", "endorse", "policyId", n(id), "coverageCode", coverage, "newLimit", limit,
                "effectiveDate", date, "description", "Synthetic endorsement");
    }

    private Map<String, Object> cancel(int id, String date) {
        return f.call("uw1", "policy", "cancel", "policyId", n(id), "effectiveDate", date, "reason", "Insured request");
    }

    private Map<String, Object> reinstate(int id) {
        return f.call("uw1", "policy", "reinstate", "policyId", n(id), "reason", "Payment received");
    }

    private Object invoiceStatus(int id) throws Exception {
        return f.scalar("SELECT STATUS_CODE FROM INVOICE WHERE POLICY_ID = ? AND INSTALLMENT_NO = 1", n(id));
    }

    private Object amountDue(int id) throws Exception {
        return f.scalar("SELECT AMOUNT_DUE FROM INVOICE WHERE POLICY_ID = ? AND INSTALLMENT_NO = 1", n(id));
    }

    private List<Map<String, Object>> commission(int id) throws Exception {
        return f.rows("SELECT TXN_TYPE, BASIS_AMT, COMMISSION_AMT FROM COMMISSION_TXN WHERE POLICY_ID = ? "
                + "ORDER BY COMMISSION_ID", n(id));
    }

    /** An HO6 policy on a 60000 property with only a 50000 dwelling: the subtotal 116.75 sits under the 200.00 floor. */
    private int floorPolicy() throws Exception {
        Map<String, Object> body = f.freshQuoteBody(700, props("replacementValue", "60000.00"));
        body.put("policyType", "HO6");
        body.put("coverages", PolicyFixture.coverages("DWELL", "50000.00"));
        int id = f.quote(body);
        assertEquals("QUOTE", f.statusOf(id));
        f.bindDirect(id);
        return id;
    }

    // ------------------------------------------------------------------ endorse

    /**
     * Dwelling 300000 to 400000 from 2026-12-01: 182 of 365 days remain (share 0.498630). New full line premium
     * 933.98 x 400000 / 300000 = 1245.31; change (1245.31 - 933.98) x 0.498630 = 155.24. Subtotal 1336.37 + 155.24 =
     * 1491.61, tax 44.75, total 1561.36, so the premium change is 159.90.
     */
    @Test
    public void anIncreaseIsChargedProRataToTheInvoiceAndTheLedger() throws Exception {
        int id = f.freshActivePolicy();
        Map<String, Object> d = f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL",
                "newLimit", "400000.00", "effectiveDate", "2026-12-01", "description", "Higher dwelling limit");
        Map<String, Object> e = PolicyFixture.map(d.get("endorsement"));
        assertEquals(1, PolicyFixture.intOf(e.get("endorsementNo")));
        assertEquals("DWELL", e.get("coverageCode"));
        assertEquals("300000.00", e.get("oldLimit"));
        assertEquals("400000.00", e.get("newLimit"));
        assertEquals("159.90", e.get("premiumChange"));
        assertEquals("2026-12-01", e.get("effectiveDate"));
        Map<String, Object> pol = PolicyFixture.policyOf(d);
        assertEquals("1491.61", pol.get("basePremium"));
        assertEquals("44.75", pol.get("taxAmt"));
        assertEquals("25.00", pol.get("feeAmt"));
        assertEquals("1561.36", pol.get("totalPremium"));
        assertEquals("ACTIVE", pol.get("statusCode"));

        Map<String, Object> cov = f.row("SELECT LIMIT_AMT, PREMIUM_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "AND COVERAGE_CODE = 'DWELL'", n(id));
        PolicyFixture.assertMoney("400000.00", cov.get("limitAmt"));
        PolicyFixture.assertMoney("1089.22", cov.get("premiumAmt"));
        PolicyFixture.assertMoney("1561.36", amountDue(id));
        PolicyFixture.assertMoney("1561.36", f.ledger(id, Ledger.PREMIUM_BILLED));
        assertEquals(1, f.count("SELECT COUNT(*) FROM ENDORSEMENT WHERE POLICY_ID = ?", n(id)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'ENDORSE'", n(id)));
        assertEquals(1, f.auditFor("policy/endorse", "SUCCESS", id));
        assertEquals(1, f.auditFor("billing/adjust", "SUCCESS", id));
    }

    /** A reduction on an unpaid policy lowers the open invoice and the ledger: 778.32 new line, -77.62, total 1321.51. */
    @Test
    public void aReductionLowersTheOpenInvoiceAndNeedsNoRefund() throws Exception {
        int id = f.freshActivePolicy();
        Map<String, Object> d = f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL",
                "newLimit", "250000.00", "effectiveDate", "2026-12-01");
        assertEquals("-79.95", PolicyFixture.map(d.get("endorsement")).get("premiumChange"));
        assertEquals("1321.51", PolicyFixture.policyOf(d).get("totalPremium"));
        PolicyFixture.assertMoney("1321.51", amountDue(id));
        assertEquals("OPEN", invoiceStatus(id));
        PolicyFixture.assertMoney("1321.51", f.ledger(id, Ledger.PREMIUM_BILLED));
        assertEquals(0, f.count("SELECT COUNT(*) FROM REFUND WHERE POLICY_ID = ?", n(id)));
    }

    @Test
    public void aReductionAfterFullPaymentBecomesAnApprovedCreditRefund() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "1401.46");
        assertEquals("PAID", invoiceStatus(id));
        f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL", "newLimit", "250000.00",
                "effectiveDate", "2026-12-01");
        List<Map<String, Object>> refunds = f.rows("SELECT AMOUNT, STATUS_CODE, REASON_TEXT, REQUESTED_BY FROM REFUND "
                + "WHERE POLICY_ID = ?", n(id));
        assertEquals(1, refunds.size());
        PolicyFixture.assertMoney("79.95", refunds.get(0).get("amount"));
        assertEquals("APPROVED", refunds.get(0).get("statusCode"));
        assertTrue(String.valueOf(refunds.get(0).get("reasonText")).startsWith("Premium reduction credit"));
        assertEquals("agent1", refunds.get(0).get("requestedBy"));
        PolicyFixture.assertMoney("1321.51", amountDue(id));
        assertEquals("PAID", invoiceStatus(id));
        PolicyFixture.assertMoney("1321.51", f.ledger(id, Ledger.PREMIUM_BILLED));
    }

    /** From the first day of the term the whole line change applies: +311.33, base 1647.70, tax 49.43, total 1722.13. */
    @Test
    public void anEndorsementOnABoundPolicyFromTheFirstDayChargesTheFullChange() throws Exception {
        int id = f.quote(f.freshQuoteBody(700, null));
        f.exec("UPDATE POLICY SET EFFECTIVE_DATE = '2026-07-01', EXPIRATION_DATE = '2027-07-01' WHERE POLICY_ID = ?", n(id));
        f.bindDirect(id);
        assertEquals("BOUND", f.statusOf(id));
        Map<String, Object> d = f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL",
                "newLimit", "400000.00", "effectiveDate", "2026-07-01");
        assertEquals("320.67", PolicyFixture.map(d.get("endorsement")).get("premiumChange"));
        assertEquals("1647.70", PolicyFixture.policyOf(d).get("basePremium"));
        assertEquals("49.43", PolicyFixture.policyOf(d).get("taxAmt"));
        assertEquals("1722.13", PolicyFixture.policyOf(d).get("totalPremium"));
        assertEquals("BOUND", f.statusOf(id));
    }

    /**
     * HO6 with a 50000 dwelling: line 116.75, floor 200.00. To 60000 the line is 140.10 and the subtotal 140.10 is
     * still under the floor, so base 200.00 and the total 231.00 do not move (premium change 0.00). A second
     * endorsement to 120000 gives subtotal 280.20, tax 8.41, total 313.61 (+82.61) and the next endorsement number.
     */
    @Test
    public void theMinimumPremiumFloorHoldsAcrossEndorsements() throws Exception {
        int id = floorPolicy();
        assertEquals("231.00", PolicyFixture.map(f.ok("agent1", "policy", "get", "policyId", n(id)).get("policy"))
                .get("totalPremium"));
        Map<String, Object> first = f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL",
                "newLimit", "60000.00", "effectiveDate", "2026-06-01");
        assertEquals("0.00", PolicyFixture.map(first.get("endorsement")).get("premiumChange"));
        assertEquals("200.00", PolicyFixture.policyOf(first).get("basePremium"));
        assertEquals("231.00", PolicyFixture.policyOf(first).get("totalPremium"));
        PolicyFixture.assertMoney("140.10", f.scalar("SELECT PREMIUM_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "AND COVERAGE_CODE = 'DWELL'", n(id)));
        assertEquals(0, f.auditFor("billing/adjust", "SUCCESS", id));

        Map<String, Object> second = f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL",
                "newLimit", "120000.00", "effectiveDate", "2026-06-01");
        Map<String, Object> e2 = PolicyFixture.map(second.get("endorsement"));
        assertEquals(2, PolicyFixture.intOf(e2.get("endorsementNo")));
        assertEquals("82.61", e2.get("premiumChange"));
        assertEquals("280.20", PolicyFixture.policyOf(second).get("basePremium"));
        assertEquals("8.41", PolicyFixture.policyOf(second).get("taxAmt"));
        assertEquals("313.61", PolicyFixture.policyOf(second).get("totalPremium"));
        PolicyFixture.assertMoney("313.61", amountDue(id));
        PolicyFixture.assertMoney("313.61", f.ledger(id, Ledger.PREMIUM_BILLED));
    }

    @Test
    public void anEndorsementThatIsNotValidIsRefusedWithTheFieldNamedAndChangesNothing() throws Exception {
        int id = f.freshActivePolicy();
        Map<String, Object> unknown = endorse("agent1", id, "NOSUCH", "100000.00", "2026-12-01");
        assertEquals("E_VALIDATION", PolicyFixture.code(unknown));
        assertTrue(fields(unknown).containsKey("coverageCode"));

        Map<String, Object> tooHigh = endorse("agent1", id, "DWELL", "2000001.00", "2026-12-01");
        assertTrue(fields(tooHigh).containsKey("newLimit"));
        Map<String, Object> tooLow = endorse("agent1", id, "DWELL", "49999.00", "2026-12-01");
        assertTrue(fields(tooLow).containsKey("newLimit"));
        Map<String, Object> same = endorse("agent1", id, "DWELL", "300000.00", "2026-12-01");
        assertTrue(fields(same).containsKey("newLimit"));

        assertTrue(fields(endorse("agent1", id, "DWELL", "310000.00", "2026-05-31")).containsKey("effectiveDate"));
        assertTrue("the expiration date itself is outside the term",
                fields(endorse("agent1", id, "DWELL", "310000.00", "2027-06-01")).containsKey("effectiveDate"));
        assertTrue(fields(endorse("agent1", id, "DWELL", "310000.00", "not a date")).containsKey("effectiveDate"));

        Map<String, Object> empty = f.call("agent1", "policy", "endorse");
        assertTrue(fields(empty).containsKey("policyId"));
        assertTrue(fields(empty).containsKey("coverageCode"));
        assertTrue(fields(empty).containsKey("newLimit"));
        assertTrue(fields(empty).containsKey("effectiveDate"));

        assertEquals("E_NOT_FOUND", PolicyFixture.code(endorse("agent1", 987654, "DWELL", "310000.00", "2026-12-01")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM ENDORSEMENT WHERE POLICY_ID = ?", n(id)));
        PolicyFixture.assertMoney("1401.46", amountDue(id));
        PolicyFixture.assertMoney("1401.46", f.ledger(id, Ledger.PREMIUM_BILLED));
    }

    @Test
    public void onlyAnActiveOrBoundPolicyCanBeEndorsed() throws Exception {
        int quote = f.quote(f.freshQuoteBody());
        Map<String, Object> onQuote = endorse("agent1", quote, "DWELL", "310000.00", "2026-12-01");
        assertEquals("E_STATE", PolicyFixture.code(onQuote));
        assertEquals("Only an active or bound policy can be endorsed.", PolicyFixture.message(onQuote));

        int cancelled = f.freshActivePolicy();
        f.ok("uw1", "policy", "cancel", "policyId", n(cancelled), "effectiveDate", "2026-12-01", "reason", "Test");
        assertEquals("E_STATE", PolicyFixture.code(endorse("agent1", cancelled, "DWELL", "310000.00", "2026-12-02")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM ENDORSEMENT WHERE POLICY_ID IN (?, ?)", n(quote), n(cancelled)));
    }

    @Test
    public void endorseNeedsThePermissionAndADeniedAttemptIsAudited() throws Exception {
        int id = f.freshActivePolicy();
        long denied = f.auditCount("policy/endorse", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(endorse("aud1", id, "DWELL", "310000.00", "2026-12-01")));
        assertEquals("E_DENIED", PolicyFixture.code(endorse("bill1", id, "DWELL", "310000.00", "2026-12-01")));
        assertEquals(denied + 2, f.auditCount("policy/endorse", "DENIED"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM ENDORSEMENT WHERE POLICY_ID = ?", n(id)));
        // The underwriter holds POLICY_ENDORSE too.
        assertEquals("OK", PolicyFixture.code(endorse("uw1", id, "DWELL", "310000.00", "2026-12-01")));
    }

    @Test
    public void aFailureAfterTheEndorsementRowRollsEverythingBack() throws Exception {
        int id = f.freshActivePolicy();
        long failures = f.auditCount("policy/endorse", "FAILURE");
        long history = f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ?", n(id));
        f.t.env.injectFailure("policy.endorse.beforeBilling");
        Map<String, Object> env;
        try {
            env = endorse("agent1", id, "DWELL", "400000.00", "2026-12-01");
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals(0, f.count("SELECT COUNT(*) FROM ENDORSEMENT WHERE POLICY_ID = ?", n(id)));
        Map<String, Object> cov = f.row("SELECT LIMIT_AMT, PREMIUM_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "AND COVERAGE_CODE = 'DWELL'", n(id));
        PolicyFixture.assertMoney("300000.00", cov.get("limitAmt"));
        PolicyFixture.assertMoney("933.98", cov.get("premiumAmt"));
        Map<String, Object> pol = f.row("SELECT BASE_PREMIUM, TAX_AMT, TOTAL_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(id));
        PolicyFixture.assertMoney("1336.37", pol.get("basePremium"));
        PolicyFixture.assertMoney("40.09", pol.get("taxAmt"));
        PolicyFixture.assertMoney("1401.46", pol.get("totalPremium"));
        PolicyFixture.assertMoney("1401.46", amountDue(id));
        PolicyFixture.assertMoney("1401.46", f.ledger(id, Ledger.PREMIUM_BILLED));
        assertEquals(history, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ?", n(id)));
        assertEquals(0, f.auditFor("policy/endorse", "SUCCESS", id));
        assertEquals(failures + 1, f.auditCount("policy/endorse", "FAILURE"));
        // Without the injected failure the same request succeeds as endorsement number 1.
        Map<String, Object> retry = f.ok("agent1", "policy", "endorse", "policyId", n(id), "coverageCode", "DWELL",
                "newLimit", "400000.00", "effectiveDate", "2026-12-01");
        assertEquals(1, PolicyFixture.intOf(PolicyFixture.map(retry.get("endorsement")).get("endorsementNo")));
    }

    // ------------------------------------------------------------------ cancel

    /**
     * Unpaid policy cancelled 2026-12-01: 183 of 365 days elapsed (earned share 0.501370, unearned 0.498630). The
     * invoice is voided, there is no cash so no refund, and the commission is charged back by the unearned share:
     * basis -1336.37 x 0.498630 = -666.35, commission -160.36 x 0.498630 = -79.96.
     */
    @Test
    public void cancellingAnUnpaidPolicyVoidsTheInvoiceAndChargesBackTheUnearnedCommission() throws Exception {
        int id = f.freshActivePolicy();
        Map<String, Object> env = cancel(id, "2026-12-01");
        assertEquals("OK", PolicyFixture.code(env));
        Map<String, Object> d = PolicyFixture.data(env);
        assertEquals("CANCELLED", PolicyFixture.policyOf(d).get("statusCode"));
        assertEquals("2026-12-01", PolicyFixture.policyOf(d).get("cancelDate"));
        assertEquals("Insured request", PolicyFixture.policyOf(d).get("cancelReason"));
        assertTrue(d.containsKey("refund"));
        assertNull(d.get("refund"));
        assertEquals("CANCELLED", f.statusOf(id));
        assertEquals("VOID", invoiceStatus(id));

        List<Map<String, Object>> comm = commission(id);
        assertEquals(2, comm.size());
        assertEquals("NEW", comm.get(0).get("txnType"));
        assertEquals("CHARGEBACK", comm.get(1).get("txnType"));
        PolicyFixture.assertMoney("-666.35", comm.get(1).get("basisAmt"));
        PolicyFixture.assertMoney("-79.96", comm.get(1).get("commissionAmt"));

        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'CANCEL' "
                + "AND FROM_STATUS = 'ACTIVE' AND TO_STATUS = 'CANCELLED' AND USERNAME = 'uw1'", n(id)));
        assertEquals(1, f.auditFor("policy/cancel", "SUCCESS", id));
        assertEquals(1, f.auditFor("billing/cancelSettle", "SUCCESS", id));
    }

    /** Paid in full, cancelled at 183 of 365 days: earned 1401.46 x 0.501370 = 702.65, refund 698.81 left PENDING. */
    @Test
    public void cancellingAPaidPolicyRequestsAPendingRefundOfTheUnearnedPremium() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "1401.46");
        Map<String, Object> d = PolicyFixture.data(cancel(id, "2026-12-01"));
        Map<String, Object> refund = PolicyFixture.map(d.get("refund"));
        assertEquals("698.81", refund.get("amount"));
        assertEquals("PENDING", refund.get("statusCode"));
        assertEquals("uw1", refund.get("requestedBy"));
        assertTrue(String.valueOf(refund.get("reasonText")).startsWith("Cancellation refund: "));
        assertEquals("PAID", invoiceStatus(id));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/cancelSettle' "
                + "AND ENTITY_ID = ? AND DETAIL = ?", String.valueOf(id), "earned 702.65, refund 698.81"));
        // Nothing has been paid out yet: the ledger has no REFUND entry until the refund is issued.
        PolicyFixture.assertMoney("0.00", f.ledger(id, Ledger.REFUND));
    }

    @Test
    public void aFlatCancellationRefundsEverythingAndChargesBackAllTheCommission() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "1401.46");
        Map<String, Object> d = PolicyFixture.data(cancel(id, "2026-06-01"));
        assertEquals("1401.46", PolicyFixture.map(d.get("refund")).get("amount"));
        List<Map<String, Object>> comm = commission(id);
        assertEquals(2, comm.size());
        PolicyFixture.assertMoney("-1336.37", comm.get(1).get("basisAmt"));
        PolicyFixture.assertMoney("-160.36", comm.get(1).get("commissionAmt"));
        assertEquals("0.00", String.valueOf(f.scalar("SELECT SUM(COMMISSION_AMT) FROM COMMISSION_TXN WHERE POLICY_ID = ?",
                n(id)).toString()));
    }

    @Test
    public void cancellingOnTheExpirationDateEarnsTheWholePremium() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "1401.46");
        Map<String, Object> d = PolicyFixture.data(cancel(id, "2027-06-01"));
        assertNull("nothing is unearned", d.get("refund"));
        assertEquals("CANCELLED", f.statusOf(id));
        assertEquals(1, commission(id).size());
        assertEquals(0, f.count("SELECT COUNT(*) FROM REFUND WHERE POLICY_ID = ?", n(id)));
    }

    @Test
    public void aBoundPolicyCanBeCancelledBeforeItStarts() throws Exception {
        int id = f.quote(f.freshQuoteBody());
        f.exec("UPDATE POLICY SET EFFECTIVE_DATE = '2026-07-01', EXPIRATION_DATE = '2027-07-01' WHERE POLICY_ID = ?", n(id));
        f.bindDirect(id);
        assertEquals("BOUND", f.statusOf(id));
        Map<String, Object> env = cancel(id, "2026-07-01");
        assertEquals("OK", PolicyFixture.code(env));
        assertEquals("CANCELLED", f.statusOf(id));
        assertEquals("VOID", invoiceStatus(id));
    }

    @Test
    public void aCancellationThatIsNotValidIsRefusedAndChangesNothing() throws Exception {
        int id = f.freshActivePolicy();
        assertTrue(fields(cancel(id, "2026-05-31")).containsKey("effectiveDate"));
        assertTrue(fields(cancel(id, "2027-06-02")).containsKey("effectiveDate"));
        Map<String, Object> noReason = f.call("uw1", "policy", "cancel", "policyId", n(id), "effectiveDate", "2026-12-01");
        assertTrue(fields(noReason).containsKey("reason"));
        assertTrue(fields(f.call("uw1", "policy", "cancel")).containsKey("policyId"));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(cancel(987654, "2026-12-01")));
        assertEquals("ACTIVE", f.statusOf(id));
        assertEquals("OPEN", invoiceStatus(id));

        int quote = f.quote(f.freshQuoteBody());
        Map<String, Object> onQuote = cancel(quote, "2026-12-01");
        assertEquals("E_STATE", PolicyFixture.code(onQuote));
        assertEquals("Only an active or bound policy can be cancelled.", PolicyFixture.message(onQuote));

        assertEquals("OK", PolicyFixture.code(cancel(id, "2026-12-01")));
        assertEquals("E_STATE", PolicyFixture.code(cancel(id, "2026-12-02")));
        assertEquals(1, f.auditFor("policy/cancel", "SUCCESS", id));
    }

    @Test
    public void aFailureAfterSettlementRollsTheWholeCancellationBack() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "500.00");
        assertEquals("PARTIAL", invoiceStatus(id));
        long failures = f.auditCount("policy/cancel", "FAILURE");
        f.t.env.injectFailure("policy.cancel.afterSettle");
        Map<String, Object> env;
        try {
            env = cancel(id, "2026-06-01");
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals("ACTIVE", f.statusOf(id));
        assertEquals("PARTIAL", invoiceStatus(id));
        assertNull(f.scalar("SELECT CANCEL_DATE FROM POLICY WHERE POLICY_ID = ?", n(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM REFUND WHERE POLICY_ID = ?", n(id)));
        assertEquals(1, commission(id).size());
        assertEquals(0, f.auditFor("billing/cancelSettle", "SUCCESS", id));
        assertEquals(0, f.auditFor("policy/cancel", "SUCCESS", id));
        assertEquals(failures + 1, f.auditCount("policy/cancel", "FAILURE"));
        // The same request works once the fault is gone: refund 500.00 (flat cancellation, nothing earned).
        Map<String, Object> d = PolicyFixture.data(cancel(id, "2026-06-01"));
        assertEquals("500.00", PolicyFixture.map(d.get("refund")).get("amount"));
    }

    // ------------------------------------------------------------------ reinstate

    @Test
    public void reinstatingOnTheLastDayOfTheWindowReopensInvoicesAndRestoresTheCommission() throws Exception {
        int id = f.freshActivePolicy();
        f.setDate(2026, 12, 1);
        assertEquals("OK", PolicyFixture.code(cancel(id, "2026-12-01")));
        assertEquals("VOID", invoiceStatus(id));
        f.setDate(2026, 12, 31); // 30 days after the cancellation date: still inside the window
        Map<String, Object> env = reinstate(id);
        assertEquals("OK", PolicyFixture.code(env));
        Map<String, Object> pol = PolicyFixture.policyOf(PolicyFixture.data(env));
        assertEquals("ACTIVE", pol.get("statusCode"));
        assertNull(pol.get("cancelDate"));
        assertNull(pol.get("cancelReason"));
        assertEquals("OPEN", invoiceStatus(id));
        PolicyFixture.assertMoney("1401.46", amountDue(id));

        List<Map<String, Object>> comm = commission(id);
        assertEquals(3, comm.size());
        assertEquals("NEW", comm.get(2).get("txnType"));
        PolicyFixture.assertMoney("666.35", comm.get(2).get("basisAmt"));
        PolicyFixture.assertMoney("79.96", comm.get(2).get("commissionAmt"));
        PolicyFixture.assertMoney("160.36", f.scalar("SELECT SUM(COMMISSION_AMT) FROM COMMISSION_TXN WHERE POLICY_ID = ?",
                n(id)));

        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'REINSTATE' "
                + "AND FROM_STATUS = 'CANCELLED' AND TO_STATUS = 'ACTIVE'", n(id)));
        assertEquals(1, f.auditFor("policy/reinstate", "SUCCESS", id));
        assertEquals(1, f.auditFor("billing/reinstate", "SUCCESS", id));
    }

    @Test
    public void reinstatingAfterTheWindowHasClosedIsRefused() throws Exception {
        int id = f.freshActivePolicy();
        f.setDate(2026, 12, 1);
        assertEquals("OK", PolicyFixture.code(cancel(id, "2026-12-01")));
        f.setDate(2027, 1, 1); // 31 days after the cancellation date
        long failures = f.auditCount("policy/reinstate", "FAILURE");
        Map<String, Object> env = reinstate(id);
        assertEquals("E_STATE", PolicyFixture.code(env));
        assertEquals("The reinstatement window has closed or the policy has expired.", PolicyFixture.message(env));
        assertEquals("CANCELLED", f.statusOf(id));
        assertEquals("VOID", invoiceStatus(id));
        assertEquals(failures + 1, f.auditCount("policy/reinstate", "FAILURE"));
        // The policy view does not offer the action either.
        List<Object> allowed = PolicyFixture.list(f.ok("uw1", "policy", "get", "policyId", n(id)).get("allowedActions"));
        assertFalse(allowed.contains("reinstate"));
    }

    @Test
    public void aCancelledPolicyPastItsExpirationCannotBeReinstatedEvenInsideTheWindow() throws Exception {
        Map<String, Object> body = f.freshQuoteBody();
        body.put("termMonths", n(6));
        int id = f.quote(body);
        f.bindDirect(id);
        f.setDate(2026, 12, 1);
        assertEquals("OK", PolicyFixture.code(cancel(id, "2026-12-01"))); // the expiration date itself
        f.setDate(2026, 12, 5);
        Map<String, Object> env = reinstate(id);
        assertEquals("E_STATE", PolicyFixture.code(env));
        assertEquals("CANCELLED", f.statusOf(id));
    }

    @Test
    public void reinstatementRejectsARefundThatIsStillPending() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "1401.46");
        f.setDate(2026, 12, 1);
        Map<String, Object> d = PolicyFixture.data(cancel(id, "2026-12-01"));
        Object refundId = PolicyFixture.map(d.get("refund")).get("refundId");
        assertEquals("OK", PolicyFixture.code(reinstate(id)));
        Map<String, Object> refund = f.row("SELECT STATUS_CODE, DECIDED_BY, DECIDED_AT FROM REFUND WHERE REFUND_ID = ?",
                refundId);
        assertEquals("REJECTED", refund.get("statusCode"));
        assertEquals("uw1", refund.get("decidedBy"));
        assertNotNull(refund.get("decidedAt"));
        assertEquals("PAID", invoiceStatus(id));
        assertEquals("ACTIVE", f.statusOf(id));
    }

    @Test
    public void aRefundThatWasAlreadyIssuedBlocksReinstatement() throws Exception {
        int id = f.freshActivePolicy();
        pay(id, "1401.46");
        f.setDate(2026, 12, 1);
        Map<String, Object> d = PolicyFixture.data(cancel(id, "2026-12-01"));
        Object refundId = PolicyFixture.map(d.get("refund")).get("refundId");
        f.ok("bill1", "billing", "refundDecide", "refundId", refundId, "approve", Boolean.TRUE, "note", "Approved");
        f.ok("bill1", "billing", "refundIssue", "refundId", refundId);
        assertEquals("ISSUED", f.scalar("SELECT STATUS_CODE FROM REFUND WHERE REFUND_ID = ?", refundId));
        PolicyFixture.assertMoney("698.81", f.ledger(id, Ledger.REFUND));

        Map<String, Object> env = reinstate(id);
        assertEquals("E_STATE", PolicyFixture.code(env));
        assertEquals("A refund has already been issued for this policy.", PolicyFixture.message(env));
        assertEquals("CANCELLED", f.statusOf(id));
        assertEquals("ISSUED", f.scalar("SELECT STATUS_CODE FROM REFUND WHERE REFUND_ID = ?", refundId));
    }

    @Test
    public void reinstateValidatesItsInputAndTheCallersPermission() throws Exception {
        int active = f.freshActivePolicy();
        Map<String, Object> notCancelled = reinstate(active);
        assertEquals("E_STATE", PolicyFixture.code(notCancelled));
        assertEquals("Only a cancelled policy can be reinstated.", PolicyFixture.message(notCancelled));

        assertTrue(fields(f.call("uw1", "policy", "reinstate", "policyId", n(active))).containsKey("reason"));
        assertTrue(fields(f.call("uw1", "policy", "reinstate")).containsKey("policyId"));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(reinstate(987654)));

        long denied = f.auditCount("policy/reinstate", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "policy", "reinstate", "policyId", n(active),
                "reason", "x")));
        assertEquals(denied + 1, f.auditCount("policy/reinstate", "DENIED"));
        assertEquals("ACTIVE", f.statusOf(active));
    }

    // ------------------------------------------------------------------ renew

    @Test
    public void renewingAnActivePolicyCreatesALinkedReRatedQuoteForTheNextTerm() throws Exception {
        int id = f.freshActivePolicy();
        Map<String, Object> d = f.ok("agent1", "policy", "renew", "policyId", n(id));
        Map<String, Object> renewal = PolicyFixture.policyOf(d);
        int renewalId = PolicyFixture.intOf(renewal.get("policyId"));
        assertTrue(renewalId != id);
        assertEquals("QUOTE", renewal.get("statusCode"));
        assertEquals(id, PolicyFixture.intOf(renewal.get("priorPolicyId")));
        assertEquals(1, PolicyFixture.intOf(renewal.get("renewalCount")));
        assertEquals("2027-06-01", renewal.get("effectiveDate"));
        assertEquals("2028-06-01", renewal.get("expirationDate"));
        assertEquals("HO3", renewal.get("policyType"));
        assertEquals("1401.46", renewal.get("totalPremium"));
        assertEquals(6, f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", n(renewalId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'RENEWAL' "
                + "AND TO_STATUS = 'QUOTE'", n(renewalId)));
        assertEquals(1, f.auditFor("policy/renew", "SUCCESS", id));
        assertEquals(1, f.auditFor("policy/renewal", "SUCCESS", renewalId));
        // The expiring policy itself is untouched.
        assertEquals("ACTIVE", f.statusOf(id));
        assertEquals(0, PolicyFixture.intOf(f.scalar("SELECT RENEWAL_COUNT FROM POLICY WHERE POLICY_ID = ?", n(id))));
    }

    @Test
    public void anOpenRenewalBlocksASecondOneUntilItLapses() throws Exception {
        int id = f.freshActivePolicy();
        int renewalId = PolicyFixture.intOf(PolicyFixture.policyOf(f.ok("agent1", "policy", "renew", "policyId", n(id)))
                .get("policyId"));
        Map<String, Object> second = f.call("agent1", "policy", "renew", "policyId", n(id));
        assertEquals("E_STATE", PolicyFixture.code(second));
        assertEquals("This policy already has an open renewal.", PolicyFixture.message(second));
        List<Object> allowed = PolicyFixture.list(f.ok("agent1", "policy", "get", "policyId", n(id)).get("allowedActions"));
        assertFalse("renew is not offered while a renewal is open", allowed.contains("renew"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id)));

        f.exec("UPDATE POLICY SET RENEWAL_STATUS = 'LAPSED' WHERE POLICY_ID = ?", n(renewalId));
        Map<String, Object> third = f.call("agent1", "policy", "renew", "policyId", n(id));
        assertEquals("OK", PolicyFixture.code(third));
        assertEquals(2, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id)));
    }

    @Test
    public void onlyAnActiveOrExpiredPolicyCanBeRenewed() throws Exception {
        int quote = f.quote(f.freshQuoteBody());
        Map<String, Object> onQuote = f.call("agent1", "policy", "renew", "policyId", n(quote));
        assertEquals("E_STATE", PolicyFixture.code(onQuote));
        assertEquals("Only an active or expired policy can be renewed.", PolicyFixture.message(onQuote));

        int expired = f.freshActivePolicy();
        f.exec("UPDATE POLICY SET STATUS_CODE = 'EXPIRED' WHERE POLICY_ID = ?", n(expired));
        assertEquals("OK", PolicyFixture.code(f.call("agent1", "policy", "renew", "policyId", n(expired))));

        assertTrue(fields(f.call("agent1", "policy", "renew")).containsKey("policyId"));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("agent1", "policy", "renew", "policyId", n(987654))));
    }

    /**
     * Binding the renewal (effective a year ahead, so BOUND) records a RENEWAL commission of 8% of 1336.37 = 106.91,
     * marks the expiring policy RENEWED and writes the audit row on the expiring policy.
     */
    @Test
    public void bindingTheRenewalMarksTheExpiringPolicyRenewed() throws Exception {
        int id = f.freshActivePolicy();
        int renewalId = PolicyFixture.intOf(PolicyFixture.policyOf(f.ok("agent1", "policy", "renew", "policyId", n(id)))
                .get("policyId"));
        assertNull(f.scalar("SELECT RENEWAL_STATUS FROM POLICY WHERE POLICY_ID = ?", n(id)));
        Map<String, Object> bound = PolicyFixture.policyOf(f.bindApi(renewalId));
        assertEquals("BOUND", bound.get("statusCode"));
        assertEquals("RENEWED", f.scalar("SELECT RENEWAL_STATUS FROM POLICY WHERE POLICY_ID = ?", n(id)));
        assertEquals(1, f.auditFor("policy/renewed", "SUCCESS", id));

        List<Map<String, Object>> comm = commission(renewalId);
        assertEquals(1, comm.size());
        assertEquals("RENEWAL", comm.get(0).get("txnType"));
        PolicyFixture.assertMoney("106.91", comm.get(0).get("commissionAmt"));
        assertEquals("2027-06-01", String.valueOf(f.scalar("SELECT DUE_DATE FROM INVOICE WHERE POLICY_ID = ?", n(renewalId))));
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ? AND CESSION_TYPE = 'PREMIUM'", n(renewalId)));

        // A bound renewal still counts as open, so the old policy cannot be renewed again.
        assertEquals("E_STATE", PolicyFixture.code(f.call("agent1", "policy", "renew", "policyId", n(id))));
    }

    @Test
    public void renewNeedsThePermission() throws Exception {
        int id = f.freshActivePolicy();
        long denied = f.auditCount("policy/renew", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(f.call("aud1", "policy", "renew", "policyId", n(id))));
        assertEquals(denied + 1, f.auditCount("policy/renew", "DENIED"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id)));
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> fields(Map<String, Object> envelope) {
        assertEquals("E_VALIDATION", PolicyFixture.code(envelope));
        Object fields = PolicyFixture.map(envelope.get("error")).get("fields");
        assertNotNull("a validation error names its fields", fields);
        return PolicyFixture.map(fields);
    }
}
