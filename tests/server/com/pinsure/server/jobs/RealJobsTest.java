package com.pinsure.server.jobs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.pinsure.common.ApiProtocol;
import com.pinsure.server.ApiException;
import com.pinsure.server.Db;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;
import com.pinsure.server.claim.ClaimFixture;
import com.pinsure.server.policy.PolicyFixture;

/**
 * The six production jobs, started by name through {@link JobRunner#run(com.pinsure.server.Env, String, String)}, the
 * way the web administration, the scheduler and the command line start them. Unlike the stub jobs of
 * {@link JobRunnerTest}, these tests use the real job classes on real data. Every run must end SUCCESS with the
 * expected item counts and leave a JOB_RUN row that names the trigger.
 */
public class RealJobsTest {
    private static final String TRIGGER = "tester";

    private static final String[] NAMES = {"RENEWAL", "EXPIRATION", "FRAUD_SCORING", "PAYMENT", "RESERVE_REVIEW",
        "REINSURANCE"};

    /** Runs the job by name and asserts a clean SUCCESS in which every item read was handled. */
    private static JobRunner.Result run(TestEnv t, String name, int read) throws Exception {
        JobRunner.Result r = JobRunner.run(t.env, name, TRIGGER);
        assertEquals(name + ": " + r.message, "SUCCESS", r.statusCode);
        assertEquals(name + " read", read, r.itemsRead);
        assertEquals(name + " ok", read, r.itemsOk);
        assertEquals(name + " failed", 0, r.itemsFailed);
        assertEquals(name, r.jobName);
        assertEquals(TRIGGER, r.triggeredBy);
        assertTrue(name + " is a success", r.isSuccess());
        return r;
    }

    private static long count(TestEnv t, String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** The number of finished, successful runs of the job that were started by the trigger of these tests. */
    private static long successRuns(TestEnv t, String name) throws Exception {
        return count(t, "SELECT COUNT(*) FROM JOB_RUN WHERE JOB_NAME = ? AND STATUS_CODE = 'SUCCESS' "
                + "AND TRIGGERED_BY = ? AND FINISHED_AT IS NOT NULL", name, TRIGGER);
    }

    private static void assertNothingStillRunning(TestEnv t) throws Exception {
        assertEquals("no run is left RUNNING", 0, count(t, "SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'RUNNING'"));
    }

    // ------------------------------------------------------------------ the job list

    @Test
    public void allSixJobClassesLoadAndAnswerToTheNamesOfTheContract() {
        List<String> problems = new ArrayList<String>();
        List<Job> jobs = JobRunner.loadJobs(problems);
        assertEquals(problems.toString(), 0, problems.size());
        Set<String> found = new HashSet<String>();
        for (int i = 0; i < jobs.size(); i++) {
            found.add(jobs.get(i).name());
        }
        assertEquals(new HashSet<String>(Arrays.asList(NAMES)), found);
        assertEquals(NAMES.length, jobs.size());
    }

    @Test
    public void anUnknownJobNameIsNotFoundAndAnInvalidOneIsRefusedBeforeAnythingRuns() throws Exception {
        TestEnv t = TestEnv.create("realjobs0");
        try {
            JobRunner.run(t.env, "NO_SUCH_JOB", TRIGGER);
            fail("an unknown job must not run");
        } catch (ApiException ex) {
            assertEquals(ApiProtocol.E_NOT_FOUND, ex.getCode());
        }
        try {
            JobRunner.run(t.env, "bad name;", TRIGGER);
            fail("an invalid job name must not run");
        } catch (ApiException ex) {
            assertEquals(ApiProtocol.E_VALIDATION, ex.getCode());
        }
        assertEquals("a refused request leaves no JOB_RUN row", 0, count(t, "SELECT COUNT(*) FROM JOB_RUN"));
    }

    // ------------------------------------------------------------------ policy and billing jobs

    @Test
    public void paymentReinsuranceRenewalAndExpirationRunByNameOnOneSemiAnnualPolicy() throws Exception {
        PolicyFixture f = PolicyFixture.create("realjobs1");
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        f.setDate(2026, 6, 12); // the first installment is 11 days past due, the grace period is 10

        run(f.t, "PAYMENT", 1);
        PolicyFixture.assertMoney("15.00", f.ledger(id, "LATE_FEE"));
        assertEquals("batch", f.scalar("SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/lateFee'"));
        run(f.t, "PAYMENT", 0); // the fee is charged once

        run(f.t, "REINSURANCE", 1); // bindDirect writes no cession, so the policy still needs one
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ? AND CESSION_TYPE = 'PREMIUM'",
                Integer.valueOf(id)));
        run(f.t, "REINSURANCE", 0);

        // there are no claims, and a run with nothing to do still ends SUCCESS
        run(f.t, "FRAUD_SCORING", 0);
        run(f.t, "RESERVE_REVIEW", 0);

        f.setDate(2027, 4, 2); // 60 days before the expiration date, the default renewal lead time
        run(f.t, "RENEWAL", 1);
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals("ACTIVE", f.statusOf(id));
        run(f.t, "RENEWAL", 0);

        f.setDate(2027, 6, 2); // the day after the term ended: the policy expires and its unaccepted offer lapses
        run(f.t, "EXPIRATION", 2);
        assertEquals("EXPIRED", f.statusOf(id));
        assertEquals("LAPSED", f.scalar("SELECT RENEWAL_STATUS FROM POLICY WHERE PRIOR_POLICY_ID = ?", Integer.valueOf(id)));

        for (int i = 0; i < NAMES.length; i++) {
            assertTrue(NAMES[i] + " has a finished SUCCESS row", successRuns(f.t, NAMES[i]) >= 1);
        }
        assertEquals(2, successRuns(f.t, "PAYMENT"));
        assertEquals(2, successRuns(f.t, "REINSURANCE"));
        assertNothingStillRunning(f.t);
    }

    // ------------------------------------------------------------------ claim jobs

    @Test
    public void reserveReviewReinsuranceAndFraudScoringRunByNameOnOneClaim() throws Exception {
        ClaimFixture f = ClaimFixture.create("realjobs2");
        int claimId = f.assigned("20000.00");
        Integer cid = Integer.valueOf(claimId);
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE WHERE CLAIM_ID = ?", cid));

        run(f.t, "RESERVE_REVIEW", 1);
        assertEquals("20000.00", f.claimMoney(claimId, "TOTAL_RESERVE"));
        assertEquals("batch", f.scalar("SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'job/reserveReview'"));
        run(f.t, "RESERVE_REVIEW", 0);

        run(f.t, "REINSURANCE", 1); // the fixture policy is ACTIVE and has no cession yet
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ? AND CESSION_TYPE = 'PREMIUM'",
                Integer.valueOf(f.policyId)));

        run(f.t, "FRAUD_SCORING", 0); // the claim was scored when it was reported, so nothing is due yet
        f.t.clock.advanceMinutes(8 * 24 * 60); // the score is now older than seven days
        run(f.t, "FRAUD_SCORING", 1);
        assertEquals(2, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", cid));

        assertEquals(2, successRuns(f.t, "RESERVE_REVIEW"));
        assertEquals(1, successRuns(f.t, "REINSURANCE"));
        assertEquals(2, successRuns(f.t, "FRAUD_SCORING"));
        assertNothingStillRunning(f.t);
    }
}
