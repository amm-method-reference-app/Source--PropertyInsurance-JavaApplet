package com.pinsure.server.jobs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

public class JobRunnerTest {
    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("jobrunner");
    }

    // ------------------------------------------------------------------ a small job defined for the tests

    /** Writes one AGENT row and one audit row per item; items listed in failOn fail after those writes. */
    static class TestJob implements Job {
        final String name;
        final List<Object> items = new ArrayList<Object>();
        final Set<Object> failOn = new HashSet<Object>();
        final List<String> principals = Collections.synchronizedList(new ArrayList<String>());
        final List<String> correlations = Collections.synchronizedList(new ArrayList<String>());
        int selectCalls;
        boolean selectFails;
        boolean selectReturnsNull;
        Error errorOn;
        Object errorItem;
        CountDownLatch entered;
        CountDownLatch release;

        TestJob(String name, Object... items) {
            this.name = name;
            this.items.addAll(Arrays.asList(items));
        }

        public String name() {
            return name;
        }

        public String description() {
            return "test job";
        }

        public List<Object> select(Ctx ctx) throws Exception {
            selectCalls++;
            if (selectFails) {
                throw new IllegalStateException("select exploded");
            }
            return selectReturnsNull ? null : new ArrayList<Object>(items);
        }

        public void process(Ctx ctx, Object item) throws Exception {
            principals.add(ctx.username());
            correlations.add(ctx.correlationId());
            if (entered != null) {
                entered.countDown();
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test did not release the job");
                }
            }
            Sql.update(ctx.connection(), "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, STATE_CODE, COMMISSION_RATE, "
                    + "STATUS_CODE) VALUES (?,?,?,?,?)", "A" + item, "Agent " + item, "TX", new BigDecimal("0.1000"),
                    "ACTIVE");
            ctx.audit("test/item", "TESTITEM", item, "processed " + item);
            if (errorOn != null && item.equals(errorItem)) {
                throw errorOn;
            }
            if (failOn.contains(item)) {
                throw new IllegalStateException("item " + item + " failed");
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private long count(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    private List<Map<String, Object>> rows(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.list(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    private void exec(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            Sql.update(c, sql, args);
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
    }

    private Map<String, Object> run(int runId) throws Exception {
        return rows("SELECT * FROM JOB_RUN WHERE RUN_ID = ?", Integer.valueOf(runId)).get(0);
    }

    private void insertRunning(String name, Timestamp startedAt) throws Exception {
        exec("INSERT INTO JOB_RUN (JOB_NAME, STARTED_AT, STATUS_CODE, ITEMS_READ, ITEMS_OK, ITEMS_FAILED, TRIGGERED_BY) "
                + "VALUES (?,?,'RUNNING',0,0,0,'someone')", name, startedAt);
    }

    // ------------------------------------------------------------------ outcomes

    @Test
    public void allItemsSucceed() throws Exception {
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1), Integer.valueOf(2), Integer.valueOf(3));
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals("SUCCESS", r.statusCode);
        assertTrue(r.isSuccess());
        assertEquals(3, r.itemsRead);
        assertEquals(3, r.itemsOk);
        assertEquals(0, r.itemsFailed);
        assertEquals("TEST_JOB", r.jobName);
        assertEquals("tester", r.triggeredBy);
        assertEquals(1, job.selectCalls);

        Map<String, Object> row = run(r.runId);
        assertEquals("SUCCESS", row.get("statusCode"));
        assertEquals(3, ((Number) row.get("itemsRead")).intValue());
        assertEquals(3, ((Number) row.get("itemsOk")).intValue());
        assertEquals(0, ((Number) row.get("itemsFailed")).intValue());
        assertEquals("tester", row.get("triggeredBy"));
        assertNotNull(row.get("finishedAt"));
        assertEquals(t.clock.now(), row.get("startedAt"));
        assertEquals(3L, count("SELECT COUNT(*) FROM AGENT"));
        assertEquals(3L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'test/item' AND USERNAME = 'batch' "
                + "AND OUTCOME = 'SUCCESS'"));
        assertEquals(1L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'job/run' AND ENTITY_TYPE = 'JOB_RUN' "
                + "AND ENTITY_ID = ? AND OUTCOME = 'SUCCESS'", String.valueOf(r.runId)));
        assertEquals(0L, count("SELECT COUNT(*) FROM ERROR_LOG"));
        assertEquals(Arrays.asList("batch", "batch", "batch"), job.principals);
    }

    @Test
    public void everyItemGetsItsOwnReferenceAndTheRunReferenceIsInTheMessage() throws Exception {
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1), Integer.valueOf(2));
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals(Arrays.asList("J" + r.runId + "-1", "J" + r.runId + "-2"), job.correlations);
        assertTrue(r.message, r.message.indexOf("Read 2, ok 2, failed 0") >= 0);
        assertEquals(r.message, run(r.runId).get("messageText"));
    }

    @Test
    public void aFailingItemIsRolledBackAndTheOthersAreCommitted() throws Exception {
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1), Integer.valueOf(2), Integer.valueOf(3),
                Integer.valueOf(4));
        job.failOn.add(Integer.valueOf(2));
        job.failOn.add(Integer.valueOf(4));
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals("PARTIAL", r.statusCode);
        assertFalse(r.isSuccess());
        assertEquals(4, r.itemsRead);
        assertEquals(2, r.itemsOk);
        assertEquals(2, r.itemsFailed);

        // items 1 and 3 are stored, the writes of items 2 and 4 (made before the failure) are gone
        assertEquals(1L, count("SELECT COUNT(*) FROM AGENT WHERE AGENT_CODE = 'A1'"));
        assertEquals(1L, count("SELECT COUNT(*) FROM AGENT WHERE AGENT_CODE = 'A3'"));
        assertEquals(0L, count("SELECT COUNT(*) FROM AGENT WHERE AGENT_CODE IN ('A2','A4')"));
        assertEquals(2L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'test/item'"));
        assertEquals(0L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'test/item' AND ENTITY_ID IN ('2','4')"));

        List<Map<String, Object>> errors = rows("SELECT * FROM ERROR_LOG ORDER BY ERROR_ID");
        assertEquals(2, errors.size());
        assertEquals("J" + r.runId + "-2", errors.get(0).get("correlationId"));
        assertEquals("J" + r.runId + "-4", errors.get(1).get("correlationId"));
        assertEquals("job TEST_JOB", errors.get(0).get("sourceName"));
        assertEquals("batch", errors.get(0).get("username"));
        String message = (String) errors.get(0).get("messageText");
        assertTrue(message, message.indexOf("Reference J" + r.runId + "-2") >= 0);
        assertTrue(message, message.indexOf("item 2 failed") >= 0);
        assertNotNull(errors.get(0).get("stackText"));
        assertTrue(r.message, r.message.indexOf("J" + r.runId + "-2") >= 0);
        assertEquals(1L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'job/run' AND OUTCOME = 'FAILURE' "
                + "AND ENTITY_ID = ?", String.valueOf(r.runId)));
        assertEquals("PARTIAL", run(r.runId).get("statusCode"));
    }

    @Test
    public void aDatabaseErrorInOneItemDoesNotStopTheNext() throws Exception {
        // the second item inserts an agent whose code already exists: a constraint violation after real work
        exec("INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, STATE_CODE, COMMISSION_RATE, STATUS_CODE) VALUES "
                + "('A2','Existing','TX',0.1000,'ACTIVE')");
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1), Integer.valueOf(2), Integer.valueOf(3));
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals("PARTIAL", r.statusCode);
        assertEquals(2, r.itemsOk);
        assertEquals(1, r.itemsFailed);
        assertEquals(3L, count("SELECT COUNT(*) FROM AGENT"));
        assertEquals(1L, count("SELECT COUNT(*) FROM ERROR_LOG WHERE CORRELATION_ID = ?", "J" + r.runId + "-2"));
        assertEquals(0L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'test/item' AND ENTITY_ID = '2'"));
    }

    @Test
    public void allItemsFailingMakesTheRunFailed() throws Exception {
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1), Integer.valueOf(2));
        job.failOn.add(Integer.valueOf(1));
        job.failOn.add(Integer.valueOf(2));
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals("FAILED", r.statusCode);
        assertEquals(2, r.itemsRead);
        assertEquals(0, r.itemsOk);
        assertEquals(2, r.itemsFailed);
        assertEquals(0L, count("SELECT COUNT(*) FROM AGENT"));
        assertEquals(2L, count("SELECT COUNT(*) FROM ERROR_LOG"));
        assertEquals("FAILED", run(r.runId).get("statusCode"));
    }

    @Test
    public void aFailingSelectMakesTheRunFailedWithoutProcessing() throws Exception {
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1));
        job.selectFails = true;
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals("FAILED", r.statusCode);
        assertEquals(0, r.itemsRead);
        assertEquals(0, r.itemsOk);
        assertEquals(0, r.itemsFailed);
        assertTrue(job.principals.isEmpty());
        assertEquals(1L, count("SELECT COUNT(*) FROM ERROR_LOG WHERE CORRELATION_ID = ?", "J" + r.runId + "-S"));
        assertTrue(r.message, r.message.indexOf("J" + r.runId + "-S") >= 0);
        Map<String, Object> row = run(r.runId);
        assertEquals("FAILED", row.get("statusCode"));
        assertNotNull(row.get("finishedAt"));
    }

    @Test
    public void nothingToDoIsASuccess() throws Exception {
        TestJob empty = new TestJob("TEST_JOB");
        JobRunner.Result r = JobRunner.run(t.env, empty, "tester");
        assertEquals("SUCCESS", r.statusCode);
        assertEquals(0, r.itemsRead);
        TestJob nul = new TestJob("TEST_JOB");
        nul.selectReturnsNull = true;
        assertEquals("SUCCESS", JobRunner.run(t.env, nul, "tester").statusCode);
        assertEquals(2L, count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'SUCCESS'"));
    }

    @Test
    public void anErrorLeavingTheRunClosesItAsFailedAndReleasesTheLock() throws Exception {
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1), Integer.valueOf(2));
        job.errorOn = new AssertionError("simulated linkage problem");
        job.errorItem = Integer.valueOf(2);
        try {
            JobRunner.run(t.env, job, "tester");
            fail("the Error must not be swallowed");
        } catch (AssertionError expected) {
            assertEquals("simulated linkage problem", expected.getMessage());
        }
        List<Map<String, Object>> runs = rows("SELECT * FROM JOB_RUN");
        assertEquals(1, runs.size());
        assertEquals("FAILED", runs.get(0).get("statusCode"));
        assertNotNull(runs.get(0).get("finishedAt"));
        assertEquals(1, ((Number) runs.get(0).get("itemsOk")).intValue());
        assertEquals(1L, count("SELECT COUNT(*) FROM AGENT"));

        job.errorOn = null;
        JobRunner.Result again = JobRunner.run(t.env, job, "tester");
        assertTrue("the same job can run again afterwards", again.runId != ((Number) runs.get(0).get("runId")).intValue());
    }

    // ------------------------------------------------------------------ refusing a second run

    @Test
    public void aRunningRowInTheDatabaseRefusesANewRun() throws Exception {
        insertRunning("TEST_JOB", t.clock.now());
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1));
        try {
            JobRunner.run(t.env, job, "tester");
            fail("expected a refusal");
        } catch (ApiException ex) {
            assertEquals("E_STATE", ex.getCode());
            assertTrue(ex.getMessage(), ex.getMessage().indexOf("already running") >= 0);
        }
        assertEquals(0, job.selectCalls);
        assertEquals(1L, count("SELECT COUNT(*) FROM JOB_RUN"));
        assertEquals(0L, count("SELECT COUNT(*) FROM AGENT"));

        // another job is not affected, and the refused job runs once the old row is closed
        assertEquals("SUCCESS", JobRunner.run(t.env, new TestJob("OTHER_JOB", Integer.valueOf(9)), "tester").statusCode);
        exec("UPDATE JOB_RUN SET STATUS_CODE = 'FAILED' WHERE JOB_NAME = 'TEST_JOB'");
        assertEquals("SUCCESS", JobRunner.run(t.env, job, "tester").statusCode);
    }

    @Test
    public void aRunningRowOlderThanTheStaleLimitIsClosedAndTheNewRunProceeds() throws Exception {
        long thirteenHoursAgo = t.clock.millis() - 13L * 3600000L;
        insertRunning("TEST_JOB", new Timestamp(thirteenHoursAgo));
        TestJob job = new TestJob("TEST_JOB", Integer.valueOf(1));
        JobRunner.Result r = JobRunner.run(t.env, job, "tester");
        assertEquals("SUCCESS", r.statusCode);
        List<Map<String, Object>> failed = rows("SELECT * FROM JOB_RUN WHERE STATUS_CODE = 'FAILED'");
        assertEquals(1, failed.size());
        assertNotNull(failed.get(0).get("finishedAt"));
        assertTrue(String.valueOf(failed.get(0).get("messageText")).indexOf("never finished") >= 0);
        assertEquals(1L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'job/abandon' AND ENTITY_TYPE = 'JOB_RUN'"));
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'RUNNING'"));
    }

    @Test
    public void aRecentRunningRowIsNotTreatedAsStale() throws Exception {
        insertRunning("TEST_JOB", new Timestamp(t.clock.millis() - 11L * 3600000L));
        try {
            JobRunner.run(t.env, new TestJob("TEST_JOB", Integer.valueOf(1)), "tester");
            fail("expected a refusal");
        } catch (ApiException ex) {
            assertEquals("E_STATE", ex.getCode());
        }
        assertEquals(1L, count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'RUNNING'"));
    }

    @Test
    public void aSecondRunInTheSameProcessIsRefusedWhileTheFirstIsRunning() throws Exception {
        final TestJob slow = new TestJob("TEST_JOB", Integer.valueOf(1));
        slow.entered = new CountDownLatch(1);
        slow.release = new CountDownLatch(1);
        final List<Object> outcome = Collections.synchronizedList(new ArrayList<Object>());
        Thread worker = new Thread(new Runnable() {
            public void run() {
                try {
                    outcome.add(JobRunner.run(t.env, slow, "first"));
                } catch (Throwable ex) {
                    outcome.add(ex);
                }
            }
        });
        worker.start();
        try {
            assertTrue("the job did not start", slow.entered.await(30, TimeUnit.SECONDS));
            assertEquals(1L, count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'RUNNING'"));
            TestJob second = new TestJob("TEST_JOB", Integer.valueOf(2));
            try {
                JobRunner.run(t.env, second, "second");
                fail("expected a refusal");
            } catch (ApiException ex) {
                assertEquals("E_STATE", ex.getCode());
            }
            assertEquals(0, second.selectCalls);
        } finally {
            slow.release.countDown();
            worker.join(30000);
        }
        assertEquals(1, outcome.size());
        assertTrue(String.valueOf(outcome.get(0)), outcome.get(0) instanceof JobRunner.Result);
        assertEquals("SUCCESS", ((JobRunner.Result) outcome.get(0)).statusCode);
        assertEquals(1L, count("SELECT COUNT(*) FROM JOB_RUN"));
    }

    // ------------------------------------------------------------------ names and triggers

    @Test
    public void unknownJobNameIsNotFound() throws Exception {
        try {
            JobRunner.run(t.env, "NO_SUCH_JOB", "tester");
            fail("expected E_NOT_FOUND");
        } catch (ApiException ex) {
            assertEquals("E_NOT_FOUND", ex.getCode());
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN"));
    }

    @Test
    public void invalidJobNamesAreRefusedBeforeAnythingElse() throws Exception {
        String[] bad = {null, "", "lower", "has space", "BAD;DROP", "1ABC", "A'B", "A-B",
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789ABCDEFGH"};
        for (int i = 0; i < bad.length; i++) {
            try {
                JobRunner.run(t.env, bad[i], "tester");
                fail("accepted " + bad[i]);
            } catch (ApiException ex) {
                assertEquals("name " + bad[i], "E_VALIDATION", ex.getCode());
            }
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN"));
        assertNull(JobRunner.find("lower"));
        assertNull(JobRunner.find(null));
    }

    @Test
    public void triggerIsStoredShortenedAndDefaulted() throws Exception {
        JobRunner.Result blank = JobRunner.run(t.env, new TestJob("TEST_JOB"), "   ");
        assertEquals("unknown", blank.triggeredBy);
        JobRunner.Result nul = JobRunner.run(t.env, new TestJob("TEST_JOB"), null);
        assertEquals("unknown", nul.triggeredBy);
        String longTrigger = "an-operator-name-that-is-much-longer-than-thirty-characters";
        JobRunner.Result longer = JobRunner.run(t.env, new TestJob("TEST_JOB"), longTrigger);
        assertEquals(30, longer.triggeredBy.length());
        assertEquals(longer.triggeredBy, run(longer.runId).get("triggeredBy"));
    }

    @Test
    public void jobClassesThatAreNotThereAreReportedNotIgnored() {
        List<String> problems = new ArrayList<String>();
        List<Job> jobs = JobRunner.loadJobs(problems);
        assertEquals(com.pinsure.server.ModuleRegistry.JOB_CLASSES.length, jobs.size() + problems.size());
        for (int i = 0; i < problems.size(); i++) {
            assertTrue(problems.get(i), problems.get(i).indexOf("com.pinsure.server.jobs.") >= 0);
        }
    }

    @Test
    public void resultMapUsesTheContractKeys() throws Exception {
        JobRunner.Result r = JobRunner.run(t.env, new TestJob("TEST_JOB", Integer.valueOf(1)), "tester");
        Map<String, Object> m = r.toMap();
        assertEquals("TEST_JOB", m.get("jobName"));
        assertEquals("SUCCESS", m.get("statusCode"));
        assertEquals(Integer.valueOf(1), m.get("itemsRead"));
        assertEquals(Integer.valueOf(1), m.get("itemsOk"));
        assertEquals(Integer.valueOf(0), m.get("itemsFailed"));
        assertEquals("tester", m.get("triggeredBy"));
        assertEquals(Integer.valueOf(r.runId), m.get("runId"));
        assertNotNull(m.get("messageText"));
    }
}
