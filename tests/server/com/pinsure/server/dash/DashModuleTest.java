package com.pinsure.server.dash;

import static com.pinsure.server.report.Fixtures.PW;
import static com.pinsure.server.report.Fixtures.as;
import static com.pinsure.server.report.Fixtures.audits;
import static com.pinsure.server.report.Fixtures.code;
import static com.pinsure.server.report.Fixtures.dec;
import static com.pinsure.server.report.Fixtures.exec;
import static com.pinsure.server.report.Fixtures.list;
import static com.pinsure.server.report.Fixtures.map;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Dates;
import com.pinsure.server.Env;
import com.pinsure.server.TestEnv;
import com.pinsure.server.report.Fixtures;

/** The dashboard: real counts from the data, system information and the most recent job runs. */
public class DashModuleTest {
    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("dash", "auth", "dash");
        t.user("alice", PW, false, "AGENT");
        t.user("bob", PW, false, "UNDERWRITER");
        t.user("audra", PW, false, "AUDITOR");
        t.user("adam", PW, false, "ADMIN");
    }

    private Map<String, Object> counts(String user) {
        Map<String, Object> env = as(t, user, "dash", "get");
        assertEquals("OK", code(env));
        return map(TestEnv.dataOf(env).get("counts"));
    }

    private static long n(Map<String, Object> counts, String key) {
        return ((Number) counts.get(key)).longValue();
    }

    @Test
    public void emptyDatabaseGivesZeroCountsNotErrors() {
        Map<String, Object> counts = counts("alice");
        String[] keys = { "customers", "policiesActive", "claimsOpen", "pendingReferrals", "pendingApprovals",
                "openTasks", "unreadNotifications", "overdueInvoices" };
        for (int i = 0; i < keys.length; i++) {
            assertEquals(keys[i], 0L, n(counts, keys[i]));
        }
        Map<String, Object> data = TestEnv.dataOf(as(t, "alice", "dash", "get"));
        assertEquals(0, list(data.get("recentJobs")).size());
    }

    @Test
    public void countsReflectTheStoredData() throws Exception {
        int agent = Fixtures.agent(t, "AG-1", "Agency One", "ACTIVE");
        int c1 = Fixtures.customer(t, "C-1", "Ann", "One", "ACTIVE");
        Fixtures.customer(t, "C-2", "Bob", "Two", "INACTIVE");
        int prop = Fixtures.property(t, c1);
        int p1 = Fixtures.policy(t, "P-1", c1, prop, agent, "HO3", "ACTIVE", "2026-01-01", "2027-01-01", "1200.00");
        Fixtures.policy(t, "P-2", c1, prop, agent, "HO3", "CANCELLED", "2025-01-01", "2026-01-01", "1000.00");
        Fixtures.policy(t, "P-3", c1, prop, agent, "HO5", "QUOTE", "2026-07-01", "2027-07-01", "900.00");

        Fixtures.claim(t, "CL-1", p1, "2026-05-01", "2026-05-02", "INVESTIGATING", null, "1000.00", "0.00");
        Fixtures.claim(t, "CL-2", p1, "2026-04-01", "2026-04-02", "FNOL", null, "0.00", "0.00");
        Fixtures.claim(t, "CL-3", p1, "2026-03-01", "2026-03-02", "CLOSED", null, "0.00", "0.00");
        Fixtures.claim(t, "CL-4", p1, "2026-02-01", "2026-02-02", "DENIED", null, "0.00", "0.00");
        Fixtures.claim(t, "CL-5", p1, "2026-01-10", "2026-01-11", "SETTLED", null, "500.00", "500.00");
        int claim = ((Number) Fixtures.scalar(t, "SELECT CLAIM_ID FROM CLAIM WHERE CLAIM_NO = 'CL-1'")).intValue();

        exec(t, "INSERT INTO UW_REFERRAL (POLICY_ID, REASON_CODE, REASON_TEXT, STATUS_CODE, REQUESTED_AT, REQUESTED_BY) "
                + "VALUES (?,?,?,?,?,?)", Integer.valueOf(p1), "AGE", "Old roof", "PENDING", t.clock.now(), "seed");
        exec(t, "INSERT INTO UW_REFERRAL (POLICY_ID, REASON_CODE, REASON_TEXT, STATUS_CODE, REQUESTED_AT, REQUESTED_BY) "
                + "VALUES (?,?,?,?,?,?)", Integer.valueOf(p1), "AGE", "Old roof", "APPROVED", t.clock.now(), "seed");
        exec(t, "INSERT INTO CLAIM_RESERVE (CLAIM_ID, RESERVE_AMT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, REQUESTED_AT) "
                + "VALUES (?,?,?,?,?,?)", Integer.valueOf(claim), dec("100.00"), "r", "PENDING", "seed", t.clock.now());
        exec(t, "INSERT INTO CLAIM_RESERVE (CLAIM_ID, RESERVE_AMT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, REQUESTED_AT) "
                + "VALUES (?,?,?,?,?,?)", Integer.valueOf(claim), dec("100.00"), "r", "APPROVED", "seed", t.clock.now());
        exec(t, "INSERT INTO CLAIM_PAYMENT (PAYMENT_NO, CLAIM_ID, PAYEE_NAME, PAYEE_TYPE, PAYMENT_TYPE, PAYMENT_AMT, "
                + "STATUS_CODE, REQUESTED_BY, REQUESTED_AT) VALUES (?,?,?,?,?,?,?,?,?)", "PAY-1", Integer.valueOf(claim),
                "Payee", "VENDOR", "EXPENSE", dec("50.00"), "PENDING", "seed", t.clock.now());
        exec(t, "INSERT INTO REFUND (REFUND_NO, POLICY_ID, AMOUNT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, REQUESTED_AT) "
                + "VALUES (?,?,?,?,?,?,?)", "RF-1", Integer.valueOf(p1), dec("10.00"), "r", "PENDING", "seed",
                t.clock.now());
        exec(t, "INSERT INTO REFUND (REFUND_NO, POLICY_ID, AMOUNT, REASON_TEXT, STATUS_CODE, REQUESTED_BY, REQUESTED_AT) "
                + "VALUES (?,?,?,?,?,?,?)", "RF-2", Integer.valueOf(p1), dec("10.00"), "r", "REJECTED", "seed",
                t.clock.now());

        Map<String, Object> counts = counts("alice");
        assertEquals(1L, n(counts, "customers"));
        assertEquals(1L, n(counts, "policiesActive"));
        assertEquals(2L, n(counts, "claimsOpen"));
        assertEquals(1L, n(counts, "pendingReferrals"));
        assertEquals(3L, n(counts, "pendingApprovals"));
    }

    @Test
    public void overdueInvoicesUseTheServerDateAndOnlyUnpaidStatuses() throws Exception {
        int agent = Fixtures.agent(t, "AG-1", "Agency One", "ACTIVE");
        int c1 = Fixtures.customer(t, "C-1", "Ann", "One", "ACTIVE");
        int prop = Fixtures.property(t, c1);
        int p1 = Fixtures.policy(t, "P-1", c1, prop, agent, "HO3", "ACTIVE", "2026-01-01", "2027-01-01", "1200.00");
        // The test clock says 2026-06-01: due yesterday is overdue, due today is not yet.
        Fixtures.invoice(t, "I-1", p1, 1, "2026-05-31", "100.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "I-2", p1, 2, "2026-06-01", "100.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "I-3", p1, 3, "2026-04-01", "100.00", "40.00", "0.00", "PARTIAL");
        Fixtures.invoice(t, "I-4", p1, 4, "2026-04-01", "100.00", "100.00", "0.00", "PAID");
        Fixtures.invoice(t, "I-5", p1, 5, "2026-04-01", "100.00", "0.00", "0.00", "VOID");
        assertEquals(2L, n(counts("alice"), "overdueInvoices"));
        t.clock.advanceMinutes(24 * 60);
        assertEquals(3L, n(counts("alice"), "overdueInvoices"));
    }

    @Test
    public void taskAndNotificationCountsBelongToTheCaller() throws Exception {
        for (int i = 0; i < 3; i++) {
            exec(t, "INSERT INTO TASK (TASK_KIND, TITLE, ASSIGNED_TO, DUE_DATE, PRIORITY, STATUS_CODE, CREATED_BY, "
                    + "CREATED_AT) VALUES (?,?,?,?,?,?,?,?)", "TASK", "t" + i, "alice", Dates.parse("2026-06-10"),
                    "NORMAL", i == 2 ? "DONE" : "OPEN", "seed", t.clock.now());
        }
        exec(t, "INSERT INTO TASK (TASK_KIND, TITLE, ASSIGNED_TO, DUE_DATE, PRIORITY, STATUS_CODE, CREATED_BY, "
                + "CREATED_AT) VALUES (?,?,?,?,?,?,?,?)", "TASK", "other", "bob", Dates.parse("2026-06-10"), "NORMAL",
                "OPEN", "seed", t.clock.now());
        exec(t, "INSERT INTO NOTIFICATION (USERNAME, SUBJECT_TEXT, READ_FLAG, CREATED_AT) VALUES (?,?,?,?)", "alice", "a",
                Integer.valueOf(0), t.clock.now());
        exec(t, "INSERT INTO NOTIFICATION (USERNAME, SUBJECT_TEXT, READ_FLAG, CREATED_AT) VALUES (?,?,?,?)", "alice", "b",
                Integer.valueOf(1), t.clock.now());
        exec(t, "INSERT INTO NOTIFICATION (USERNAME, SUBJECT_TEXT, READ_FLAG, CREATED_AT) VALUES (?,?,?,?)", "bob", "c",
                Integer.valueOf(0), t.clock.now());

        Map<String, Object> alice = counts("alice");
        assertEquals(2L, n(alice, "openTasks"));
        assertEquals(1L, n(alice, "unreadNotifications"));
        Map<String, Object> bob = counts("bob");
        assertEquals(1L, n(bob, "openTasks"));
        assertEquals(1L, n(bob, "unreadNotifications"));
        Map<String, Object> audra = counts("audra");
        assertEquals(0L, n(audra, "openTasks"));
        assertEquals(0L, n(audra, "unreadNotifications"));
    }

    @Test
    public void systemInformationIsPresent() {
        Map<String, Object> data = TestEnv.dataOf(as(t, "alice", "dash", "get"));
        Map<String, Object> system = map(data.get("system"));
        assertEquals("2026-06-01 09:00:00", system.get("serverTime"));
        assertNotNull(system.get("database"));
        assertTrue(String.valueOf(system.get("database")).toLowerCase().contains("derby"));
        assertEquals(Env.VERSION, system.get("version"));
        assertEquals(Boolean.TRUE, system.get("schedulerEnabled"));
    }

    @Test
    public void schedulerFlagFollowsTheConfiguration() throws Exception {
        Fixtures.Limited off = new Fixtures.Limited(t, "scheduler.enabled", "false", "auth", "dash");
        Map<String, Object> env = off.call("dash", "get", "{}", off.token("alice"));
        assertEquals(Boolean.FALSE, map(TestEnv.dataOf(env).get("system")).get("schedulerEnabled"));
    }

    @Test
    public void recentJobsAreTheLastTenNewestFirst() throws Exception {
        for (int day = 1; day <= 12; day++) {
            Fixtures.jobRun(t, "JOB_" + day, "2026-05-" + (day < 10 ? "0" + day : String.valueOf(day)),
                    day == 12 ? "FAILED" : "SUCCESS");
        }
        Map<String, Object> data = TestEnv.dataOf(as(t, "alice", "dash", "get"));
        List<Object> jobs = list(data.get("recentJobs"));
        assertEquals(10, jobs.size());
        assertEquals("JOB_12", map(jobs.get(0)).get("jobName"));
        assertEquals("FAILED", map(jobs.get(0)).get("statusCode"));
        assertEquals("JOB_3", map(jobs.get(9)).get("jobName"));
        assertNotNull(map(jobs.get(0)).get("startedAt"));
    }

    @Test
    public void auditorAndAdminMaySeeTheDashboard() {
        assertEquals("OK", code(as(t, "audra", "dash", "get")));
        assertEquals("OK", code(as(t, "adam", "dash", "get")));
    }

    @Test
    public void aRoleWithoutDashboardPermissionIsDeniedAndAudited() throws Exception {
        exec(t, "DELETE FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AGENT' AND PERM_CODE = 'DASHBOARD'");
        Map<String, Object> env = as(t, "alice", "dash", "get");
        assertEquals("E_DENIED", code(env));
        assertEquals(Integer.valueOf(403), env.get("httpStatus"));
        assertEquals(1L, audits(t, "dash/get", "DENIED"));
    }

    @Test
    public void signInIsRequiredAndUnknownActionIsNotFound() {
        assertEquals("E_AUTH", code(t.call("dash", "get", "{}", null)));
        assertEquals("E_NOT_FOUND", code(as(t, "alice", "dash", "refresh")));
    }

    @Test
    public void readingTheDashboardWritesNoAuditRow() throws Exception {
        as(t, "alice", "dash", "get");
        assertEquals(0L, audits(t, "dash/get", "SUCCESS"));
    }
}
