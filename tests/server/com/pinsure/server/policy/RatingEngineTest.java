package com.pinsure.server.policy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/**
 * The rating formula, the minimum-premium floor, the referral and decline triggers and the validation of quote input,
 * through policy/ratePreview and policy/quote on a real Derby database. The expected figures are worked out by hand
 * from the seeded rates (see the comments), not read back from the code under test.
 */
public class RatingEngineTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("rating");
    }

    private Map<String, Object> preview(Map<String, Object> req) {
        return PolicyFixture.map(f.okMap("agent1", "policy", "ratePreview", req).get("worksheet"));
    }

    private static List<String> codes(Object reasons) {
        List<String> out = new ArrayList<String>();
        for (Object o : PolicyFixture.list(reasons)) {
            out.add((String) PolicyFixture.map(o).get("code"));
        }
        return out;
    }

    private static Map<String, Object> override(Map<String, Object> m, Object... kv) {
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private int propertyWith(Object... kv) {
        Map<String, Object> o = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            o.put((String) kv[i], kv[i + 1]);
        }
        return f.newProperty(f.customerId, o);
    }

    // ------------------------------------------------------------------ formula

    /**
     * HO3, CO, FRAME: 3.2 x 1.10 x 1.00 = 3.52 per 1000. Factors: age 16 (A11_25) 1.00, roof age 8 (R0_10) 0.95,
     * ASPHALT 1.00, class 4 0.95, D1000 1.00, STANDARD 1.00, C0 1.00, SMOKE 0.98, CO1 1.00, NO 1.00, M12 1.00;
     * product 0.88445. Line = limit x 3.52 x mult x 0.88445 / 1000, each rounded HALF_UP.
     */
    @Test
    public void worksheetMatchesTheHandComputedPremium() {
        Map<String, Object> ws = preview(f.quoteBody());
        assertEquals("3.5200", ws.get("ratePer1000"));
        assertEquals("0.884450", ws.get("factorProduct"));
        Map<String, String> expected = new LinkedHashMap<String, String>();
        expected.put("DWELL", "933.98");
        expected.put("OTHSTR", "32.69");
        expected.put("PERSPROP", "256.84");
        expected.put("LOSSUSE", "37.36");
        expected.put("LIAB", "74.72");
        expected.put("MEDPAY", "0.78");
        List<Object> lines = PolicyFixture.list(ws.get("lines"));
        assertEquals(expected.size(), lines.size());
        for (Object o : lines) {
            Map<String, Object> line = PolicyFixture.map(o);
            assertEquals("line " + line.get("coverage"), expected.get((String) line.get("coverage")), line.get("premium"));
        }
        assertEquals("1336.37", ws.get("subtotal"));
        assertEquals("0.00", ws.get("minimumAdjustment"));
        assertEquals("1336.37", ws.get("base"));
        assertEquals("40.09", ws.get("tax"));
        assertEquals("25.00", ws.get("fee"));
        assertEquals("1401.46", ws.get("total"));
        assertEquals("540000.00", ws.get("tiv"));
        assertEquals("QUOTE", ws.get("outcome"));
        assertTrue(codes(ws.get("referralReasons")).isEmpty());
        assertTrue(codes(ws.get("declineReasons")).isEmpty());
        assertNull(ws.get("moratorium"));
    }

    @Test
    public void moneyTravelsAsJsonStrings() {
        Map<String, Object> ws = preview(f.quoteBody());
        assertTrue(ws.get("total") instanceof String);
        assertTrue(ws.get("base") instanceof String);
        Map<String, Object> line = PolicyFixture.map(PolicyFixture.list(ws.get("lines")).get(0));
        assertTrue(line.get("premium") instanceof String);
        assertTrue(line.get("limit") instanceof String);
    }

    /** HO6 minimum premium is 200.00; one 50,000 dwelling line rates 116.75, so the floor adds 83.25. */
    @Test
    public void minimumPremiumFloorIsAppliedAndShown() {
        Map<String, Object> req = f.quoteBody();
        override(req, "policyType", "HO6", "coverages", PolicyFixture.coverages("DWELL", "50000.00"));
        Map<String, Object> ws = preview(req);
        assertEquals("2.6400", ws.get("ratePer1000"));
        assertEquals("200.00", ws.get("minPremium"));
        assertEquals("116.75", ws.get("subtotal"));
        assertEquals("83.25", ws.get("minimumAdjustment"));
        assertEquals("200.00", ws.get("base"));
        assertEquals("6.00", ws.get("tax"));
        assertEquals("231.00", ws.get("total"));
    }

    @Test
    public void aSubtotalAboveTheFloorIsNotRaised() {
        Map<String, Object> ws = preview(f.quoteBody());
        assertEquals("0.00", ws.get("minimumAdjustment"));
        assertEquals(ws.get("subtotal"), ws.get("base"));
    }

    @Test
    public void sixMonthTermUsesTheTermFactor() {
        Map<String, Object> req = override(f.quoteBody(), "termMonths", Integer.valueOf(6));
        Map<String, Object> ws = preview(req);
        Map<String, Object> term = PolicyFixture.map(PolicyFixture.map(ws.get("factors")).get("TERM"));
        assertEquals("M6", term.get("code"));
        assertEquals("0.5200", term.get("value"));
    }

    @Test
    public void riskTierAndDeductibleFactorsFollowTheInputs() {
        Map<String, Object> req = override(f.quoteBody(), "deductible", Integer.valueOf(5000));
        Map<String, Object> ws = preview(req);
        Map<String, Object> factors = PolicyFixture.map(ws.get("factors"));
        assertEquals("D5000", PolicyFixture.map(factors.get("DEDUCTIBLE")).get("code"));
        assertEquals("0.8000", PolicyFixture.map(factors.get("DEDUCTIBLE")).get("value"));
        assertEquals("STANDARD", PolicyFixture.map(factors.get("CREDIT")).get("code"));
    }

    @Test
    public void multiPolicyDiscountAppliesWhenTheCustomerHasAnotherInForcePolicy() throws Exception {
        int cust = f.newCustomer("Multi", "Mona", 700);
        int prop1 = f.newProperty(cust, null);
        int prop2 = f.newProperty(cust, null);
        Map<String, Object> first = f.quoteBody(cust, prop1);
        Map<String, Object> second = f.quoteBody(cust, prop2);
        Map<String, Object> before = preview(second);
        assertEquals("NO", PolicyFixture.map(PolicyFixture.map(before.get("factors")).get("MULTIPOLICY")).get("code"));
        int id = f.quote(first);
        f.bindDirect(id);
        Map<String, Object> after = preview(second);
        Map<String, Object> mp = PolicyFixture.map(PolicyFixture.map(after.get("factors")).get("MULTIPOLICY"));
        assertEquals("YES", mp.get("code"));
        assertEquals("0.9500", mp.get("value"));
    }

    // ------------------------------------------------------------------ bands (package-private helpers)

    @Test
    public void ageBandsChangeAtTheDocumentedBoundaries() {
        assertEquals("A0_10", RatingEngine.ageBand(0));
        assertEquals("A0_10", RatingEngine.ageBand(10));
        assertEquals("A11_25", RatingEngine.ageBand(11));
        assertEquals("A11_25", RatingEngine.ageBand(25));
        assertEquals("A26_50", RatingEngine.ageBand(26));
        assertEquals("A26_50", RatingEngine.ageBand(50));
        assertEquals("A51_75", RatingEngine.ageBand(51));
        assertEquals("A51_75", RatingEngine.ageBand(75));
        assertEquals("A76P", RatingEngine.ageBand(76));
    }

    @Test
    public void roofBandsChangeAtTheDocumentedBoundaries() {
        assertEquals("R0_10", RatingEngine.roofBand(10));
        assertEquals("R11_20", RatingEngine.roofBand(11));
        assertEquals("R11_20", RatingEngine.roofBand(20));
        assertEquals("R21_25", RatingEngine.roofBand(21));
        assertEquals("R21_25", RatingEngine.roofBand(25));
        assertEquals("R26P", RatingEngine.roofBand(26));
    }

    @Test
    public void claimsCodesCapAtThreeOrMore() {
        assertEquals("C0", RatingEngine.claimsCode(0));
        assertEquals("C1", RatingEngine.claimsCode(1));
        assertEquals("C2", RatingEngine.claimsCode(2));
        assertEquals("C3P", RatingEngine.claimsCode(3));
        assertEquals("C3P", RatingEngine.claimsCode(9));
    }

    // ------------------------------------------------------------------ referral and decline triggers

    @Test
    public void propertyOlderThanSeventyFiveYearsIsReferred() {
        // Effective 2026: built 1950 is 76 years old (referred), built 1951 is 75 (not referred).
        Map<String, Object> old = preview(f.quoteBody(f.customerId, propertyWith("yearBuilt", Integer.valueOf(1950))));
        assertEquals("REFERRED", old.get("outcome"));
        assertEquals(java.util.Arrays.asList("PROP_AGE"), codes(old.get("referralReasons")));
        assertEquals("A76P", PolicyFixture.map(PolicyFixture.map(old.get("factors")).get("AGE_BAND")).get("code"));
        Map<String, Object> edge = preview(f.quoteBody(f.customerId, propertyWith("yearBuilt", Integer.valueOf(1951))));
        assertEquals("QUOTE", edge.get("outcome"));
        assertEquals("A51_75", PolicyFixture.map(PolicyFixture.map(edge.get("factors")).get("AGE_BAND")).get("code"));
    }

    @Test
    public void protectionClassNineOrWorseIsReferred() {
        Map<String, Object> nine = preview(f.quoteBody(f.customerId, propertyWith("protectionClass", Integer.valueOf(9))));
        assertEquals("REFERRED", nine.get("outcome"));
        assertEquals(java.util.Arrays.asList("PROT_CLASS"), codes(nine.get("referralReasons")));
        Map<String, Object> eight = preview(f.quoteBody(f.customerId, propertyWith("protectionClass", Integer.valueOf(8))));
        assertEquals("QUOTE", eight.get("outcome"));
        Map<String, Object> ten = preview(f.quoteBody(f.customerId, propertyWith("protectionClass", Integer.valueOf(10))));
        assertEquals("REFERRED", ten.get("outcome"));
    }

    @Test
    public void roofOlderThanTwentyFiveYearsIsReferred() {
        // Built 1990, roof 1995: roof age 31 in 2026. A roof from 2001 is 25 years old and passes.
        Map<String, Object> old = preview(f.quoteBody(f.customerId,
                propertyWith("yearBuilt", Integer.valueOf(1990), "roofYear", Integer.valueOf(1995))));
        assertEquals("REFERRED", old.get("outcome"));
        assertEquals(java.util.Arrays.asList("ROOF_AGE"), codes(old.get("referralReasons")));
        Map<String, Object> edge = preview(f.quoteBody(f.customerId,
                propertyWith("yearBuilt", Integer.valueOf(1990), "roofYear", Integer.valueOf(2001))));
        assertEquals("QUOTE", edge.get("outcome"));
    }

    @Test
    public void threeOrMorePriorClaimsAreReferred() {
        Map<String, Object> three = preview(f.quoteBody(f.customerId, propertyWith("priorClaims5yr", Integer.valueOf(3))));
        assertEquals("REFERRED", three.get("outcome"));
        assertEquals(java.util.Arrays.asList("CLAIMS"), codes(three.get("referralReasons")));
        assertEquals("C3P", PolicyFixture.map(PolicyFixture.map(three.get("factors")).get("CLAIMS")).get("code"));
        Map<String, Object> two = preview(f.quoteBody(f.customerId, propertyWith("priorClaims5yr", Integer.valueOf(2))));
        assertEquals("QUOTE", two.get("outcome"));
        assertEquals("C2", PolicyFixture.map(PolicyFixture.map(two.get("factors")).get("CLAIMS")).get("code"));
    }

    @Test
    public void totalInsuredValueAboveTwoMillionIsReferred() {
        int prop = propertyWith("replacementValue", "2000000.00");
        Map<String, Object> req = f.quoteBody(f.customerId, prop);
        // DWELL 1,900,000 + OTHSTR 100,000 + PERSPROP 100,000 = 2,100,000 (limits are within their own ranges).
        override(req, "coverages", PolicyFixture.coverages("DWELL", "1900000.00", "OTHSTR", "100000.00", "PERSPROP",
                "100000.00"));
        Map<String, Object> ws = preview(req);
        assertEquals("2100000.00", ws.get("tiv"));
        assertEquals(java.util.Arrays.asList("TIV"), codes(ws.get("referralReasons")));
        assertEquals("REFERRED", ws.get("outcome"));
        // Exactly 2,000,000 is not above the limit.
        override(req, "coverages", PolicyFixture.coverages("DWELL", "1900000.00", "OTHSTR", "50000.00", "PERSPROP",
                "50000.00"));
        Map<String, Object> edge = preview(req);
        assertEquals("2000000.00", edge.get("tiv"));
        assertEquals("QUOTE", edge.get("outcome"));
    }

    @Test
    public void dwellingBelowEightyPercentOfReplacementValueIsReferred() {
        // Replacement value 300,000: 80% is 240,000.
        Map<String, Object> low = f.quoteBody();
        override(low, "coverages", PolicyFixture.coverages("DWELL", "239999.00"));
        Map<String, Object> ws = preview(low);
        assertEquals(java.util.Arrays.asList("ITV"), codes(ws.get("referralReasons")));
        assertEquals("REFERRED", ws.get("outcome"));
        Map<String, Object> edge = f.quoteBody();
        override(edge, "coverages", PolicyFixture.coverages("DWELL", "240000.00"));
        assertEquals("QUOTE", preview(edge).get("outcome"));
    }

    @Test
    public void severalReasonsAreAllListed() {
        int prop = propertyWith("yearBuilt", Integer.valueOf(1940), "protectionClass", Integer.valueOf(10),
                "priorClaims5yr", Integer.valueOf(4));
        Map<String, Object> ws = preview(f.quoteBody(f.customerId, prop));
        List<String> reasons = codes(ws.get("referralReasons"));
        assertTrue(reasons.toString(), reasons.contains("PROP_AGE"));
        assertTrue(reasons.toString(), reasons.contains("PROT_CLASS"));
        assertTrue(reasons.toString(), reasons.contains("CLAIMS"));
        assertEquals(3, reasons.size());
    }

    @Test
    public void creditBelowFiveFiftyIsDeclined() throws Exception {
        int low = f.newCustomer("Lowcredit", "Lee", 549);
        int prop = f.newProperty(low, null);
        Map<String, Object> ws = preview(f.quoteBody(low, prop));
        assertEquals("DECLINED", ws.get("outcome"));
        assertEquals(java.util.Arrays.asList("CREDIT"), codes(ws.get("declineReasons")));
        assertEquals("SUBSTANDARD", PolicyFixture.map(PolicyFixture.map(ws.get("factors")).get("CREDIT")).get("code"));
        // A quote on a declined rating is stored as DECLINED, with no referral rows, and cannot be bound.
        int id = f.quote(f.quoteBody(low, prop));
        assertEquals("DECLINED", f.statusOf(id));
        assertEquals(0, f.count("SELECT COUNT(*) FROM UW_REFERRAL WHERE POLICY_ID = ?", Integer.valueOf(id)));
        Map<String, Object> bind = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(id), "rowVersion",
                Integer.valueOf(f.rowVersion(id)));
        assertEquals("E_STATE", TestEnv.codeOf(bind));
        assertEquals("DECLINED", f.statusOf(id));
    }

    @Test
    public void creditOfExactlyFiveFiftyIsNotDeclined() throws Exception {
        int edge = f.newCustomer("Edgecredit", "Eve", 550);
        int prop = f.newProperty(edge, null);
        Map<String, Object> ws = preview(f.quoteBody(edge, prop));
        assertEquals("QUOTE", ws.get("outcome"));
        assertTrue(codes(ws.get("declineReasons")).isEmpty());
        assertEquals("1.2000", PolicyFixture.map(PolicyFixture.map(ws.get("factors")).get("CREDIT")).get("value"));
    }

    @Test
    public void aStoredReferredQuoteGetsOnePendingReferralPerReason() throws Exception {
        int prop = propertyWith("protectionClass", Integer.valueOf(9), "priorClaims5yr", Integer.valueOf(3));
        int id = f.quote(f.quoteBody(f.customerId, prop));
        assertEquals("REFERRED", f.statusOf(id));
        List<Map<String, Object>> rows = f.rows("SELECT REASON_CODE, STATUS_CODE FROM UW_REFERRAL WHERE POLICY_ID = ? "
                + "ORDER BY REFERRAL_ID", Integer.valueOf(id));
        assertEquals(2, rows.size());
        for (Map<String, Object> r : rows) {
            assertEquals("PENDING", r.get("statusCode"));
        }
    }

    // ------------------------------------------------------------------ validation

    private Map<String, String> fieldErrors(Map<String, Object> envelope) {
        assertEquals("E_VALIDATION", TestEnv.codeOf(envelope));
        Map<String, Object> err = PolicyFixture.map(envelope.get("error"));
        Map<String, String> out = new LinkedHashMap<String, String>();
        Object fields = err.get("fields");
        assertNotNull("error should carry the offending fields", fields);
        for (Map.Entry<String, Object> e : PolicyFixture.map(fields).entrySet()) {
            out.put(e.getKey(), String.valueOf(e.getValue()));
        }
        return out;
    }

    @Test
    public void aMissingRequiredFieldIsNamed() {
        Map<String, Object> req = f.quoteBody();
        req.remove("effectiveDate");
        Map<String, Object> env = f.callMap("agent1", "policy", "ratePreview", req);
        assertTrue(fieldErrors(env).containsKey("effectiveDate"));
    }

    @Test
    public void coverageWithoutDwellingIsRefused() {
        Map<String, Object> req = override(f.quoteBody(), "coverages", PolicyFixture.coverages("LIAB", "300000.00"));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", req)).containsKey("coverages"));
    }

    @Test
    public void coverageLimitOutsideItsRangeIsRefused() {
        // DWELL minimum is 50,000 and maximum 2,000,000; MEDPAY maximum is 25,000.
        Map<String, Object> low = override(f.quoteBody(), "coverages", PolicyFixture.coverages("DWELL", "49999.00"));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", low)).containsKey("coverages"));
        Map<String, Object> high = override(f.quoteBody(), "coverages",
                PolicyFixture.coverages("DWELL", "300000.00", "MEDPAY", "25001.00"));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", high)).containsKey("coverages"));
    }

    @Test
    public void unknownAndDuplicateCoveragesAreRefused() {
        Map<String, Object> unknown = override(f.quoteBody(), "coverages",
                PolicyFixture.coverages("DWELL", "300000.00", "BOGUS", "1000.00"));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", unknown)).containsKey("coverages"));
        Map<String, Object> twice = override(f.quoteBody(), "coverages",
                PolicyFixture.coverages("DWELL", "300000.00", "DWELL", "310000.00"));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", twice)).containsKey("coverages"));
    }

    @Test
    public void deductibleAndTermMustBeOneOfTheOffered() {
        Map<String, Object> ded = override(f.quoteBody(), "deductible", Integer.valueOf(750));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", ded)).containsKey("deductible"));
        Map<String, Object> term = override(f.quoteBody(), "termMonths", Integer.valueOf(9));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", term)).containsKey("termMonths"));
        Map<String, Object> type = override(f.quoteBody(), "policyType", "HO9");
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", type)).containsKey("policyType"));
    }

    @Test
    public void unknownCustomerPropertyOfAnotherCustomerAndInactivePlanAreRefused() throws Exception {
        Map<String, Object> noCust = override(f.quoteBody(), "customerId", Integer.valueOf(99999));
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", noCust)).containsKey("customerId"));
        int other = f.newCustomer("Other", "Olga", 700);
        int theirs = f.newProperty(other, null);
        Map<String, Object> mismatch = f.quoteBody(f.customerId, theirs);
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", mismatch)).containsKey("propertyId"));
        Map<String, Object> plan = override(f.quoteBody(), "paymentPlanCode", "NOSUCH");
        assertTrue(fieldErrors(f.callMap("agent1", "policy", "ratePreview", plan)).containsKey("paymentPlanCode"));
    }

    @Test
    public void ratePreviewSavesNothing() throws Exception {
        long before = f.count("SELECT COUNT(*) FROM POLICY");
        preview(f.quoteBody());
        assertEquals(before, f.count("SELECT COUNT(*) FROM POLICY"));
    }

    @Test
    public void anAuditorMayNotRateOrQuote() throws Exception {
        long before = f.auditCount("policy/ratePreview", "DENIED");
        Map<String, Object> env = f.callMap("aud1", "policy", "ratePreview", f.quoteBody());
        assertEquals("E_DENIED", TestEnv.codeOf(env));
        assertEquals(before + 1, f.auditCount("policy/ratePreview", "DENIED"));
        assertEquals("E_DENIED", TestEnv.codeOf(f.callMap("aud1", "policy", "quote", f.quoteBody())));
    }

    @Test
    public void quoteWritesPolicyCoveragesHistoryAndAudit() throws Exception {
        int id = f.quote();
        Map<String, Object> pol = f.row("SELECT * FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(id));
        assertEquals("QUOTE", pol.get("statusCode"));
        assertEquals("1336.37", pol.get("basePremium").toString());
        assertEquals("40.09", pol.get("taxAmt").toString());
        assertEquals("25.00", pol.get("feeAmt").toString());
        assertEquals("1401.46", pol.get("totalPremium").toString());
        assertEquals("2026-06-01", pol.get("effectiveDate").toString());
        assertEquals("2027-06-01", pol.get("expirationDate").toString());
        assertEquals(6, f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals("1336.37", f.scalar("SELECT SUM(PREMIUM_AMT) FROM POLICY_COVERAGE WHERE POLICY_ID = ?",
                Integer.valueOf(id)).toString());
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'QUOTE' "
                + "AND TO_STATUS = 'QUOTE'", Integer.valueOf(id)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'policy/quote' AND ENTITY_ID = ? "
                + "AND OUTCOME = 'SUCCESS'", String.valueOf(id)));
        assertFalse(((String) pol.get("policyNo")).length() == 0);
    }
}
