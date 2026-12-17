package com.pinsure.server.jobs;

import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.money;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.claim.ClaimFixture;

/**
 * FRAUD_SCORING, RESERVE_REVIEW and REINSURANCE. The job runner is not part of this test's classpath, so the jobs are
 * driven the way the runner drives them: {@code select} once, then {@code process} for each item in its own
 * transaction (see {@link ClaimFixture#runJob}). The clock is fixed at 2026-06-01 09:00 and is moved by hand.
 */
public class ClaimJobsTest {
    private static final int WEEK_MINUTES = 7 * 24 * 60;

    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("claimjobs");
    }

    // ------------------------------------------------------------------ helpers

    private static List<Object> ids(int... values) {
        List<Object> out = new ArrayList<Object>();
        for (int i = 0; i < values.length; i++) {
            out.add(Integer.valueOf(values[i]));
        }
        return out;
    }

    private static void assertRun(int[] actual, int read, int okCount, int failed) {
        assertEquals("items read", read, actual[0]);
        assertEquals("items ok", okCount, actual[1]);
        assertEquals("items failed", failed, actual[2]);
    }

    /** Runs one item in its own transaction as the batch user; rolls back and rethrows when it fails. */
    private void process(final Job job, final Object item) throws Exception {
        f.runAs("batch", new ClaimFixture.Block() {
            public void run(Ctx ctx) throws Exception {
                job.process(ctx, item);
            }
        });
    }

    private void setStatus(int claimId, String status) throws Exception {
        f.exec("UPDATE CLAIM SET STATUS_CODE = ? WHERE CLAIM_ID = ?", status, Integer.valueOf(claimId));
    }

    private void dropScores(int claimId) throws Exception {
        f.exec("DELETE FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
    }

    /** A new claim whose fraud score rows are removed, so it looks like a claim that was never scored. */
    private int unscoredClaim(String estimate) throws Exception {
        int claimId = f.fnol(estimate);
        dropScores(claimId);
        return claimId;
    }

    private String auditDetail(String action, int claimOrPolicyId) throws Exception {
        return (String) f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = ? AND ENTITY_ID = ?", action,
                String.valueOf(claimOrPolicyId));
    }

    private int fnolOn(int policy, String lossDate, String lossType, String estimate, boolean police) {
        Map<String, Object> data = ok(f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policy), "lossDate",
                lossDate, "lossType", lossType, "lossDescription", "Synthetic test loss", "lossEstimate", estimate,
                "policeReportFlag", Boolean.valueOf(police)));
        return id(map(data.get("claim")).get("claimId"));
    }

    /** A claim that trips every fraud indicator (score 100). */
    private int highScoreClaim() throws Exception {
        int policy = f.addPolicyOn(f.addProperty(2), "PL-T-0010", "ACTIVE", "2026-03-15", "2027-03-15", "900.00", null);
        f.addInvoice(policy, "2026-05-01", "OPEN");
        f.addEndorsement(policy, "2026-03-20", "DWELL", "250000.00", "300000.00");
        return fnolOn(policy, "2026-04-01", "THEFT", "200000.00", false);
    }

    /** A claim that scores 65 under the default weights (just below the SIU threshold of 70). */
    private int sixtyFiveClaim() throws Exception {
        int policy = f.addPolicyOn(f.addProperty(2), "PL-T-0011", "ACTIVE", "2026-01-01", "2027-01-01", "900.00", null);
        f.addInvoice(policy, "2026-05-01", "OPEN");
        return fnolOn(policy, "2026-04-01", "THEFT", "200000.01", false);
    }

    private long siuTasks(int claimId) throws Exception {
        return f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId));
    }

    // ------------------------------------------------------------------ job identity

    @Test
    public void everyJobHasADistinctNameAndADescription() {
        Job[] jobs = new Job[] {new FraudScoringJob(), new ReserveReviewJob(), new ReinsuranceJob()};
        assertEquals("FRAUD_SCORING", jobs[0].name());
        assertEquals("RESERVE_REVIEW", jobs[1].name());
        assertEquals("REINSURANCE", jobs[2].name());
        for (int i = 0; i < jobs.length; i++) {
            assertTrue(jobs[i].name() + " has a description", jobs[i].description().trim().length() > 0);
            for (int j = i + 1; j < jobs.length; j++) {
                assertFalse(jobs[i].name().equals(jobs[j].name()));
            }
        }
    }

    // ------------------------------------------------------------------ FRAUD_SCORING

    @Test
    public void unscoredOpenClaimsAreSelectedInIdOrder() throws Exception {
        int a = unscoredClaim("1234.56");
        int b = unscoredClaim("2345.67");
        assertEquals(ids(a, b), f.select(new FraudScoringJob()));
    }

    @Test
    public void aClaimWithAFreshScoreIsNotSelected() throws Exception {
        f.fnol("1234.56"); // the report itself stores a score
        FraudScoringJob job = new FraudScoringJob();
        assertEquals(0, f.select(job).size());
        assertRun(f.runJob(job), 0, 0, 0);
    }

    @Test
    public void onlyOpenClaimsAreSelected() throws Exception {
        int claimId = unscoredClaim("1234.56");
        FraudScoringJob job = new FraudScoringJob();
        String[] open = {"FNOL", "ASSIGNED", "INVESTIGATING", "ASSESSED", "APPROVED", "REOPENED", "LITIGATION"};
        for (int i = 0; i < open.length; i++) {
            setStatus(claimId, open[i]);
            assertEquals(open[i], ids(claimId), f.select(job));
        }
        String[] finished = {"SETTLED", "DENIED", "CLOSED"};
        for (int i = 0; i < finished.length; i++) {
            setStatus(claimId, finished[i]);
            assertEquals(finished[i], 0, f.select(job).size());
        }
    }

    @Test
    public void processStoresTheScoreOnTheClaimAndWritesAnAuditRow() throws Exception {
        int claimId = unscoredClaim("10000.00"); // a round estimate fires one indicator
        assertRun(f.runJob(new FraudScoringJob()), 1, 1, 0);

        Map<String, Object> stored = f.row("SELECT SCORE, TRIGGERED, SIU_REFERRED, SCORED_BY FROM CLAIM_FRAUD_SCORE "
                + "WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        int score = id(stored.get("score"));
        assertTrue("a round estimate scores something", score > 0);
        assertTrue("below the SIU threshold", score < 70);
        assertTrue(String.valueOf(stored.get("triggered")).indexOf("ROUND_ESTIMATE") >= 0);
        assertEquals(0, id(stored.get("siuReferred")));
        assertEquals("batch", stored.get("scoredBy"));
        assertEquals(score, id(f.scalar("SELECT FRAUD_SCORE FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(0, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));

        assertEquals(1, f.auditCount("job/fraudScore", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        assertEquals("score " + score, auditDetail("job/fraudScore", claimId));
        assertEquals("batch", f.scalar("SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'job/fraudScore' "
                + "AND ENTITY_ID = ?", String.valueOf(claimId)));
        assertEquals(0, siuTasks(claimId));
    }

    @Test
    public void aSecondRunRightAfterSelectsNothing() throws Exception {
        int claimId = unscoredClaim("1234.56");
        FraudScoringJob job = new FraudScoringJob();
        assertRun(f.runJob(job), 1, 1, 0);
        assertRun(f.runJob(job), 0, 0, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(1, f.auditCount("job/fraudScore", "SUCCESS"));
    }

    @Test
    public void aScoreIsReplacedOnceItIsMoreThanSevenDaysOld() throws Exception {
        int claimId = f.fnol("1234.56");
        FraudScoringJob job = new FraudScoringJob();
        f.t.clock.advanceMinutes(WEEK_MINUTES);
        assertEquals("exactly seven days old is still recent", 0, f.select(job).size());
        f.t.clock.advanceMinutes(1);
        assertEquals(ids(claimId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(2, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(0, f.select(job).size());
        f.t.clock.advanceMinutes(WEEK_MINUTES + 1);
        assertEquals(ids(claimId), f.select(job));
    }

    @Test
    public void aFirstReferralOpensOneSiuTaskAndLaterRunsDoNotOpenAnother() throws Exception {
        f.setConfig("FRAUD_SIU_THRESHOLD", "101"); // nothing can be referred when the claim is reported
        int claimId = highScoreClaim();
        String claimNo = f.claimNo(claimId);
        assertEquals(100, id(f.scalar("SELECT FRAUD_SCORE FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(0, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(0, siuTasks(claimId));

        f.setConfig("FRAUD_SIU_THRESHOLD", "70");
        f.t.clock.advanceMinutes(WEEK_MINUTES + 1);
        FraudScoringJob job = new FraudScoringJob();
        assertRun(f.runJob(job), 1, 1, 0);

        assertEquals(1, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        List<Map<String, Object>> tasks = f.rows("SELECT TITLE, ASSIGNED_TO, PRIORITY, STATUS_CODE, TASK_KIND FROM TASK "
                + "WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? AND TITLE LIKE 'SIU review%'", Integer.valueOf(claimId));
        assertEquals(1, tasks.size());
        assertEquals("SIU review " + claimNo, tasks.get(0).get("title"));
        assertEquals("mgr1", tasks.get(0).get("assignedTo"));
        assertEquals("HIGH", tasks.get(0).get("priority"));
        assertEquals("OPEN", tasks.get(0).get("statusCode"));
        assertEquals("TASK", tasks.get(0).get("taskKind"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'mgr1' AND SOURCE_REF = ? "
                + "AND SUBJECT_TEXT LIKE 'SIU referral%'", claimNo));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'job/fraudScore' AND ENTITY_ID = ? "
                + "AND DETAIL = 'score 100 SIU'", String.valueOf(claimId)));

        // a week later the claim is scored again: the audit row says SIU again, but nothing new is opened
        f.t.clock.advanceMinutes(WEEK_MINUTES + 1);
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(2, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'job/fraudScore' AND ENTITY_ID = ? "
                + "AND DETAIL = 'score 100 SIU'", String.valueOf(claimId)));
        assertEquals(1, siuTasks(claimId));
        assertEquals(1, f.count("SELECT COUNT(*) FROM NOTIFICATION WHERE SOURCE_REF = ? AND SUBJECT_TEXT LIKE "
                + "'SIU referral%'", claimNo));
    }

    @Test
    public void aScoreBelowTheThresholdIsNotReferredAndTheSettingIsHonoured() throws Exception {
        int claimId = sixtyFiveClaim();
        assertEquals(65, id(f.scalar("SELECT FRAUD_SCORE FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        dropScores(claimId);
        FraudScoringJob job = new FraudScoringJob();
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals("score 65", auditDetail("job/fraudScore", claimId));
        assertEquals(0, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(0, siuTasks(claimId));

        f.setConfig("FRAUD_SIU_THRESHOLD", "65");
        f.t.clock.advanceMinutes(WEEK_MINUTES + 1);
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'job/fraudScore' AND ENTITY_ID = ? "
                + "AND DETAIL = 'score 65 SIU'", String.valueOf(claimId)));
        assertEquals(1, id(f.scalar("SELECT SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId))));
        assertEquals(1, siuTasks(claimId));
    }

    @Test
    public void processingAnUnknownClaimFailsAndLeavesNothingBehind() throws Exception {
        try {
            process(new FraudScoringJob(), Integer.valueOf(987654));
            fail("expected E_NOT_FOUND");
        } catch (ApiException e) {
            assertEquals("E_NOT_FOUND", e.getCode());
        }
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE"));
        assertEquals(0, f.auditCount("job/fraudScore", "SUCCESS"));
    }

    // ------------------------------------------------------------------ RESERVE_REVIEW: missing reserves

    @Test
    public void anAssignedClaimWithoutAReserveGetsAnApprovedReserveEqualToTheEstimate() throws Exception {
        int claimId = f.assigned("20000.00");
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        ReserveReviewJob job = new ReserveReviewJob();
        assertEquals(ids(claimId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);

        Map<String, Object> reserve = f.row("SELECT RESERVE_AMT, STATUS_CODE, REQUESTED_BY, DECIDED_BY, DECIDED_AT, "
                + "REASON_TEXT FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        assertEquals("20000.00", money(reserve.get("reserveAmt")));
        assertEquals("APPROVED", reserve.get("statusCode"));
        assertEquals("batch", reserve.get("requestedBy"));
        assertEquals("batch", reserve.get("decidedBy"));
        assertTrue(reserve.get("decidedAt") != null);
        assertEquals("Initial reserve from the loss estimate (reserve review)", reserve.get("reasonText"));
        assertEquals("20000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE TITLE LIKE 'Approve reserve%'"));

        assertEquals(1, f.auditCount("job/reserveReview", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        assertEquals(f.claimNo(claimId) + " reserve 20000.00 approved", auditDetail("job/reserveReview", claimId));
        assertEquals(1, f.auditCount("claim/reserve", "SUCCESS"));
    }

    @Test
    public void aSecondRunAndARepeatedItemDoNotAddASecondReserve() throws Exception {
        int claimId = f.assigned("20000.00");
        ReserveReviewJob job = new ReserveReviewJob();
        assertRun(f.runJob(job), 1, 1, 0);
        assertRun(f.runJob(job), 0, 0, 0);
        process(job, Integer.valueOf(claimId)); // an item that arrives twice finds nothing to do
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals("20000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals(1, f.auditCount("job/reserveReview", "SUCCESS"));
    }

    @Test
    public void anEstimateAtTheApprovalLimitIsApprovedAndOneCentOverWaitsForAManager() throws Exception {
        int at = f.assigned("50000.00");
        int over = f.assigned("50000.01");
        ReserveReviewJob job = new ReserveReviewJob();
        assertEquals(ids(at, over), f.select(job));
        assertRun(f.runJob(job), 2, 2, 0);

        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(at)));
        assertEquals("50000.00", f.claimMoney(at, "TOTAL_RESERVE"));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(over)));
        assertEquals("0.00", f.claimMoney(over, "TOTAL_RESERVE"));
        assertEquals(f.claimNo(over) + " reserve 50000.01 pending approval", auditDetail("job/reserveReview", over));
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Approve reserve%'",
                Integer.valueOf(at)));
    }

    @Test
    public void theApprovalLimitComesFromTheSetting() throws Exception {
        f.setConfig("RESERVE_APPROVAL_LIMIT", "10000.00");
        int atLimit = f.assigned("10000.00");
        int over = f.assigned("10000.01");
        assertRun(f.runJob(new ReserveReviewJob()), 2, 2, 0);
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(atLimit)));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(over)));
    }

    @Test
    public void aReserveAboveTheLimitOpensAnApprovalTaskForTheFirstManagerWhoCanThenApproveIt() throws Exception {
        int claimId = f.assigned("75000.00");
        String claimNo = f.claimNo(claimId);
        assertRun(f.runJob(new ReserveReviewJob()), 1, 1, 0);

        Map<String, Object> task = f.row("SELECT TASK_KIND, TITLE, ASSIGNED_TO, PRIORITY, STATUS_CODE, DUE_DATE, "
                + "ENTITY_TYPE, CREATED_BY FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Approve reserve%'",
                Integer.valueOf(claimId));
        assertEquals("TASK", task.get("taskKind"));
        assertEquals("Approve reserve " + claimNo, task.get("title"));
        assertEquals("mgr1", task.get("assignedTo"));
        assertEquals("NORMAL", task.get("priority"));
        assertEquals("OPEN", task.get("statusCode"));
        assertEquals("CLAIM", task.get("entityType"));
        assertEquals("batch", task.get("createdBy"));
        assertEquals(String.valueOf(f.t.clock.today()), String.valueOf(task.get("dueDate")));

        // the request was made by "batch", so a different user can decide it
        Map<String, Object> reserve = f.row("SELECT RESERVE_ID FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(claimId));
        ok(f.call("mgr1", "claim", "reserveDecide", "reserveId", reserve.get("reserveId"), "approve", Boolean.TRUE));
        assertEquals("75000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(claimId)));
        assertEquals(0, f.select(new ReserveReviewJob()).size());
    }

    @Test
    public void withoutAnActiveManagerThePendingReserveGetsNoTask() throws Exception {
        int claimId = f.assigned("75000.00");
        f.exec("UPDATE APP_USER SET STATUS_CODE = 'DISABLED' WHERE USERNAME IN ('mgr1','mgr2')");
        assertRun(f.runJob(new ReserveReviewJob()), 1, 1, 0);
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(claimId)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE TITLE LIKE 'Approve reserve%'"));
        assertEquals(1, f.auditCount("job/reserveReview", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
    }

    @Test
    public void onlyAssignedInvestigatingAndAssessedClaimsNeedAReserve() throws Exception {
        int claimId = f.assigned("20000.00");
        ReserveReviewJob job = new ReserveReviewJob();
        String[] needs = {"ASSIGNED", "INVESTIGATING", "ASSESSED"};
        for (int i = 0; i < needs.length; i++) {
            setStatus(claimId, needs[i]);
            assertEquals(needs[i], ids(claimId), f.select(job));
        }
        String[] others = {"FNOL", "APPROVED", "REOPENED", "LITIGATION", "SETTLED", "DENIED", "CLOSED"};
        for (int i = 0; i < others.length; i++) {
            setStatus(claimId, others[i]);
            assertEquals(others[i], 0, f.select(job).size());
        }
    }

    @Test
    public void aReportedClaimThatIsNotAssignedYetGetsNoReserve() throws Exception {
        int claimId = f.fnol("20000.00");
        assertRun(f.runJob(new ReserveReviewJob()), 0, 0, 0);
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    @Test
    public void aClaimThatAlreadyHasAnApprovedOrPendingReserveIsLeftAlone() throws Exception {
        int approved = f.reserved("20000.00", "15000.00");
        int pending = f.assigned("80000.00");
        ok(f.call("adj1", "claim", "reserve", "claimId", Integer.valueOf(pending), "amount", "70000.00", "reason",
                "Large loss"));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(pending)));
        assertEquals(0, f.select(new ReserveReviewJob()).size());
        assertEquals("15000.00", f.claimMoney(approved, "TOTAL_RESERVE"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(pending)));
    }

    @Test
    public void aClaimWhoseOnlyReserveWasRejectedGetsANewRequest() throws Exception {
        int claimId = f.assigned("75000.00");
        Map<String, Object> data = ok(f.call("adj1", "claim", "reserve", "claimId", Integer.valueOf(claimId),
                "amount", "75000.00", "reason", "Large loss"));
        ok(f.call("mgr1", "claim", "reserveDecide", "reserveId", map(data.get("reserve")).get("reserveId"), "approve",
                Boolean.FALSE));
        ReserveReviewJob job = new ReserveReviewJob();
        assertEquals(ids(claimId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(2, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ? AND STATUS_CODE = 'PENDING'",
                Integer.valueOf(claimId)));
    }

    @Test
    public void aClaimThatChangedStatusAfterTheSelectionIsSkippedWithoutAnError() throws Exception {
        int claimId = f.assigned("20000.00");
        ReserveReviewJob job = new ReserveReviewJob();
        List<Object> items = f.select(job);
        assertEquals(ids(claimId), items);
        setStatus(claimId, "CLOSED");
        process(job, items.get(0));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(0, f.auditCount("job/reserveReview", "SUCCESS"));
    }

    @Test
    public void anEstimateAboveTwiceTheCoverageLimitFailsItsItemAndOtherItemsStillRun() throws Exception {
        int tooBig = f.assigned("20000.00");
        int fine = f.assigned("30000.00");
        // the water loss is answered by DWELL (300000.00), so 600000.01 is just over twice the limit
        f.exec("UPDATE CLAIM SET LOSS_ESTIMATE = ? WHERE CLAIM_ID = ?", new java.math.BigDecimal("600000.01"),
                Integer.valueOf(tooBig));
        ReserveReviewJob job = new ReserveReviewJob();
        assertRun(f.runJob(job), 2, 1, 1);

        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(tooBig)));
        assertEquals("0.00", f.claimMoney(tooBig, "TOTAL_RESERVE"));
        assertEquals(0, f.auditCount("job/reserveReview", "SUCCESS", "CLAIM", Integer.valueOf(tooBig)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ENTITY_TYPE = 'RESERVE' AND DETAIL LIKE ?",
                f.claimNo(tooBig) + "%"));
        assertEquals("30000.00", f.claimMoney(fine, "TOTAL_RESERVE"));
        assertEquals(1, f.auditCount("job/reserveReview", "SUCCESS", "CLAIM", Integer.valueOf(fine)));
        assertEquals("the failed claim is offered again on the next run", ids(tooBig), f.select(job));

        // exactly twice the limit is allowed
        f.exec("UPDATE CLAIM SET LOSS_ESTIMATE = ? WHERE CLAIM_ID = ?", new java.math.BigDecimal("600000.00"),
                Integer.valueOf(tooBig));
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM CLAIM_RESERVE WHERE CLAIM_ID = ?",
                Integer.valueOf(tooBig)));
    }

    // ------------------------------------------------------------------ RESERVE_REVIEW: stale reserves

    @Test
    public void aReserveApprovedMoreThanNinetyDaysAgoOpensOneDiaryTaskForTheAssignee() throws Exception {
        int claimId = f.reserved("20000.00", "20000.00");
        String claimNo = f.claimNo(claimId);
        ReserveReviewJob job = new ReserveReviewJob();
        assertEquals(0, f.select(job).size());
        f.t.clock.advanceMinutes(90 * 24 * 60);
        assertEquals("exactly 90 days old is not stale yet", 0, f.select(job).size());
        f.t.clock.advanceMinutes(1);
        assertEquals(ids(claimId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);

        Map<String, Object> diary = f.row("SELECT TASK_KIND, TITLE, ASSIGNED_TO, PRIORITY, STATUS_CODE, DUE_DATE, "
                + "ENTITY_TYPE FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'", Integer.valueOf(claimId));
        assertEquals("DIARY", diary.get("taskKind"));
        assertEquals("Reserve review " + claimNo, diary.get("title"));
        assertEquals("adj1", diary.get("assignedTo"));
        assertEquals("NORMAL", diary.get("priority"));
        assertEquals("OPEN", diary.get("statusCode"));
        assertEquals("CLAIM", diary.get("entityType"));
        assertEquals(String.valueOf(f.t.clock.today()), String.valueOf(diary.get("dueDate")));
        assertEquals(claimNo + " reserve review diary opened", auditDetail("job/reserveReview", claimId));
        assertEquals(1, f.auditCount("job/reserveReview", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        // the reserve itself is untouched
        assertEquals("20000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    @Test
    public void aSecondRunDoesNotOpenAnotherDiaryWhileTheFirstIsOpen() throws Exception {
        int claimId = f.reserved("20000.00", "20000.00");
        ReserveReviewJob job = new ReserveReviewJob();
        f.t.clock.advanceMinutes(91 * 24 * 60);
        assertRun(f.runJob(job), 1, 1, 0);
        assertRun(f.runJob(job), 0, 0, 0);
        process(job, Integer.valueOf(claimId)); // a repeated item does nothing either
        assertEquals(1, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(claimId)));
        assertEquals(1, f.auditCount("job/reserveReview", "SUCCESS"));

        // once the diary is done and the reserve is still stale, the next run opens a new one
        f.exec("UPDATE TASK SET STATUS_CODE = 'DONE' WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(claimId));
        assertEquals(ids(claimId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(2, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(claimId)));
    }

    @Test
    public void theReviewPeriodComesFromTheSetting() throws Exception {
        f.setConfig("RESERVE_REVIEW_DAYS", "30");
        int claimId = f.reserved("20000.00", "20000.00");
        ReserveReviewJob job = new ReserveReviewJob();
        f.t.clock.advanceMinutes(30 * 24 * 60);
        assertEquals(0, f.select(job).size());
        f.t.clock.advanceMinutes(1);
        assertEquals(ids(claimId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(claimId)));
    }

    @Test
    public void theDiaryGoesToTheCurrentAssignee() throws Exception {
        int claimId = f.reserved("20000.00", "20000.00");
        f.exec("UPDATE CLAIM SET ASSIGNED_TO = 'adj2' WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        f.t.clock.advanceMinutes(91 * 24 * 60);
        assertRun(f.runJob(new ReserveReviewJob()), 1, 1, 0);
        assertEquals("adj2", f.scalar("SELECT ASSIGNED_TO FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(claimId)));
    }

    @Test
    public void staleReservesOnUnassignedOrFinishedClaimsGetNoDiary() throws Exception {
        int unassigned = f.reserved("20000.00", "20000.00");
        f.exec("UPDATE CLAIM SET ASSIGNED_TO = NULL WHERE CLAIM_ID = ?", Integer.valueOf(unassigned));
        int closed = f.reserved("20000.00", "20000.00");
        setStatus(closed, "CLOSED");
        int denied = f.reserved("20000.00", "20000.00");
        setStatus(denied, "DENIED");
        int settled = f.reserved("20000.00", "20000.00");
        setStatus(settled, "SETTLED");
        f.t.clock.advanceMinutes(120 * 24 * 60);
        assertRun(f.runJob(new ReserveReviewJob()), 0, 0, 0);
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE TITLE LIKE 'Reserve review%'"));
    }

    @Test
    public void aRecentlyDecidedReserveKeepsTheDiaryAway() throws Exception {
        // the latest APPROVED reserve counts, not the first one
        int claimId = f.reserved("20000.00", "20000.00");
        f.t.clock.advanceMinutes(80 * 24 * 60);
        f.forgetTokens();
        f.approvedReserve(claimId, "25000.00");
        f.t.clock.advanceMinutes(20 * 24 * 60);
        assertEquals("the second reserve is 20 days old", 0, f.select(new ReserveReviewJob()).size());
        f.t.clock.advanceMinutes(71 * 24 * 60);
        assertEquals(ids(claimId), f.select(new ReserveReviewJob()));
    }

    @Test
    public void oneRunCanSetAMissingReserveAndOpenADiaryOnDifferentClaims() throws Exception {
        int stale = f.reserved("20000.00", "20000.00");
        f.t.clock.advanceMinutes(91 * 24 * 60);
        f.forgetTokens();
        int missing = f.assigned("12000.00");
        ReserveReviewJob job = new ReserveReviewJob();
        assertEquals(ids(stale, missing), f.select(job));
        assertRun(f.runJob(job), 2, 2, 0);
        assertEquals("12000.00", f.claimMoney(missing, "TOTAL_RESERVE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(missing)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_ID = ? AND TITLE LIKE 'Reserve review%'",
                Integer.valueOf(stale)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", Integer.valueOf(stale)));
    }

    // ------------------------------------------------------------------ REINSURANCE

    @Test
    public void anActivePolicyUnderTheSeededTreatiesIsSelectedAndCededOnce() throws Exception {
        ReinsuranceJob job = new ReinsuranceJob();
        assertEquals(ids(f.policyId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);

        List<Map<String, Object>> rows = f.rows("SELECT T.TREATY_NO, C.BASIS_AMT, C.CEDED_AMT FROM CESSION C "
                + "JOIN TREATY T ON T.TREATY_ID = C.TREATY_ID WHERE C.POLICY_ID = ? AND C.CESSION_TYPE = 'PREMIUM' "
                + "ORDER BY C.CESSION_ID", Integer.valueOf(f.policyId));
        assertEquals(3, rows.size());
        assertEquals("TR-QS-01", rows.get(0).get("treatyNo"));
        assertEquals("1000.00", money(rows.get(0).get("basisAmt")));
        assertEquals("300.00", money(rows.get(0).get("cededAmt")));
        assertEquals("74.07", money(rows.get(1).get("cededAmt")));
        assertEquals("20.00", money(rows.get(2).get("cededAmt")));
        assertEquals(3, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'CESSION' "
                + "AND CREATED_BY = 'batch'", Integer.valueOf(f.policyId)));

        assertEquals(1, f.auditCount("job/reinsurance", "SUCCESS", "POLICY", Integer.valueOf(f.policyId)));
        assertEquals("premium ceded to covering treaties", auditDetail("job/reinsurance", f.policyId));
        assertEquals("batch", f.scalar("SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'job/reinsurance'"));
    }

    @Test
    public void aSecondRunAndARepeatedItemCedeNothingMore() throws Exception {
        ReinsuranceJob job = new ReinsuranceJob();
        assertRun(f.runJob(job), 1, 1, 0);
        assertRun(f.runJob(job), 0, 0, 0);
        process(job, Integer.valueOf(f.policyId));
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ? AND CESSION_TYPE = 'PREMIUM'",
                Integer.valueOf(f.policyId)));
        assertEquals(3, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'CESSION'",
                Integer.valueOf(f.policyId)));
    }

    @Test
    public void activeAndBoundPoliciesAreCededEachByItsOwnPremium() throws Exception {
        f.expireSeededTreaties();
        f.addTreaty("TR-JOB-01", "QUOTA_SHARE", "0.2500", "0.00", "1000000.00");
        int bound = f.addPolicyOn(f.addProperty(0), "PL-T-0002", "BOUND", "2026-01-01", "2027-01-01", "2000.00", null);
        ReinsuranceJob job = new ReinsuranceJob();
        assertEquals(ids(f.policyId, bound), f.select(job));
        assertRun(f.runJob(job), 2, 2, 0);
        assertEquals("250.00", money(f.scalar("SELECT CEDED_AMT FROM CESSION WHERE POLICY_ID = ?",
                Integer.valueOf(f.policyId))));
        assertEquals("2000.00", money(f.scalar("SELECT BASIS_AMT FROM CESSION WHERE POLICY_ID = ?",
                Integer.valueOf(bound))));
        assertEquals("500.00", money(f.scalar("SELECT CEDED_AMT FROM CESSION WHERE POLICY_ID = ?",
                Integer.valueOf(bound))));
        assertEquals(2, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CESSION'"));
        assertEquals(1, f.auditCount("job/reinsurance", "SUCCESS", "POLICY", Integer.valueOf(f.policyId)));
        assertEquals(1, f.auditCount("job/reinsurance", "SUCCESS", "POLICY", Integer.valueOf(bound)));
    }

    @Test
    public void aTreatyAddedLaterIsPickedUpAndOnlyItsShareIsCeded() throws Exception {
        f.expireSeededTreaties();
        f.addTreaty("TR-JOB-01", "QUOTA_SHARE", "0.2500", "0.00", "1000000.00");
        ReinsuranceJob job = new ReinsuranceJob();
        assertRun(f.runJob(job), 1, 1, 0);
        assertEquals(0, f.select(job).size());
        f.addTreaty("TR-JOB-02", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00");
        assertEquals(ids(f.policyId), f.select(job));
        assertRun(f.runJob(job), 1, 1, 0);
        List<Map<String, Object>> rows = f.rows("SELECT T.TREATY_NO, C.CEDED_AMT FROM CESSION C "
                + "JOIN TREATY T ON T.TREATY_ID = C.TREATY_ID WHERE C.POLICY_ID = ? ORDER BY C.CESSION_ID",
                Integer.valueOf(f.policyId));
        assertEquals(2, rows.size());
        assertEquals("TR-JOB-01", rows.get(0).get("treatyNo"));
        assertEquals("250.00", money(rows.get(0).get("cededAmt")));
        assertEquals("TR-JOB-02", rows.get(1).get("treatyNo"));
        assertEquals("100.00", money(rows.get(1).get("cededAmt")));
        assertEquals(2, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'CESSION'",
                Integer.valueOf(f.policyId)));
    }

    @Test
    public void onlyActiveAndBoundPoliciesAreSelected() throws Exception {
        ReinsuranceJob job = new ReinsuranceJob();
        String[] eligible = {"ACTIVE", "BOUND"};
        for (int i = 0; i < eligible.length; i++) {
            f.exec("UPDATE POLICY SET STATUS_CODE = ? WHERE POLICY_ID = ?", eligible[i], Integer.valueOf(f.policyId));
            assertEquals(eligible[i], ids(f.policyId), f.select(job));
        }
        String[] others = {"QUOTE", "REFERRED", "DECLINED", "CANCELLED", "EXPIRED"};
        for (int i = 0; i < others.length; i++) {
            f.exec("UPDATE POLICY SET STATUS_CODE = ? WHERE POLICY_ID = ?", others[i], Integer.valueOf(f.policyId));
            assertEquals(others[i], 0, f.select(job).size());
        }
    }

    @Test
    public void aPolicyWithoutACoveringActiveTreatyIsNotSelected() throws Exception {
        f.expireSeededTreaties();
        ReinsuranceJob job = new ReinsuranceJob();
        assertEquals("no active treaty", 0, f.select(job).size());
        f.addTreaty("TR-SHORT", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00", "2026-02-01", "2026-12-31", "ACTIVE");
        assertEquals("the treaty ends before the policy does", 0, f.select(job).size());
        f.addTreaty("TR-LATE", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00", "2026-01-02", "2035-12-31", "ACTIVE");
        assertEquals("the treaty starts after the policy does", 0, f.select(job).size());
        f.addTreaty("TR-OLD", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00", "2020-01-01", "2035-12-31", "EXPIRED");
        assertEquals("an EXPIRED treaty does not count", 0, f.select(job).size());
        assertRun(f.runJob(job), 0, 0, 0);
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION"));
        f.addTreaty("TR-EXACT", "QUOTA_SHARE", "0.1000", "0.00", "1000000.00", "2026-01-01", "2027-01-01", "ACTIVE");
        assertEquals("a treaty that covers exactly the policy term counts", ids(f.policyId), f.select(job));
    }

    @Test
    public void processingAnUnknownPolicyFailsAndLeavesNothingBehind() throws Exception {
        try {
            process(new ReinsuranceJob(), Integer.valueOf(987654));
            fail("expected E_NOT_FOUND");
        } catch (ApiException e) {
            assertEquals("E_NOT_FOUND", e.getCode());
        }
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CESSION'"));
        assertEquals(0, f.auditCount("job/reinsurance", "SUCCESS"));
    }
}
