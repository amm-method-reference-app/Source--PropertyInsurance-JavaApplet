package com.pinsure.server.workflow;

import static com.pinsure.server.report.Fixtures.PW;
import static com.pinsure.server.report.Fixtures.as;
import static com.pinsure.server.report.Fixtures.audits;
import static com.pinsure.server.report.Fixtures.code;
import static com.pinsure.server.report.Fixtures.count;
import static com.pinsure.server.report.Fixtures.fields;
import static com.pinsure.server.report.Fixtures.map;
import static com.pinsure.server.report.Fixtures.rows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;
import com.pinsure.server.report.Fixtures;

/** Tasks and diary entries: validation, who may change what, status rules, audit and rollback. */
public class TaskModuleTest {
    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("task", "auth", "task");
        t.user("alice", PW, false, "AGENT");
        t.user("bob", PW, false, "UNDERWRITER");
        t.user("carol", PW, false, "CLAIMS_MGR");
        t.user("adam", PW, false, "ADMIN");
        t.user("audra", PW, false, "AUDITOR");
    }

    private Map<String, Object> create(String as, String assignedTo, String title) {
        return as(t, as, "task", "create", "taskKind", "TASK", "title", title, "assignedTo", assignedTo, "dueDate",
                "2026-06-10", "priority", "NORMAL");
    }

    private int createdId(Map<String, Object> env) {
        assertEquals("OK", code(env));
        return ((Number) map(TestEnv.dataOf(env).get("task")).get("taskId")).intValue();
    }

    @Test
    public void createStoresAnOpenTaskAndAuditsIt() throws Exception {
        Map<String, Object> env = as(t, "alice", "task", "create", "taskKind", "DIARY", "title", "Call the insured",
                "assignedTo", "bob", "dueDate", "2026-06-10", "priority", "HIGH", "description", "Ask about the roof",
                "entityType", "POLICY", "entityId", Integer.valueOf(7));
        assertEquals("OK", code(env));
        Map<String, Object> task = map(TestEnv.dataOf(env).get("task"));
        assertEquals("DIARY", task.get("taskKind"));
        assertEquals("OPEN", task.get("statusCode"));
        assertEquals("bob", task.get("assignedTo"));
        assertEquals("alice", task.get("createdBy"));
        assertEquals("2026-06-10", task.get("dueDate"));
        assertEquals("HIGH", task.get("priority"));
        assertEquals("POLICY", task.get("entityType"));
        assertEquals(7L, ((Number) task.get("entityId")).longValue());
        assertNull(task.get("completedAt"));
        assertEquals(1L, audits(t, "task/create", "SUCCESS"));
        assertEquals("alice", Fixtures.scalar(t, "SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'task/create'"));
    }

    @Test
    public void createWithoutRequiredFieldsNamesEachOne() {
        Map<String, Object> env = as(t, "alice", "task", "create");
        assertEquals("E_VALIDATION", code(env));
        Map<String, Object> f = fields(env);
        assertNotNull(f.get("taskKind"));
        assertNotNull(f.get("title"));
        assertNotNull(f.get("assignedTo"));
        assertNotNull(f.get("dueDate"));
        assertNotNull(f.get("priority"));
    }

    @Test
    public void createRejectsBadValuesAndStoresNothing() throws Exception {
        Map<String, Object> env = as(t, "alice", "task", "create", "taskKind", "MEMO", "title", "x", "assignedTo", "bob",
                "dueDate", "10/06/2026", "priority", "URGENT");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("taskKind"));
        assertNotNull(fields(env).get("dueDate"));
        assertNotNull(fields(env).get("priority"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM TASK"));
        assertEquals(0L, audits(t, "task/create", "SUCCESS"));
    }

    @Test
    public void titleLengthBoundary() {
        StringBuilder ok = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            ok.append('a');
        }
        assertEquals("OK", code(create("alice", "bob", ok.toString())));
        Map<String, Object> env = create("alice", "bob", ok.toString() + "a");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("title"));
    }

    @Test
    public void assignedToMustBeAnActiveUser() throws Exception {
        Map<String, Object> env = create("alice", "nobody", "Orphan");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("assignedTo"));
        Fixtures.exec(t, "UPDATE APP_USER SET STATUS_CODE = 'DISABLED' WHERE USERNAME = 'bob'");
        env = create("alice", "bob", "To a disabled user");
        assertEquals("E_VALIDATION", code(env));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM TASK"));
    }

    @Test
    public void entityTypeAndIdGoTogether() {
        Map<String, Object> env = as(t, "alice", "task", "create", "taskKind", "TASK", "title", "t", "assignedTo", "bob",
                "dueDate", "2026-06-10", "priority", "LOW", "entityType", "CLAIM");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("entityId"));
        env = as(t, "alice", "task", "create", "taskKind", "TASK", "title", "t", "assignedTo", "bob", "dueDate",
                "2026-06-10", "priority", "LOW", "entityId", Integer.valueOf(3));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("entityType"));
    }

    @Test
    public void createRollsBackWhenAFailureIsInjectedAfterTheInsert() throws Exception {
        t.env.injectFailure("task.create");
        Map<String, Object> env = create("alice", "bob", "Will not survive");
        assertEquals("E_INTERNAL", code(env));
        assertEquals(Integer.valueOf(500), env.get("httpStatus"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM TASK"));
        assertEquals(0L, audits(t, "task/create", "SUCCESS"));
        assertEquals(1L, audits(t, "task/create", "FAILURE"));
        t.env.clearFailures();
        assertEquals("OK", code(create("alice", "bob", "Now it works")));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM TASK"));
    }

    @Test
    public void auditorHasNoTaskPermissionAndIsDeniedWithAnAuditRow() throws Exception {
        Map<String, Object> env = create("audra", "bob", "Not allowed");
        assertEquals("E_DENIED", code(env));
        assertEquals(Integer.valueOf(403), env.get("httpStatus"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM TASK"));
        assertEquals(1L, audits(t, "task/create", "DENIED"));
        assertEquals("E_DENIED", code(as(t, "audra", "task", "list")));
    }

    @Test
    public void listMineShowsAssignedTasksOnlyOrderedByDueDate() throws Exception {
        create("alice", "bob", "For Bob");
        as(t, "alice", "task", "create", "taskKind", "TASK", "title", "Earlier", "assignedTo", "bob", "dueDate",
                "2026-06-02", "priority", "LOW");
        create("bob", "alice", "For Alice");
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "bob", "task", "list")));
        assertEquals(2, rows.size());
        assertEquals("Earlier", rows.get(0).get("title"));
        assertEquals("For Bob", rows.get(1).get("title"));
        rows = rows(TestEnv.dataOf(as(t, "alice", "task", "list", "scope", "MINE")));
        assertEquals(1, rows.size());
        assertEquals("For Alice", rows.get(0).get("title"));
    }

    @Test
    public void listFiltersByStatusAndKind() throws Exception {
        int id = createdId(create("alice", "bob", "Done soon"));
        as(t, "alice", "task", "create", "taskKind", "DIARY", "title", "A diary", "assignedTo", "bob", "dueDate",
                "2026-06-11", "priority", "LOW");
        as(t, "bob", "task", "complete", "taskId", Integer.valueOf(id));
        assertEquals(1, rows(TestEnv.dataOf(as(t, "bob", "task", "list", "status", "OPEN"))).size());
        assertEquals(1, rows(TestEnv.dataOf(as(t, "bob", "task", "list", "status", "DONE"))).size());
        assertEquals(1, rows(TestEnv.dataOf(as(t, "bob", "task", "list", "kind", "DIARY"))).size());
        assertEquals(0, rows(TestEnv.dataOf(as(t, "bob", "task", "list", "status", "CANCELLED"))).size());
        assertEquals("E_VALIDATION", code(as(t, "bob", "task", "list", "status", "WAITING")));
    }

    @Test
    public void listAllNeedsAdminOrClaimAssignAndDeniedIsAudited() throws Exception {
        create("alice", "bob", "For Bob");
        create("bob", "alice", "For Alice");
        Map<String, Object> env = as(t, "alice", "task", "list", "scope", "ALL");
        assertEquals("E_DENIED", code(env));
        assertEquals(1L, audits(t, "task/list", "DENIED"));
        assertEquals(2, rows(TestEnv.dataOf(as(t, "adam", "task", "list", "scope", "ALL"))).size());
        assertEquals(2, rows(TestEnv.dataOf(as(t, "carol", "task", "list", "scope", "ALL"))).size());
    }

    @Test
    public void listIsBoundedByTheConfiguredLimit() throws Exception {
        create("alice", "bob", "One");
        create("alice", "bob", "Two");
        create("alice", "bob", "Three");
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "task");
        Map<String, Object> env = small.call("task", "list", "{}", small.token("bob"));
        assertEquals("OK", code(env));
        assertEquals(2, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void assigneeCompletesAndTheTimeIsRecorded() throws Exception {
        int id = createdId(create("alice", "bob", "Review"));
        Map<String, Object> env = as(t, "bob", "task", "complete", "taskId", Integer.valueOf(id));
        assertEquals("OK", code(env));
        Map<String, Object> task = map(TestEnv.dataOf(env).get("task"));
        assertEquals("DONE", task.get("statusCode"));
        assertNotNull(task.get("completedAt"));
        assertEquals(1L, audits(t, "task/complete", "SUCCESS"));
    }

    @Test
    public void creatorAndAdministratorMayChangeButAnotherUserMayNot() throws Exception {
        int id1 = createdId(create("alice", "bob", "By Alice for Bob"));
        int id2 = createdId(create("alice", "bob", "Second"));
        Map<String, Object> env = as(t, "carol", "task", "complete", "taskId", Integer.valueOf(id1));
        assertEquals("E_DENIED", code(env));
        assertEquals("OPEN", Fixtures.scalar(t, "SELECT STATUS_CODE FROM TASK WHERE TASK_ID = ?", Integer.valueOf(id1)));
        assertEquals(1L, audits(t, "task/complete", "DENIED"));
        assertEquals("OK", code(as(t, "alice", "task", "complete", "taskId", Integer.valueOf(id1))));
        assertEquals("OK", code(as(t, "adam", "task", "cancel", "taskId", Integer.valueOf(id2))));
        assertEquals("CANCELLED", Fixtures.scalar(t, "SELECT STATUS_CODE FROM TASK WHERE TASK_ID = ?",
                Integer.valueOf(id2)));
    }

    @Test
    public void onlyOpenTasksChange() throws Exception {
        int id = createdId(create("alice", "bob", "Once only"));
        assertEquals("OK", code(as(t, "bob", "task", "cancel", "taskId", Integer.valueOf(id))));
        Map<String, Object> env = as(t, "bob", "task", "complete", "taskId", Integer.valueOf(id));
        assertEquals("E_STATE", code(env));
        assertEquals(Integer.valueOf(409), env.get("httpStatus"));
        assertEquals("CANCELLED", Fixtures.scalar(t, "SELECT STATUS_CODE FROM TASK WHERE TASK_ID = ?",
                Integer.valueOf(id)));
        assertEquals("E_STATE", code(as(t, "bob", "task", "cancel", "taskId", Integer.valueOf(id))));
        assertEquals(1L, audits(t, "task/complete", "FAILURE"));
    }

    @Test
    public void unknownTaskIsNotFoundAndMissingIdIsValidation() {
        assertEquals("E_NOT_FOUND", code(as(t, "bob", "task", "complete", "taskId", Integer.valueOf(9999))));
        Map<String, Object> env = as(t, "bob", "task", "complete");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("taskId"));
        assertEquals("E_VALIDATION", code(as(t, "bob", "task", "cancel", "taskId", "abc")));
    }

    @Test
    public void cancelWritesAnAuditRowWithTheNewStatus() throws Exception {
        int id = createdId(create("alice", "bob", "To cancel"));
        assertEquals("OK", code(as(t, "alice", "task", "cancel", "taskId", Integer.valueOf(id))));
        assertEquals(1L, audits(t, "task/cancel", "SUCCESS"));
        String detail = (String) Fixtures.scalar(t, "SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'task/cancel'");
        assertTrue(detail.contains("CANCELLED"));
    }
}
