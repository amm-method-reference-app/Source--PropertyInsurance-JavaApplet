package com.pinsure.server.jobs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

import com.pinsure.server.Config;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Env;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

public class SchedulerTest {
    private TestEnv t;
    private Scheduler scheduler;

    @After
    public void tearDown() {
        if (scheduler != null) {
            scheduler.stop(5000L);
        }
    }

    /** A job that does no database work of its own; it counts its runs and can wait for the test. */
    static class CountingJob implements Job {
        final String name;
        final AtomicInteger runs = new AtomicInteger();
        final CountDownLatch ran = new CountDownLatch(1);
        volatile CountDownLatch entered;
        volatile CountDownLatch release;

        CountingJob(String name) {
            this.name = name;
        }

        public String name() {
            return name;
        }

        public String description() {
            return "counting test job";
        }

        public List<Object> select(Ctx ctx) throws Exception {
            return new ArrayList<Object>(Arrays.<Object>asList(Integer.valueOf(1)));
        }

        public void process(Ctx ctx, Object item) throws Exception {
            runs.incrementAndGet();
            if (entered != null) {
                entered.countDown();
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test did not release the job");
                }
            }
            ran.countDown();
        }
    }

    private Env env(String... configPairs) throws Exception {
        if (t == null) {
            t = TestEnv.create("scheduler");
        }
        Config config = t.env.config();
        for (int i = 0; i + 1 < configPairs.length; i += 2) {
            config = config.with(configPairs[i], configPairs[i + 1]);
        }
        return new Env(config, t.clock, t.env.db());
    }

    private long count(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    private static long at(int year, int month1, int day, int hour, int minute) {
        return new GregorianCalendar(year, month1 - 1, day, hour, minute, 0).getTimeInMillis();
    }

    private static long atSecond(int year, int month1, int day, int hour, int minute, int second) {
        return new GregorianCalendar(year, month1 - 1, day, hour, minute, second).getTimeInMillis();
    }

    private static int countThreads(String name) {
        int n = 0;
        for (Thread th : Thread.getAllStackTraces().keySet()) {
            if (name.equals(th.getName()) && th.isAlive()) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ nextRun (no database needed)

    @Test
    public void dailyRunsTodayWhenTheTimeIsStillAhead() {
        // 2026-06-01 is a Monday
        long from = at(2026, 6, 1, 9, 0);
        assertEquals(at(2026, 6, 1, 10, 30), Scheduler.nextRun("daily 10:30", from).getTime());
        assertEquals(at(2026, 6, 2, 2, 0), Scheduler.nextRun("daily 02:00", from).getTime());
        assertEquals(at(2026, 6, 2, 2, 0), Scheduler.nextRun("daily 2:00", from).getTime());
    }

    @Test
    public void dailyAtTheExactMomentMeansTomorrow() {
        long from = at(2026, 6, 1, 9, 0);
        assertEquals(at(2026, 6, 2, 9, 0), Scheduler.nextRun("daily 09:00", from).getTime());
        assertEquals(at(2026, 6, 1, 9, 1), Scheduler.nextRun("daily 09:01", from).getTime());
        assertEquals(at(2026, 6, 2, 9, 0), Scheduler.nextRun("daily 09:00", atSecond(2026, 6, 1, 9, 0, 30)).getTime());
    }

    @Test
    public void dailyCrossesMonthAndYearEnds() {
        assertEquals(at(2027, 1, 1, 2, 0), Scheduler.nextRun("daily 02:00", at(2026, 12, 31, 23, 0)).getTime());
        assertEquals(at(2026, 3, 1, 2, 0), Scheduler.nextRun("daily 02:00", at(2026, 2, 28, 23, 0)).getTime());
    }

    @Test
    public void weeklyFindsTheNextMatchingWeekday() {
        long from = at(2026, 6, 1, 9, 0); // Monday
        assertEquals(at(2026, 6, 1, 10, 0), Scheduler.nextRun("weekly MON 10:00", from).getTime());
        assertEquals(at(2026, 6, 8, 8, 0), Scheduler.nextRun("weekly MON 08:00", from).getTime());
        assertEquals(at(2026, 6, 8, 9, 0), Scheduler.nextRun("weekly MON 09:00", from).getTime());
        assertEquals(at(2026, 6, 7, 6, 0), Scheduler.nextRun("weekly SUN 06:00", from).getTime());
        assertEquals(at(2026, 6, 2, 6, 0), Scheduler.nextRun("weekly tue 06:00", from).getTime());
        assertEquals(at(2026, 6, 6, 23, 59), Scheduler.nextRun("weekly SAT 23:59", from).getTime());
        assertEquals(at(2026, 6, 5, 0, 0), Scheduler.nextRun("weekly FRI 00:00", from).getTime());
    }

    @Test
    public void monthlyFindsTheNextDayOfMonth() {
        long from = at(2026, 6, 1, 9, 0);
        assertEquals(at(2026, 7, 1, 6, 0), Scheduler.nextRun("monthly 1 06:00", from).getTime());
        assertEquals(at(2026, 6, 1, 10, 0), Scheduler.nextRun("monthly 1 10:00", from).getTime());
        assertEquals(at(2026, 6, 15, 6, 0), Scheduler.nextRun("monthly 15 06:00", from).getTime());
        assertEquals(at(2026, 6, 28, 23, 59), Scheduler.nextRun("monthly 28 23:59", from).getTime());
        assertEquals(at(2027, 1, 1, 6, 0), Scheduler.nextRun("monthly 1 06:00", at(2026, 12, 20, 0, 0)).getTime());
        assertEquals(at(2027, 1, 10, 6, 0), Scheduler.nextRun("monthly 10 06:00", at(2026, 12, 20, 0, 0)).getTime());
        assertEquals(at(2026, 3, 28, 1, 0), Scheduler.nextRun("monthly 28 01:00", at(2026, 2, 28, 2, 0)).getTime());
    }

    @Test
    public void invalidSchedulesGiveNull() {
        String[] bad = {null, "", "   ", "hourly", "daily", "daily 24:00", "daily 12:60", "daily 9", "daily 09:5",
                "daily 09:00 extra", "weekly", "weekly XXX 09:00", "weekly MON 25:00", "weekly 1 09:00",
                "monthly", "monthly 0 06:00", "monthly 29 06:00", "monthly 31 06:00", "monthly 1 6", "DAILY 02:00",
                "daily -1:00", "every day 02:00", "daily 02:00; DROP"};
        for (int i = 0; i < bad.length; i++) {
            assertNull("accepted: " + bad[i], Scheduler.nextRun(bad[i], at(2026, 6, 1, 9, 0)));
        }
    }

    @Test
    public void surroundingBlanksAreIgnored() {
        assertEquals(at(2026, 6, 2, 2, 0), Scheduler.nextRun("  daily 02:00  ", at(2026, 6, 1, 9, 0)).getTime());
    }

    // ------------------------------------------------------------------ start and stop

    @Test
    public void onlyJobsWithAValidScheduleAreScheduled() throws Exception {
        Env env = env("job.JOB_A.schedule", "daily 02:00", "job.JOB_B.schedule", "not a schedule");
        scheduler = new Scheduler(env, Arrays.<Job>asList(new CountingJob("JOB_A"), new CountingJob("JOB_B"),
                new CountingJob("JOB_C")));
        assertEquals(1, scheduler.scheduledCount());
        scheduler.start();
        assertTrue(scheduler.stop(5000L));
    }

    @Test
    public void startingTwiceCreatesOneThreadAndStopEndsIt() throws Exception {
        Env env = env("job.JOB_A.schedule", "daily 02:00");
        scheduler = new Scheduler(env, Arrays.<Job>asList(new CountingJob("JOB_A")));
        int before = countThreads("pinsure-scheduler");
        scheduler.start();
        scheduler.start();
        assertEquals(before + 1, countThreads("pinsure-scheduler"));
        for (Thread th : Thread.getAllStackTraces().keySet()) {
            if ("pinsure-scheduler".equals(th.getName())) {
                assertTrue("the scheduler thread must be a daemon", th.isDaemon());
            }
        }
        assertTrue(scheduler.stop(5000L));
        long end = System.currentTimeMillis() + 5000L;
        while (countThreads("pinsure-scheduler") > before && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertEquals(before, countThreads("pinsure-scheduler"));
    }

    @Test
    public void aStoppedSchedulerDoesNotStartAgainOrRunJobs() throws Exception {
        Env env = env("job.JOB_A.schedule", "daily 02:00");
        CountingJob job = new CountingJob("JOB_A");
        scheduler = new Scheduler(env, Arrays.<Job>asList(job));
        scheduler.start();
        assertTrue(scheduler.stop(5000L));
        scheduler.start();
        scheduler.arm(job, "daily 02:00", new Date(System.currentTimeMillis() + 50L));
        assertFalse(scheduler.runJob(job));
        Thread.sleep(400L);
        assertEquals(0, job.runs.get());
        assertEquals(0L, count("SELECT COUNT(*) FROM JOB_RUN"));
    }

    @Test
    public void aDueEntryRunsTheJobAsTheSchedulerAndIsArmedAgain() throws Exception {
        Env env = env("job.JOB_A.schedule", "daily 02:00");
        CountingJob job = new CountingJob("JOB_A");
        scheduler = new Scheduler(env, Arrays.<Job>asList(job));
        scheduler.start();
        scheduler.arm(job, "daily 02:00", new Date(System.currentTimeMillis() + 100L));
        assertTrue("the job did not run", job.ran.await(60, TimeUnit.SECONDS));
        long end = System.currentTimeMillis() + 30000L;
        while (count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'SUCCESS'") == 0
                && System.currentTimeMillis() < end) {
            Thread.sleep(50);
        }
        assertEquals(1, job.runs.get());
        Connection c = t.env.db().open();
        try {
            List<Map<String, Object>> runs = Sql.list(c, "SELECT * FROM JOB_RUN");
            assertEquals(1, runs.size());
            assertEquals("JOB_A", runs.get(0).get("jobName"));
            assertEquals("scheduler", runs.get(0).get("triggeredBy"));
            assertEquals("SUCCESS", runs.get(0).get("statusCode"));
            assertNotNull(runs.get(0).get("finishedAt"));
        } finally {
            Db.closeQuietly(c);
        }
        // stopping removes the entry that was armed after the run
        assertTrue(scheduler.stop(10000L));
    }

    // ------------------------------------------------------------------ overlap

    @Test
    public void aJobThatIsStillRunningIsNotStartedASecondTime() throws Exception {
        Env env = env();
        final CountingJob job = new CountingJob("JOB_A");
        job.entered = new CountDownLatch(1);
        job.release = new CountDownLatch(1);
        scheduler = new Scheduler(env, Arrays.<Job>asList(job));
        final List<Object> outcome = Collections.synchronizedList(new ArrayList<Object>());
        Thread worker = new Thread(new Runnable() {
            public void run() {
                outcome.add(Boolean.valueOf(scheduler.runJob(job)));
            }
        });
        worker.start();
        try {
            assertTrue(job.entered.await(30, TimeUnit.SECONDS));
            assertFalse("second start while running must be skipped", scheduler.runJob(job));
            assertEquals(1, job.runs.get());
        } finally {
            job.release.countDown();
            worker.join(30000L);
        }
        assertEquals(Arrays.<Object>asList(Boolean.TRUE), outcome);
        assertEquals(1L, count("SELECT COUNT(*) FROM JOB_RUN WHERE STATUS_CODE = 'SUCCESS'"));
        // once finished, the same job can be run again
        assertTrue(scheduler.runJob(job));
        assertEquals(2, job.runs.get());
    }

    @Test
    public void stopWaitsForTheRunningJobAndReportsATimeout() throws Exception {
        Env env = env();
        final CountingJob job = new CountingJob("JOB_A");
        job.entered = new CountDownLatch(1);
        job.release = new CountDownLatch(1);
        scheduler = new Scheduler(env, Arrays.<Job>asList(job));
        Thread worker = new Thread(new Runnable() {
            public void run() {
                scheduler.runJob(job);
            }
        });
        worker.start();
        assertTrue(job.entered.await(30, TimeUnit.SECONDS));

        // the job is held, so a short wait ends with "not finished"
        long t0 = System.currentTimeMillis();
        assertFalse(scheduler.stop(300L));
        assertTrue(System.currentTimeMillis() - t0 >= 250L);

        // a longer wait returns true as soon as the job is released
        final List<Object> outcome = Collections.synchronizedList(new ArrayList<Object>());
        Thread stopper = new Thread(new Runnable() {
            public void run() {
                outcome.add(Boolean.valueOf(scheduler.stop(60000L)));
            }
        });
        stopper.start();
        Thread.sleep(300L);
        assertTrue("stop must still be waiting", stopper.isAlive());
        job.release.countDown();
        stopper.join(30000L);
        worker.join(30000L);
        assertFalse(stopper.isAlive());
        assertEquals(Arrays.<Object>asList(Boolean.TRUE), outcome);
        assertEquals("SUCCESS", String.valueOf(rowStatus()));
    }

    private Object rowStatus() throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.scalar(c, "SELECT STATUS_CODE FROM JOB_RUN");
        } finally {
            Db.closeQuietly(c);
        }
    }

    @Test
    public void aJobThatFailsToStartDoesNotKillTheScheduler() throws Exception {
        Env env = env();
        CountingJob job = new CountingJob("JOB_A");
        scheduler = new Scheduler(env, Arrays.<Job>asList(job));
        // a RUNNING row for the job makes the runner refuse; runJob reports false and stays usable
        Connection c = t.env.db().open();
        try {
            Sql.update(c, "INSERT INTO JOB_RUN (JOB_NAME, STARTED_AT, STATUS_CODE, ITEMS_READ, ITEMS_OK, ITEMS_FAILED, "
                    + "TRIGGERED_BY) VALUES ('JOB_A', ?, 'RUNNING', 0, 0, 0, 'someone')", t.clock.now());
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        assertFalse(scheduler.runJob(job));
        assertEquals(0, job.runs.get());
        Connection c2 = t.env.db().open();
        try {
            Sql.update(c2, "UPDATE JOB_RUN SET STATUS_CODE = 'FAILED'");
            c2.commit();
        } finally {
            Db.closeQuietly(c2);
        }
        assertTrue(scheduler.runJob(job));
        assertEquals(1, job.runs.get());
    }
}
