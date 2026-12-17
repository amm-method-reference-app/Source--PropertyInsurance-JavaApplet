package com.pinsure.server.reins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.claim.ClaimFixture;

/**
 * The cession arithmetic (docs/api-contract.md section 5, "Cession rules") with explicit expected amounts, the
 * cumulative loss snapshots and the premium cession bookkeeping. The standard policy has a base premium of 1000.00 and
 * a total insured value of 540000.00 (DWELL 300000, OTHSTR 30000, PERSPROP 150000, LOSSUSE 60000).
 */
public class ReinsServiceTest {
    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("reinsservice");
    }

    private static Map<String, Object> treaty(String type, String pct, String retention, String limit) {
        Map<String, Object> m = new HashMap<String, Object>();
        m.put("treatyType", type);
        m.put("cessionPct", new BigDecimal(pct));
        m.put("retentionAmt", new BigDecimal(retention));
        m.put("treatyLimit", new BigDecimal(limit));
        return m;
    }

    private static String plain(BigDecimal v) {
        return v.toPlainString();
    }

    private void cedePremium(final int policy) throws Exception {
        f.runAs("batch", new ClaimFixture.Block() {
            public void run(Ctx ctx) throws Exception {
                ReinsService.cedePolicyPremium(ctx, policy);
            }
        });
    }

    private void cedeLoss(final int claim) throws Exception {
        f.runAs("batch", new ClaimFixture.Block() {
            public void run(Ctx ctx) throws Exception {
                ReinsService.cedeLoss(ctx, claim);
            }
        });
    }

    private List<Map<String, Object>> premiumRows(int policy) throws Exception {
        return f.rows("SELECT T.TREATY_NO, C.BASIS_AMT, C.CEDED_AMT, C.CLAIM_ID FROM CESSION C "
                + "JOIN TREATY T ON T.TREATY_ID = C.TREATY_ID WHERE C.POLICY_ID = ? AND C.CESSION_TYPE = 'PREMIUM' "
                + "ORDER BY C.CESSION_ID", Integer.valueOf(policy));
    }

    private List<Map<String, Object>> lossRows(int claim) throws Exception {
        return f.rows("SELECT T.TREATY_NO, C.BASIS_AMT, C.CEDED_AMT, C.POLICY_ID FROM CESSION C "
                + "JOIN TREATY T ON T.TREATY_ID = C.TREATY_ID WHERE C.CLAIM_ID = ? AND C.CESSION_TYPE = 'LOSS' "
                + "ORDER BY C.CESSION_ID", Integer.valueOf(claim));
    }

    /** The current (highest id) LOSS snapshot of a claim for one treaty. */
    private Map<String, Object> current(int claim, int treatyId) throws Exception {
        return f.row("SELECT BASIS_AMT, CEDED_AMT FROM CESSION WHERE CLAIM_ID = ? AND TREATY_ID = ? "
                + "AND CESSION_TYPE = 'LOSS' ORDER BY CESSION_ID DESC FETCH FIRST 1 ROWS ONLY", Integer.valueOf(claim),
                Integer.valueOf(treatyId));
    }

    private int claimWithReserve(String reserve) throws Exception {
        return f.reserved(reserve, reserve);
    }

    private void voidPayment(int paymentId) {
        ClaimFixture.ok(f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId), "reason",
                "Test void"));
    }

    // ------------------------------------------------------------------ pure arithmetic

    @Test
    public void quotaSharePremiumIsBasePremiumTimesThePercentRoundedHalfUp() {
        BigDecimal tiv = new BigDecimal("540000.00");
        Map<String, Object> qs = treaty("QUOTA_SHARE", "0.3000", "0.00", "5000000.00");
        assertEquals("300.00", plain(ReinsService.premiumCession(qs, new BigDecimal("1000.00"), tiv)));
        assertEquals("30.02", plain(ReinsService.premiumCession(qs, new BigDecimal("100.05"), tiv)));
        Map<String, Object> third = treaty("QUOTA_SHARE", "0.3333", "0.00", "5000000.00");
        assertEquals("3.34", plain(ReinsService.premiumCession(third, new BigDecimal("10.01"), tiv)));
        Map<String, Object> none = treaty("QUOTA_SHARE", "0.0000", "0.00", "5000000.00");
        assertEquals("0.00", plain(ReinsService.premiumCession(none, new BigDecimal("1000.00"), tiv)));
    }

    @Test
    public void xolPremiumIsBasePremiumTimesThePercent() {
        BigDecimal tiv = new BigDecimal("540000.00");
        Map<String, Object> xol = treaty("XOL", "0.0200", "250000.00", "2000000.00");
        assertEquals("20.00", plain(ReinsService.premiumCession(xol, new BigDecimal("1000.00"), tiv)));
        Map<String, Object> odd = treaty("XOL", "0.0250", "250000.00", "2000000.00");
        assertEquals("0.25", plain(ReinsService.premiumCession(odd, new BigDecimal("10.10"), tiv)));
        assertEquals("0.26", plain(ReinsService.premiumCession(odd, new BigDecimal("10.20"), tiv)));
    }

    @Test
    public void surplusPremiumUsesTheSurplusRatioOfTheInsuredValue() {
        BigDecimal base = new BigDecimal("1000.00");
        BigDecimal tiv = new BigDecimal("540000.00");
        // retention 500000, limit 3000000: surplus = min(3000000, 540000 - 500000) = 40000, ratio 40000 / 540000
        Map<String, Object> seeded = treaty("SURPLUS", "1.0000", "500000.00", "3000000.00");
        assertEquals("40000.00", plain(ReinsService.surplusShare(seeded, tiv)));
        assertEquals("74.07", plain(ReinsService.premiumCession(seeded, base, tiv)));
        assertEquals("7.41", plain(ReinsService.premiumCession(seeded, new BigDecimal("100.00"), tiv)));
        // the limit caps the surplus: min(200000, 440000) = 200000
        Map<String, Object> capped = treaty("SURPLUS", "1.0000", "100000.00", "200000.00");
        assertEquals("200000.00", plain(ReinsService.surplusShare(capped, tiv)));
        assertEquals("370.37", plain(ReinsService.premiumCession(capped, base, tiv)));
        // a value below the retention gives nothing, and so does a policy with no insured value
        assertEquals("0.00", plain(ReinsService.premiumCession(seeded, base, new BigDecimal("400000.00"))));
        assertEquals("0.00", plain(ReinsService.premiumCession(seeded, base, new BigDecimal("500000.00"))));
        assertEquals("0.00", plain(ReinsService.premiumCession(seeded, base, new BigDecimal("0.00"))));
        assertEquals("0.00", plain(ReinsService.surplusShare(seeded, new BigDecimal("400000.00"))));
    }

    @Test
    public void quotaShareLossIsTheCumulativePaidTimesThePercent() {
        BigDecimal tiv = new BigDecimal("540000.00");
        Map<String, Object> qs = treaty("QUOTA_SHARE", "0.3000", "0.00", "5000000.00");
        assertEquals("3000.00", plain(ReinsService.lossCession(qs, new BigDecimal("10000.00"), tiv)));
        assertEquals("3000.00", plain(ReinsService.lossCession(qs, new BigDecimal("10000.01"), tiv)));
        assertEquals("0.02", plain(ReinsService.lossCession(qs, new BigDecimal("0.05"), tiv)));
        assertEquals("0.00", plain(ReinsService.lossCession(qs, new BigDecimal("0.00"), tiv)));
        assertEquals("0.00", plain(ReinsService.lossCession(qs, new BigDecimal("-5.00"), tiv)));
    }

    @Test
    public void surplusLossIsTheCumulativePaidTimesTheSurplusRatio() {
        BigDecimal tiv = new BigDecimal("540000.00");
        Map<String, Object> seeded = treaty("SURPLUS", "1.0000", "500000.00", "3000000.00");
        assertEquals("740.74", plain(ReinsService.lossCession(seeded, new BigDecimal("10000.00"), tiv)));
        assertEquals("914.49", plain(ReinsService.lossCession(seeded, new BigDecimal("12345.67"), tiv)));
        assertEquals("0.00", plain(ReinsService.lossCession(seeded, new BigDecimal("10000.00"), new BigDecimal("400000.00"))));
        assertEquals("0.00", plain(ReinsService.lossCession(seeded, new BigDecimal("10000.00"), new BigDecimal("0.00"))));
    }

    @Test
    public void xolLossIsTheExcessOverTheRetentionUpToTheLimit() {
        BigDecimal tiv = new BigDecimal("540000.00");
        Map<String, Object> xol = treaty("XOL", "0.0200", "250000.00", "2000000.00");
        String[][] cases = {{"0.00", "0.00"}, {"249999.99", "0.00"}, {"250000.00", "0.00"}, {"250000.01", "0.01"},
            {"1000000.00", "750000.00"}, {"2250000.00", "2000000.00"}, {"3000000.00", "2000000.00"}};
        for (int i = 0; i < cases.length; i++) {
            assertEquals("paid " + cases[i][0], cases[i][1],
                    plain(ReinsService.lossCession(xol, new BigDecimal(cases[i][0]), tiv)));
        }
    }

    // ------------------------------------------------------------------ total insured value

    @Test
    public void tivIsTheSumOfTheFourPropertyCoverages() throws Exception {
        Connection c = f.t.env.db().open();
        try {
            assertEquals("540000.00", plain(ReinsService.tiv(c, f.policyId)));
            assertEquals("0.00", plain(ReinsService.tiv(c, 999999)));
        } finally {
            Db.closeQuietly(c);
        }
        f.setCoverageLimit(f.policyId, "LIAB", "500000.00"); // liability is not an insured value
        f.setCoverageLimit(f.policyId, "DWELL", "350000.00");
        c = f.t.env.db().open();
        try {
            assertEquals("590000.00", plain(ReinsService.tiv(c, f.policyId)));
        } finally {
            Db.closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ premium cessions

    @Test
    public void everySeededTreatyTakesItsShareOfThePolicyPremium() throws Exception {
        cedePremium(f.policyId);
        List<Map<String, Object>> rows = premiumRows(f.policyId);
        assertEquals(3, rows.size());
        assertEquals("TR-QS-01", rows.get(0).get("treatyNo"));
        assertEquals("1000.00", plain((BigDecimal) rows.get(0).get("basisAmt")));
        assertEquals("300.00", plain((BigDecimal) rows.get(0).get("cededAmt")));
        assertEquals("TR-SP-01", rows.get(1).get("treatyNo"));
        assertEquals("74.07", plain((BigDecimal) rows.get(1).get("cededAmt")));
        assertEquals("TR-XL-01", rows.get(2).get("treatyNo"));
        assertEquals("20.00", plain((BigDecimal) rows.get(2).get("cededAmt")));
        for (int i = 0; i < rows.size(); i++) {
            assertEquals(null, rows.get(i).get("claimId"));
        }
        // one CESSION ledger entry per treaty, referenced by the treaty number
        List<Map<String, Object>> ledger = f.rows("SELECT AMOUNT, REF_NO, CREATED_BY, CLAIM_ID FROM LEDGER_ENTRY "
                + "WHERE POLICY_ID = ? AND ENTRY_TYPE = 'CESSION' ORDER BY LEDGER_ID", Integer.valueOf(f.policyId));
        assertEquals(3, ledger.size());
        assertEquals("TR-QS-01", ledger.get(0).get("refNo"));
        assertEquals("300.00", plain((BigDecimal) ledger.get(0).get("amount")));
        assertEquals("74.07", plain((BigDecimal) ledger.get(1).get("amount")));
        assertEquals("20.00", plain((BigDecimal) ledger.get(2).get("amount")));
        assertEquals("batch", ledger.get(0).get("createdBy"));
        assertEquals(null, ledger.get(0).get("claimId"));
    }

    @Test
    public void premiumCessionIsIdempotent() throws Exception {
        cedePremium(f.policyId);
        cedePremium(f.policyId);
        cedePremium(f.policyId);
        assertEquals(3, premiumRows(f.policyId).size());
        assertEquals(3, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'CESSION'",
                Integer.valueOf(f.policyId)));
        // a treaty added afterwards is picked up by the next call, and only that one
        f.addTreaty("TR-NEW-01", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00");
        cedePremium(f.policyId);
        List<Map<String, Object>> rows = premiumRows(f.policyId);
        assertEquals(4, rows.size());
        assertEquals("TR-NEW-01", rows.get(3).get("treatyNo"));
        assertEquals("100.00", plain((BigDecimal) rows.get(3).get("cededAmt")));
    }

    @Test
    public void onlyActiveTreatiesThatCoverTheWholeTermAreUsed() throws Exception {
        f.expireSeededTreaties();
        f.addTreaty("TR-EXP-01", "QUOTA_SHARE", "0.5000", "0.00", "1000000.00", "2020-01-01", "2035-12-31", "EXPIRED");
        f.addTreaty("TR-LATE-01", "QUOTA_SHARE", "0.5000", "0.00", "1000000.00", "2026-01-02", "2035-12-31", "ACTIVE");
        f.addTreaty("TR-SHORT-01", "QUOTA_SHARE", "0.5000", "0.00", "1000000.00", "2020-01-01", "2026-12-31", "ACTIVE");
        f.addTreaty("TR-EXACT-01", "QUOTA_SHARE", "0.2000", "0.00", "1000000.00", "2026-01-01", "2027-01-01", "ACTIVE");
        cedePremium(f.policyId);
        List<Map<String, Object>> rows = premiumRows(f.policyId);
        assertEquals(1, rows.size());
        assertEquals("TR-EXACT-01", rows.get(0).get("treatyNo"));
        assertEquals("200.00", plain((BigDecimal) rows.get(0).get("cededAmt")));
    }

    @Test
    public void aZeroCessionWritesTheRowButNoLedgerEntry() throws Exception {
        f.expireSeededTreaties();
        f.addTreaty("TR-ZERO-01", "QUOTA_SHARE", "0.0000", "0.00", "1000000.00");
        f.addTreaty("TR-LOW-01", "SURPLUS", "1.0000", "600000.00", "1000000.00"); // TIV below the retention
        cedePremium(f.policyId);
        List<Map<String, Object>> rows = premiumRows(f.policyId);
        assertEquals(2, rows.size());
        assertEquals("0.00", plain((BigDecimal) rows.get(0).get("cededAmt")));
        assertEquals("0.00", plain((BigDecimal) rows.get(1).get("cededAmt")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CESSION'"));
    }

    @Test
    public void cedingAnUnknownPolicyIsNotFound() throws Exception {
        try {
            cedePremium(987654);
            fail("expected E_NOT_FOUND");
        } catch (ApiException e) {
            assertEquals("E_NOT_FOUND", e.getCode());
        }
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION"));
    }

    @Test
    public void policiesNeedingACessionAreTheActiveAndBoundOnesWithoutOne() throws Exception {
        f.expireSeededTreaties();
        f.addTreaty("TR-ONE-01", "QUOTA_SHARE", "0.2000", "0.00", "1000000.00");
        int bound = f.addPolicy("PL-T-0002", "BOUND", "2026-01-01", "2027-01-01", "500.00");
        f.addPolicy("PL-T-0003", "QUOTE", "2026-01-01", "2027-01-01", "500.00");
        f.addPolicy("PL-T-0004", "CANCELLED", "2026-01-01", "2027-01-01", "500.00");
        f.addPolicy("PL-T-0005", "EXPIRED", "2026-01-01", "2027-01-01", "500.00");
        assertEquals("[" + f.policyId + ", " + bound + "]", needing().toString());
        cedePremium(f.policyId);
        assertEquals("[" + bound + "]", needing().toString());
        cedePremium(bound);
        assertTrue(needing().isEmpty());
        f.addTreaty("TR-TWO-01", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00");
        assertEquals("[" + f.policyId + ", " + bound + "]", needing().toString());
        f.exec("UPDATE TREATY SET STATUS_CODE = 'EXPIRED' WHERE TREATY_NO = 'TR-TWO-01'");
        assertTrue(needing().isEmpty());
    }

    private List<Object> needing() throws Exception {
        Connection c = f.t.env.db().open();
        try {
            return ReinsService.policiesNeedingCession(c);
        } finally {
            Db.closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ loss cessions

    @Test
    public void everySeededTreatyTakesItsShareOfACompletedPayment() throws Exception {
        int claimId = claimWithReserve("300000.00");
        f.payApproved(claimId, "300000.00");
        List<Map<String, Object>> rows = lossRows(claimId);
        assertEquals(3, rows.size());
        assertEquals("TR-QS-01", rows.get(0).get("treatyNo"));
        assertEquals("300000.00", plain((BigDecimal) rows.get(0).get("basisAmt")));
        assertEquals("90000.00", plain((BigDecimal) rows.get(0).get("cededAmt")));
        assertEquals("TR-SP-01", rows.get(1).get("treatyNo"));
        assertEquals("22222.22", plain((BigDecimal) rows.get(1).get("cededAmt")));
        assertEquals("TR-XL-01", rows.get(2).get("treatyNo"));
        assertEquals("50000.00", plain((BigDecimal) rows.get(2).get("cededAmt")));
        assertEquals(f.policyId, ((Number) rows.get(0).get("policyId")).intValue());
        // loss cessions do not touch the ledger; only premium cessions and claim payments do
        assertEquals(0, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CESSION'"));
    }

    @Test
    public void quotaShareLossSnapshotsRiseOnPaymentAndFallOnVoidButNeverBelowZero() throws Exception {
        f.expireSeededTreaties();
        int treaty = f.addTreaty("TR-QS-T1", "QUOTA_SHARE", "0.3000", "0.00", "5000000.00");
        int claimId = claimWithReserve("100000.00");

        int first = f.pay(claimId, "10000.00");
        assertEquals(1, lossRows(claimId).size());
        assertEquals("10000.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("3000.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));

        int second = f.pay(claimId, "5000.00");
        assertEquals(2, lossRows(claimId).size());
        assertEquals("15000.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("4500.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));

        voidPayment(second);
        assertEquals(3, lossRows(claimId).size());
        assertEquals("10000.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("3000.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));

        voidPayment(first);
        assertEquals(4, lossRows(claimId).size());
        assertEquals("0.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("0.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
        // the earlier snapshots stay as they were
        List<Map<String, Object>> rows = lossRows(claimId);
        assertEquals("3000.00", plain((BigDecimal) rows.get(0).get("cededAmt")));
        assertEquals("4500.00", plain((BigDecimal) rows.get(1).get("cededAmt")));
        assertEquals("3000.00", plain((BigDecimal) rows.get(2).get("cededAmt")));
        assertEquals("0.00", plain((BigDecimal) rows.get(3).get("cededAmt")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION WHERE CEDED_AMT < 0"));
        Connection c = f.t.env.db().open();
        try {
            assertEquals("0.00", plain(ReinsService.lossRecoverable(c, treaty)));
        } finally {
            Db.closeQuietly(c);
        }
    }

    @Test
    public void surplusLossIsCumulativeAcrossPayments() throws Exception {
        f.expireSeededTreaties();
        int treaty = f.addTreaty("TR-SP-T1", "SURPLUS", "1.0000", "500000.00", "3000000.00");
        int claimId = claimWithReserve("100000.00");
        f.pay(claimId, "10000.00");
        assertEquals("740.74", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
        f.pay(claimId, "2345.67");
        assertEquals("12345.67", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("914.49", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
    }

    @Test
    public void xolLossStartsAboveTheRetentionAndStopsAtTheLimit() throws Exception {
        f.expireSeededTreaties();
        int treaty = f.addTreaty("TR-XL-T1", "XOL", "0.0200", "5000.00", "8000.00");
        int claimId = claimWithReserve("100000.00");
        f.pay(claimId, "4000.00");
        assertEquals(1, lossRows(claimId).size());
        assertEquals("4000.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("0.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
        int second = f.pay(claimId, "6000.00");
        assertEquals("5000.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
        f.pay(claimId, "8000.00");
        assertEquals("18000.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("8000.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
        voidPayment(second);
        assertEquals("12000.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("7000.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
    }

    @Test
    public void expensePaymentsAreIncludedInTheCumulativePaid() throws Exception {
        f.expireSeededTreaties();
        int treaty = f.addTreaty("TR-QS-T2", "QUOTA_SHARE", "0.5000", "0.00", "5000000.00");
        int claimId = claimWithReserve("100000.00");
        f.pay(claimId, "1000.00");
        ClaimFixture.ok(f.payCall("adj1", claimId, "400.00", "VENDOR", "EXPENSE"));
        assertEquals("1400.00", plain((BigDecimal) current(claimId, treaty).get("basisAmt")));
        assertEquals("700.00", plain((BigDecimal) current(claimId, treaty).get("cededAmt")));
    }

    @Test
    public void pendingAndRejectedPaymentsCedeNothing() throws Exception {
        int claimId = claimWithReserve("100000.00");
        Object pending = ClaimFixture.map(ClaimFixture.ok(f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY"))
                .get("payment")).get("paymentId");
        assertEquals(0, lossRows(claimId).size());
        ClaimFixture.ok(f.call("mgr1", "claim", "paymentDecide", "paymentId", pending, "approve", Boolean.FALSE));
        assertEquals(0, lossRows(claimId).size());
        f.payApproved(claimId, "15000.00");
        assertEquals(3, lossRows(claimId).size());
    }

    @Test
    public void nothingIsCededWhenNoTreatyCoversThePolicy() throws Exception {
        f.expireSeededTreaties();
        f.addTreaty("TR-LATE-02", "QUOTA_SHARE", "0.5000", "0.00", "1000000.00", "2026-06-01", "2035-12-31", "ACTIVE");
        int claimId = claimWithReserve("100000.00");
        f.pay(claimId, "10000.00");
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION"));
    }

    @Test
    public void aClaimWithNothingPaidWritesNoLossRows() throws Exception {
        int claimId = claimWithReserve("100000.00");
        cedeLoss(claimId);
        assertEquals(0, lossRows(claimId).size());
        try {
            cedeLoss(555555);
            fail("expected E_NOT_FOUND");
        } catch (ApiException e) {
            assertEquals("E_NOT_FOUND", e.getCode());
        }
    }

    @Test
    public void lossRecoverableSumsTheLatestSnapshotOfEachClaim() throws Exception {
        f.expireSeededTreaties();
        int treaty = f.addTreaty("TR-QS-T3", "QUOTA_SHARE", "0.3000", "0.00", "5000000.00");
        int one = claimWithReserve("100000.00");
        int two = claimWithReserve("100000.00");
        f.pay(one, "10000.00");
        f.pay(two, "4000.00");
        Connection c = f.t.env.db().open();
        try {
            assertEquals("4200.00", plain(ReinsService.lossRecoverable(c, treaty)));
        } finally {
            Db.closeQuietly(c);
        }
        f.pay(one, "2000.00");
        c = f.t.env.db().open();
        try {
            assertEquals("4800.00", plain(ReinsService.lossRecoverable(c, treaty)));
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE CESSION_TYPE = 'LOSS'"));
    }
}
