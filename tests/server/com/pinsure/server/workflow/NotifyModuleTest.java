package com.pinsure.server.workflow;

import static com.pinsure.server.report.Fixtures.PW;
import static com.pinsure.server.report.Fixtures.as;
import static com.pinsure.server.report.Fixtures.audits;
import static com.pinsure.server.report.Fixtures.code;
import static com.pinsure.server.report.Fixtures.count;
import static com.pinsure.server.report.Fixtures.fields;
import static com.pinsure.server.report.Fixtures.rows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.TestEnv;
import com.pinsure.server.Work;
import com.pinsure.server.report.Fixtures;

/** Notifications of the signed-in user only: listing, unread filter and marking read. */
public class NotifyModuleTest {
    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("notify", "auth", "notify");
        t.user("alice", PW, false, "AGENT");
        t.user("bob", PW, false, "AGENT");
        notifyUser("alice", "Policy referred", "Policy P1 needs review");
        notifyUser("alice", "Invoice overdue", "Invoice I1 is overdue");
        notifyUser("bob", "Bob only", "Not for Alice");
    }

    private void notifyUser(String user, String subject, String body) throws Exception {
        Connection c = t.env.db().open();
        try {
            Ctx ctx = t.ctx(c, "alice");
            Work.notifyUser(ctx, user, subject, body, "TEST");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
    }

    private int idOf(String user, String subject) throws Exception {
        return ((Number) Fixtures.scalar(t, "SELECT NOTIFICATION_ID FROM NOTIFICATION WHERE USERNAME = ? "
                + "AND SUBJECT_TEXT = ?", user, subject)).intValue();
    }

    @Test
    public void listShowsOnlyTheCallersNotificationsNewestFirst() {
        Map<String, Object> env = as(t, "alice", "notify", "list");
        assertEquals("OK", code(env));
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(env));
        assertEquals(2, rows.size());
        assertEquals("Invoice overdue", rows.get(0).get("subjectText"));
        assertEquals("Policy referred", rows.get(1).get("subjectText"));
        for (int i = 0; i < rows.size(); i++) {
            assertEquals("alice", rows.get(i).get("username"));
        }
        assertNotNull(rows.get(0).get("createdAt"));
    }

    @Test
    public void listOfAnotherUserNeverLeaks() {
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "bob", "notify", "list")));
        assertEquals(1, rows.size());
        assertEquals("Bob only", rows.get(0).get("subjectText"));
    }

    @Test
    public void unreadOnlyLeavesOutReadOnes() throws Exception {
        Fixtures.exec(t, "UPDATE NOTIFICATION SET READ_FLAG = 1 WHERE SUBJECT_TEXT = 'Policy referred'");
        Map<String, Object> env = as(t, "alice", "notify", "list", "unreadOnly", Boolean.TRUE);
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(env));
        assertEquals(1, rows.size());
        assertEquals("Invoice overdue", rows.get(0).get("subjectText"));
        assertEquals(2, rows(TestEnv.dataOf(as(t, "alice", "notify", "list"))).size());
    }

    @Test
    public void emptyListIsAnEmptyResultNotAnError() throws Exception {
        t.user("carol", PW, false, "AGENT");
        Map<String, Object> env = as(t, "carol", "notify", "list");
        assertEquals("OK", code(env));
        assertEquals(0, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.FALSE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void listIsBoundedByTheConfiguredLimit() throws Exception {
        Fixtures.Limited small = new Fixtures.Limited(t, 1, "auth", "notify");
        Map<String, Object> env = small.call("notify", "list", "{}", small.token("alice"));
        assertEquals("OK", code(env));
        assertEquals(1, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void markOneReadChangesOnlyThatRowAndReportsTheCount() throws Exception {
        int id = idOf("alice", "Policy referred");
        Map<String, Object> env = as(t, "alice", "notify", "read", "notificationId", Integer.valueOf(id));
        assertEquals("OK", code(env));
        assertEquals(1, ((Number) TestEnv.dataOf(env).get("updated")).intValue());
        assertEquals(1, ((Number) Fixtures.scalar(t, "SELECT READ_FLAG FROM NOTIFICATION WHERE NOTIFICATION_ID = ?",
                Integer.valueOf(id))).intValue());
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'alice' AND READ_FLAG = 0"));
    }

    @Test
    public void markingAnAlreadyReadNotificationUpdatesNothing() throws Exception {
        int id = idOf("alice", "Policy referred");
        as(t, "alice", "notify", "read", "notificationId", Integer.valueOf(id));
        Map<String, Object> env = as(t, "alice", "notify", "read", "notificationId", Integer.valueOf(id));
        assertEquals("OK", code(env));
        assertEquals(0, ((Number) TestEnv.dataOf(env).get("updated")).intValue());
    }

    @Test
    public void markAllReadTouchesOnlyTheCallersRows() throws Exception {
        Map<String, Object> env = as(t, "alice", "notify", "read", "all", Boolean.TRUE);
        assertEquals("OK", code(env));
        assertEquals(2, ((Number) TestEnv.dataOf(env).get("updated")).intValue());
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'alice' AND READ_FLAG = 0"));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'bob' AND READ_FLAG = 0"));
    }

    @Test
    public void anotherUsersNotificationIsNotFoundAndStaysUnread() throws Exception {
        int id = idOf("bob", "Bob only");
        Map<String, Object> env = as(t, "alice", "notify", "read", "notificationId", Integer.valueOf(id));
        assertEquals("E_NOT_FOUND", code(env));
        assertEquals(Integer.valueOf(404), env.get("httpStatus"));
        assertEquals(0, ((Number) Fixtures.scalar(t, "SELECT READ_FLAG FROM NOTIFICATION WHERE NOTIFICATION_ID = ?",
                Integer.valueOf(id))).intValue());
    }

    @Test
    public void readNeedsAnIdOrAll() {
        Map<String, Object> env = as(t, "alice", "notify", "read");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("notificationId"));
    }

    @Test
    public void badIdIsRejectedWithTheFieldName() {
        Map<String, Object> env = as(t, "alice", "notify", "read", "notificationId", "abc");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("notificationId"));
        env = as(t, "alice", "notify", "read", "notificationId", Integer.valueOf(0));
        assertEquals("E_VALIDATION", code(env));
    }

    @Test
    public void markingReadIsAudited() throws Exception {
        int id = idOf("alice", "Policy referred");
        as(t, "alice", "notify", "read", "notificationId", Integer.valueOf(id));
        assertEquals(1L, audits(t, "notify/read", "SUCCESS"));
        assertEquals("alice", Fixtures.scalar(t, "SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'notify/read'"));
    }

    @Test
    public void rejectedReadWritesNoSuccessAuditAndChangesNothing() throws Exception {
        as(t, "alice", "notify", "read");
        assertEquals(0L, audits(t, "notify/read", "SUCCESS"));
        assertEquals(2L, count(t, "SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'alice' AND READ_FLAG = 0"));
    }

    @Test
    public void signInIsRequired() {
        assertEquals("E_AUTH", code(t.call("notify", "list", "{}", null)));
        assertEquals("E_AUTH", code(t.call("notify", "read", "{\"all\":true}", null)));
    }

    @Test
    public void createdByWorkNotifyUserIsVisibleToTheRecipient() {
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "notify", "list")));
        assertTrue(rows.get(0).get("sourceRef") != null);
        assertEquals("TEST", rows.get(0).get("sourceRef"));
        assertEquals(Integer.valueOf(0), Integer.valueOf(((Number) rows.get(0).get("readFlag")).intValue()));
    }
}
