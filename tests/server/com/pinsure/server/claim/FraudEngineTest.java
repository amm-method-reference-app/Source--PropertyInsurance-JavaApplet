package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.fields;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.list;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/** Fraud indicators, the score cap, the SIU threshold, the SIU task and the disposition. */
public class FraudEngineTest {
    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("fraudengine");
    }

    /** Reports a claim and returns the fnol response data. */
    private Map<String, Object> report(int policyId, String lossDate, String lossType, String estimate, boolean police) {
        return ok(f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policyId), "lossDate", lossDate,
                "lossType", lossType, "lossDescription", "Synthetic test loss", "lossEstimate", estimate,
                "policeReportFlag", Boolean.valueOf(police)));
    }

    private static int claimIdOf(Map<String, Object> fnolData) {
        return id(map(fnolData.get("claim")).get("claimId"));
    }

    private static int scoreOf(Map<String, Object> fnolData) {
        return id(map(fnolData.get("fraud")).get("score"));
    }

    private static String triggeredOf(Map<String, Object> fnolData) {
        return String.valueOf(map(fnolData.get("fraud")).get("triggered"));
    }

    private Map<String, Object> rescore(int claimId) {
        return ok(f.call("mgr1", "claim", "fraudScore", "claimId", Integer.valueOf(claimId)));
    }

    // ------------------------------------------------------------------ single indicators

    @Test
    public void aPlainClaimScoresZero() {
        Map<String, Object> data = report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "1234.56", true);
        assertEquals(0, scoreOf(data));
        assertEquals("[]", triggeredOf(data));
        assertEquals(Boolean.FALSE, map(data.get("fraud")).get("siuReferred"));
        assertEquals(0, id(map(data.get("claim")).get("fraudScore")));
        assertEquals(0, id(map(data.get("claim")).get("siuFlag")));
    }

    /** A fresh ACTIVE policy on its own property, so claims from other cases do not count as prior claims. */
    private int freshPolicy(String policyNo) throws Exception {
        return f.addPolicyOn(f.addProperty(0), policyNo, "ACTIVE", "2026-01-01", "2027-01-01", "900.00", null);
    }

    @Test
    public void roundEstimateFiresOnlyForPositiveMultiplesOf5000() throws Exception {
        String[][] cases = {{"5000.00", "5"}, {"10000.00", "5"}, {"5000.01", "0"}, {"4999.99", "0"}, {"0.00", "0"}};
        for (int i = 0; i < cases.length; i++) {
            Map<String, Object> data = report(freshPolicy("PL-R-" + i), ClaimFixture.LOSS_DATE, "WATER", cases[i][0], true);
            assertEquals(cases[i][0], Integer.parseInt(cases[i][1]), scoreOf(data));
            assertEquals(cases[i][0], Integer.parseInt(cases[i][1]) == 0 ? "[]" : "[ROUND_ESTIMATE]", triggeredOf(data));
        }
    }

    @Test
    public void highEstimateFiresAboveHalfTheDwellingLimit() {
        // DWELL is 300000.00, half is 150000.00; 150000.00 is also a multiple of 5000, so ROUND_ESTIMATE joins it
        Map<String, Object> atHalf = report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "150000.00", true);
        assertEquals("[ROUND_ESTIMATE]", triggeredOf(atHalf));
        Map<String, Object> above = report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "150000.01", true);
        assertEquals("[HIGH_ESTIMATE]", triggeredOf(above));
        assertEquals(15, scoreOf(above));
    }

    @Test
    public void lateReportFiresWhenReportedMoreThan30DaysAfterTheLoss() {
        // the clock reads 2026-06-01
        assertEquals("[]", triggeredOf(report(f.policyId, "2026-05-02", "WATER", "100.00", true)));
        Map<String, Object> late = report(f.policyId, "2026-05-01", "WATER", "100.00", true);
        assertEquals("[LATE_REPORT]", triggeredOf(late));
        assertEquals(15, scoreOf(late));
    }

    @Test
    public void recentPolicyFiresForNewBusinessLossesWithin60DaysOfInception() throws Exception {
        int within = f.addPolicyOn(f.addProperty(0), "PL-T-0002", "ACTIVE", "2026-04-01", "2027-04-01", "900.00", null);
        Map<String, Object> hit = report(within, "2026-05-31", "WATER", "100.00", true); // day 60
        assertEquals("[RECENT_POLICY]", triggeredOf(hit));
        assertEquals(20, scoreOf(hit));
        // day 0; the loss is also 61 days old on the 2026-06-01 clock, so LATE_REPORT fires as well
        assertEquals("[LATE_REPORT, RECENT_POLICY]", triggeredOf(report(within, "2026-04-01", "WATER", "100.00", true)));
        int outside = f.addPolicyOn(f.addProperty(0), "PL-T-0003", "ACTIVE", "2026-03-31", "2027-03-31", "900.00", null);
        assertEquals("[]", triggeredOf(report(outside, "2026-05-31", "WATER", "100.00", true))); // day 61
        // the day before inception is outside the policy term, so it is refused before scoring
        assertEquals("E_STATE", TestEnv.codeOf(f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(within),
                "lossDate", "2026-03-31", "lossType", "WATER", "lossDescription", "x", "lossEstimate", "1.00")));
        // a renewal (a prior policy on file) never counts as new business
        int renewal = f.addPolicyOn(f.addProperty(0), "PL-T-0004", "ACTIVE", "2026-04-01", "2027-04-01", "900.00",
                Integer.valueOf(f.policyId));
        assertEquals("[]", triggeredOf(report(renewal, "2026-05-31", "WATER", "100.00", true)));
    }

    @Test
    public void priorClaimsCountsTheStoredFiveYearHistoryPlusClaimsOnFile() throws Exception {
        int twoPrior = f.addPolicyOn(f.addProperty(2), "PL-T-0005", "ACTIVE", "2026-01-01", "2027-01-01", "900.00", null);
        Map<String, Object> hit = report(twoPrior, ClaimFixture.LOSS_DATE, "WATER", "100.00", true);
        assertEquals("[PRIOR_CLAIMS]", triggeredOf(hit));
        assertEquals(15, scoreOf(hit));

        int onePrior = f.addPolicyOn(f.addProperty(1), "PL-T-0006", "ACTIVE", "2026-01-01", "2027-01-01", "900.00", null);
        assertEquals("[]", triggeredOf(report(onePrior, ClaimFixture.LOSS_DATE, "WATER", "100.00", true)));
        // the first claim is now on file, so the second one sees 1 + 1
        assertEquals("[PRIOR_CLAIMS]", triggeredOf(report(onePrior, ClaimFixture.LOSS_DATE, "WATER", "100.00", true)));

        // the default property has no history: the third claim on it is the first to fire
        assertEquals("[]", triggeredOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true)));
        assertEquals("[]", triggeredOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true)));
        assertEquals("[PRIOR_CLAIMS]", triggeredOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true)));
    }

    @Test
    public void noPoliceReportFiresOnlyForTheftVandalismAndFire() throws Exception {
        String[][] cases = {{"THEFT", "10"}, {"VANDALISM", "10"}, {"FIRE", "10"}, {"WATER", "0"}, {"WIND", "0"},
            {"HAIL", "0"}, {"LIABILITY", "0"}, {"OTHER", "0"}};
        for (int i = 0; i < cases.length; i++) {
            int policy = freshPolicy("PL-P-" + i);
            Map<String, Object> without = report(policy, ClaimFixture.LOSS_DATE, cases[i][0], "100.00", false);
            assertEquals(cases[i][0], Integer.parseInt(cases[i][1]), scoreOf(without));
            Map<String, Object> with = report(policy, ClaimFixture.LOSS_DATE, cases[i][0], "100.00", true);
            assertEquals(cases[i][0] + " with report", 0, scoreOf(with));
        }
    }

    @Test
    public void paymentArrearsNeedsAnOpenOrPartialInvoiceThatIsPastDue() throws Exception {
        int claimId = claimIdOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true));
        f.addInvoice(f.policyId, "2026-06-01", "OPEN"); // due today: not past due
        f.addInvoice(f.policyId, "2026-04-01", "PAID");
        f.addInvoice(f.policyId, "2026-04-01", "VOID");
        assertEquals(0, id(map(rescore(claimId).get("score")).get("score")));
        f.addInvoice(f.policyId, "2026-05-31", "PARTIAL");
        Map<String, Object> score = map(rescore(claimId).get("score"));
        assertEquals(10, id(score.get("score")));
        assertEquals("[PAYMENT_ARREARS]", String.valueOf(score.get("triggered")));
    }

    @Test
    public void limitIncreaseLooksBack90DaysFromTheLossAndIgnoresDecreases() throws Exception {
        int claimId = claimIdOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true));
        f.addEndorsement(f.policyId, "2026-02-18", "DWELL", "250000.00", "300000.00"); // 91 days before the loss
        f.addEndorsement(f.policyId, "2026-04-01", "OTHSTR", "30000.00", "20000.00"); // a decrease
        f.addEndorsement(f.policyId, "2026-05-21", "PERSPROP", "100000.00", "150000.00"); // after the loss
        assertEquals(0, id(map(rescore(claimId).get("score")).get("score")));
        f.addEndorsement(f.policyId, "2026-02-19", "LOSSUSE", "50000.00", "60000.00"); // 90 days before the loss
        Map<String, Object> score = map(rescore(claimId).get("score"));
        assertEquals(20, id(score.get("score")));
        assertEquals("[LIMIT_INCREASE]", String.valueOf(score.get("triggered")));
    }

    // ------------------------------------------------------------------ cap, threshold, weights

    /** A claim that trips every indicator (a raw total of 110). */
    private int everyIndicator() throws Exception {
        int property = f.addProperty(2);
        int policy = f.addPolicyOn(property, "PL-T-0010", "ACTIVE", "2026-03-15", "2027-03-15", "900.00", null);
        f.addInvoice(policy, "2026-05-01", "OPEN");
        f.addEndorsement(policy, "2026-03-20", "DWELL", "250000.00", "300000.00");
        return policy;
    }

    @Test
    public void theScoreIsCappedAt100() throws Exception {
        int policy = everyIndicator();
        Map<String, Object> data = report(policy, "2026-04-01", "THEFT", "200000.00", false);
        assertEquals(100, scoreOf(data));
        assertEquals("[HIGH_ESTIMATE, LATE_REPORT, LIMIT_INCREASE, NO_POLICE_REPORT, PAYMENT_ARREARS, PRIOR_CLAIMS, "
                + "RECENT_POLICY, ROUND_ESTIMATE]", triggeredOf(data));
        assertEquals(Boolean.TRUE, map(data.get("fraud")).get("siuReferred"));
        int claimId = claimIdOf(data);
        assertEquals(100, id(f.scalar("SELECT FRAUD_SCORE FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(100, id(f.scalar("SELECT SCORE FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(1, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
    }

    /** Raw total of exactly 70 without RECENT_POLICY or LIMIT_INCREASE: 15 + 5 + 15 + 10 + 10 + 15. */
    private int seventyPoints() throws Exception {
        int policy = f.addPolicyOn(f.addProperty(2), "PL-T-0011", "ACTIVE", "2026-01-01", "2027-01-01", "900.00", null);
        f.addInvoice(policy, "2026-05-01", "OPEN");
        return policy;
    }

    @Test
    public void aScoreOf70IsReferredAndAScoreOf65IsNot() throws Exception {
        int policy = seventyPoints();
        Map<String, Object> below = report(policy, "2026-04-01", "THEFT", "200000.01", false);
        assertEquals(65, scoreOf(below));
        assertEquals(Boolean.FALSE, map(below.get("fraud")).get("siuReferred"));
        assertEquals(0, id(map(below.get("claim")).get("siuFlag")));
        Map<String, Object> at = report(policy, "2026-04-01", "THEFT", "200000.00", false);
        assertEquals(70, scoreOf(at));
        assertEquals(Boolean.TRUE, map(at.get("fraud")).get("siuReferred"));
        assertEquals(1, id(map(at.get("claim")).get("siuFlag")));
    }

    @Test
    public void aScoreOf69IsNotReferredWhenAWeightIsLowered() throws Exception {
        f.exec("UPDATE FRAUD_INDICATOR SET WEIGHT = 14 WHERE INDICATOR_CODE = 'PRIOR_CLAIMS'");
        int policy = seventyPoints();
        Map<String, Object> data = report(policy, "2026-04-01", "THEFT", "200000.00", false);
        assertEquals(69, scoreOf(data));
        assertEquals(Boolean.FALSE, map(data.get("fraud")).get("siuReferred"));
        assertEquals(0, id(map(data.get("claim")).get("siuFlag")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE TITLE LIKE 'SIU review%'"));
    }

    @Test
    public void theThresholdComesFromTheSetting() throws Exception {
        int policy = seventyPoints();
        f.setConfig("FRAUD_SIU_THRESHOLD", "71");
        assertEquals(Boolean.FALSE, map(report(policy, "2026-04-01", "THEFT", "200000.00", false).get("fraud"))
                .get("siuReferred"));
        f.setConfig("FRAUD_SIU_THRESHOLD", "70");
        assertEquals(Boolean.TRUE, map(report(policy, "2026-04-01", "THEFT", "200000.00", false).get("fraud"))
                .get("siuReferred"));
        f.setConfig("FRAUD_SIU_THRESHOLD", "5");
        assertEquals(Boolean.TRUE, map(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "5000.00", true).get("fraud"))
                .get("siuReferred"));
    }

    @Test
    public void inactiveIndicatorsAreIgnored() throws Exception {
        f.exec("UPDATE FRAUD_INDICATOR SET ACTIVE_FLAG = 0 WHERE INDICATOR_CODE = 'ROUND_ESTIMATE'");
        assertEquals(0, scoreOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "5000.00", true)));
    }

    @Test
    public void scoringTheSameClaimTwiceGivesTheSameAnswer() throws Exception {
        int policy = seventyPoints();
        int claimId = claimIdOf(report(policy, "2026-04-01", "THEFT", "200000.00", false));
        Map<String, Object> a = map(rescore(claimId).get("score"));
        Map<String, Object> b = map(rescore(claimId).get("score"));
        assertEquals(a.get("score"), b.get("score"));
        assertEquals(a.get("triggered"), b.get("triggered"));
        // the claim itself is part of "other claims on the property" only for other claims, never for itself
        assertEquals(70, id(a.get("score")));
        assertEquals(3, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    // ------------------------------------------------------------------ SIU referral

    @Test
    public void aReferralOpensOneHighPriorityTaskAndOneNotification() throws Exception {
        int policy = seventyPoints();
        Map<String, Object> data = report(policy, "2026-04-01", "THEFT", "200000.00", false);
        int claimId = claimIdOf(data);
        String claimNo = f.claimNo(claimId);
        List<Map<String, Object>> siu = f.rows("SELECT TITLE, ASSIGNED_TO, PRIORITY, STATUS_CODE, DUE_DATE FROM TASK "
                + "WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId));
        assertEquals(1, siu.size());
        assertEquals("SIU review " + claimNo, siu.get(0).get("title"));
        assertEquals("mgr1", siu.get(0).get("assignedTo"));
        assertEquals("HIGH", siu.get(0).get("priority"));
        assertEquals("OPEN", siu.get(0).get("statusCode"));
        assertEquals("HIGH", f.scalar("SELECT PRIORITY FROM TASK WHERE TITLE = ?", "Assign claim " + claimNo));
        assertEquals(1, f.count("SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'mgr1' AND SOURCE_REF = ? "
                + "AND SUBJECT_TEXT LIKE 'SIU referral%'", claimNo));

        // scoring again never adds a second task, notification or flag change
        rescore(claimId);
        rescore(claimId);
        assertEquals(1, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM NOTIFICATION WHERE SOURCE_REF = ? AND SUBJECT_TEXT LIKE 'SIU referral%'",
                claimNo));
        assertEquals(3, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ? AND SIU_REFERRED = 1",
                Integer.valueOf(claimId)));
        assertEquals(2, f.auditCount("claim/fraudScore", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
    }

    @Test
    public void aClaimThatCrossesTheThresholdLaterIsReferredThen() throws Exception {
        int policy = seventyPoints();
        int claimId = claimIdOf(report(policy, "2026-04-01", "THEFT", "200000.01", false)); // 65
        assertEquals(0, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        f.exec("UPDATE CLAIM SET LOSS_ESTIMATE = 200000.00 WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        Map<String, Object> score = map(rescore(claimId).get("score"));
        assertEquals(70, id(score.get("score")));
        assertEquals(Boolean.TRUE, score.get("siuReferred"));
        assertEquals(1, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(1, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId)));
    }

    @Test
    public void clearedDispositionLowersTheFlagAndClosesTheTask() throws Exception {
        int claimId = claimIdOf(report(seventyPoints(), "2026-04-01", "THEFT", "200000.00", false));
        Map<String, Object> data = ok(f.call("mgr1", "claim", "fraudDisposition", "claimId", Integer.valueOf(claimId),
                "disposition", "CLEARED", "note", "Receipts verified"));
        assertEquals("CLEARED", data.get("disposition"));
        assertEquals(0, id(map(data.get("claim")).get("siuFlag")));
        assertEquals("DONE", f.scalar("SELECT STATUS_CODE FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId)));
        assertEquals(1, f.auditCount("claim/fraudDisposition", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        assertTrue(String.valueOf(f.row("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'claim/fraudDisposition'")
                .get("detail")).contains("Receipts verified"));
        // a later score keeps the cleared flag down and does not reopen the review
        rescore(claimId);
        assertEquals(0, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'SIU review%' AND STATUS_CODE = 'OPEN'", Integer.valueOf(claimId)));
        // the claim is no longer referred, so a second disposition is a state error
        Map<String, Object> again = f.call("mgr1", "claim", "fraudDisposition", "claimId", Integer.valueOf(claimId),
                "disposition", "CLEARED", "note", "again");
        assertEquals("E_STATE", TestEnv.codeOf(again));
        assertTrue(message(again).contains("not referred"));
    }

    @Test
    public void confirmedDispositionKeepsTheFlagAndOpensAnInspection() throws Exception {
        int claimId = claimIdOf(report(seventyPoints(), "2026-04-01", "THEFT", "200000.00", false));
        Map<String, Object> data = ok(f.call("mgr1", "claim", "fraudDisposition", "claimId", Integer.valueOf(claimId),
                "disposition", "CONFIRMED", "note", "Pattern matches a known ring"));
        assertEquals("CONFIRMED", data.get("disposition"));
        assertEquals(1, id(map(data.get("claim")).get("siuFlag")));
        List<Map<String, Object>> activities = f.rows("SELECT ACTIVITY_TYPE, STATUS_CODE, DESCRIPTION FROM CLAIM_ACTIVITY "
                + "WHERE CLAIM_ID = ? AND ACTIVITY_TYPE = 'INSPECTION'", Integer.valueOf(claimId));
        assertEquals(1, activities.size());
        assertEquals("OPEN", activities.get(0).get("statusCode"));
        assertTrue(String.valueOf(activities.get(0).get("description")).contains("Pattern matches a known ring"));
        assertEquals("DONE", f.scalar("SELECT STATUS_CODE FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId)));
    }

    @Test
    public void dispositionValidationAndPermissions() throws Exception {
        int clean = claimIdOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true));
        Map<String, Object> notReferred = f.call("mgr1", "claim", "fraudDisposition", "claimId", Integer.valueOf(clean),
                "disposition", "CLEARED", "note", "n/a");
        assertEquals("E_STATE", TestEnv.codeOf(notReferred));
        Map<String, Object> none = f.call("mgr1", "claim", "fraudDisposition", "claimId", Integer.valueOf(clean));
        assertEquals("E_VALIDATION", TestEnv.codeOf(none));
        assertEquals("Required", fields(none).get("disposition"));
        assertEquals("Required", fields(none).get("note"));
        Map<String, Object> bad = f.call("mgr1", "claim", "fraudDisposition", "claimId", Integer.valueOf(clean),
                "disposition", "MAYBE", "note", "x");
        assertEquals("Not an allowed value", fields(bad).get("disposition"));
        assertEquals("E_DENIED", TestEnv.codeOf(f.call("adj1", "claim", "fraudDisposition", "claimId",
                Integer.valueOf(clean), "disposition", "CLEARED", "note", "x")));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("mgr1", "claim", "fraudScore", "claimId", "99999")));
    }

    // ------------------------------------------------------------------ fraud queue

    @Test
    public void theFraudQueueIsOrderedByScoreAndCanShowOnlyReferrals() throws Exception {
        int low = claimIdOf(report(f.policyId, ClaimFixture.LOSS_DATE, "WATER", "100.00", true)); // 0
        int mid = claimIdOf(report(f.policyId, ClaimFixture.LOSS_DATE, "THEFT", "100.00", false)); // 10
        int high = claimIdOf(report(everyIndicator(), "2026-04-01", "THEFT", "200000.00", false)); // 100
        List<Map<String, Object>> rows = list(ok(f.call("mgr1", "claim", "fraudQueue")).get("rows"));
        assertEquals(3, rows.size());
        assertEquals(high, id(rows.get(0).get("claimId")));
        assertEquals(mid, id(rows.get(1).get("claimId")));
        assertEquals(low, id(rows.get(2).get("claimId")));
        assertEquals(100, id(rows.get(0).get("fraudScore")));
        assertEquals(1, id(rows.get(0).get("siuFlag")));
        List<Map<String, Object>> siu = list(ok(f.call("mgr1", "claim", "fraudQueue", "onlySiu", Boolean.TRUE)).get("rows"));
        assertEquals(1, siu.size());
        assertEquals(high, id(siu.get(0).get("claimId")));
    }

    // ------------------------------------------------------------------ the pure scoring step

    @Test
    public void totalSumsActiveWeightsCapsAndListsCodes() {
        Map<String, Integer> weights = new LinkedHashMap<String, Integer>();
        weights.put("A", Integer.valueOf(40));
        weights.put("B", Integer.valueOf(35));
        weights.put("C", Integer.valueOf(30));
        weights.put("D", Integer.valueOf(1));
        List<String> out = new ArrayList<String>();
        assertEquals(0, FraudEngine.total(weights, new HashSet<String>(), out));
        assertTrue(out.isEmpty());
        Set<String> hits = new HashSet<String>(Arrays.asList("B", "D", "UNKNOWN"));
        assertEquals(36, FraudEngine.total(weights, hits, out));
        assertEquals("[B, D]", out.toString());
        out.clear();
        assertEquals(100, FraudEngine.total(weights, new HashSet<String>(Arrays.asList("A", "B", "C")), out));
        assertEquals("[A, B, C]", out.toString());
        out.clear();
        assertEquals(66, FraudEngine.total(weights, new HashSet<String>(Arrays.asList("B", "C", "D")), out));
    }

    @Test
    public void theSeededWeightsMatchTheContract() throws Exception {
        Map<String, Integer> weights;
        java.sql.Connection c = f.t.env.db().open();
        try {
            weights = FraudEngine.activeWeights(c);
        } finally {
            com.pinsure.server.Db.closeQuietly(c);
        }
        assertEquals(8, weights.size());
        assertEquals(15, weights.get("LATE_REPORT").intValue());
        assertEquals(20, weights.get("RECENT_POLICY").intValue());
        assertEquals(15, weights.get("HIGH_ESTIMATE").intValue());
        assertEquals(15, weights.get("PRIOR_CLAIMS").intValue());
        assertEquals(10, weights.get("NO_POLICE_REPORT").intValue());
        assertEquals(10, weights.get("PAYMENT_ARREARS").intValue());
        assertEquals(5, weights.get("ROUND_ESTIMATE").intValue());
        assertEquals(20, weights.get("LIMIT_INCREASE").intValue());
        assertEquals("[HIGH_ESTIMATE, LATE_REPORT, LIMIT_INCREASE, NO_POLICE_REPORT, PAYMENT_ARREARS, PRIOR_CLAIMS, "
                + "RECENT_POLICY, ROUND_ESTIMATE]", weights.keySet().toString());
    }
}
