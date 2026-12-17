package com.pinsure.server.lookup;

import static com.pinsure.server.report.Fixtures.PW;
import static com.pinsure.server.report.Fixtures.as;
import static com.pinsure.server.report.Fixtures.code;
import static com.pinsure.server.report.Fixtures.exec;
import static com.pinsure.server.report.Fixtures.fields;
import static com.pinsure.server.report.Fixtures.rows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;
import com.pinsure.server.report.Fixtures;

/** The read-only reference lists, through the real dispatcher and Derby. */
public class LookupModuleTest {
    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("lookup", "auth", "lookup");
        t.user("alice", PW, false, "AGENT");
        t.user("audra", PW, false, "AUDITOR");
    }

    private static boolean has(List<Map<String, Object>> rows, String key, String value) {
        for (int i = 0; i < rows.size(); i++) {
            if (value.equals(rows.get(i).get(key))) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void listReturnsActiveValuesOfTheCategoryInSortOrder() {
        Map<String, Object> env = as(t, "alice", "lookup", "list", "category", "STATE");
        assertEquals("OK", code(env));
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(env));
        assertEquals(6, rows.size());
        assertEquals("CO", rows.get(0).get("lookupCode"));
        assertEquals("Colorado", rows.get(0).get("label"));
        assertEquals("WA", rows.get(5).get("lookupCode"));
        assertEquals(6, ((Number) TestEnv.dataOf(env).get("count")).intValue());
        assertEquals(Boolean.FALSE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void inactiveValuesAreLeftOut() throws Exception {
        exec(t, "UPDATE LOOKUP_VALUE SET ACTIVE_FLAG = 0 WHERE CATEGORY = 'STATE' AND LOOKUP_CODE = 'FL'");
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "list", "category", "STATE")));
        assertEquals(5, rows.size());
        assertFalse(has(rows, "lookupCode", "FL"));
    }

    @Test
    public void statesIsTheStateCategory() {
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "states")));
        assertEquals(6, rows.size());
        assertTrue(has(rows, "lookupCode", "TX"));
    }

    @Test
    public void listWithoutCategoryNamesTheField() {
        Map<String, Object> env = as(t, "alice", "lookup", "list");
        assertEquals("E_VALIDATION", code(env));
        assertEquals(Integer.valueOf(400), env.get("httpStatus"));
        assertNotNull(fields(env).get("category"));
    }

    @Test
    public void listWithTooLongCategoryNamesTheField() {
        Map<String, Object> env = as(t, "alice", "lookup", "list", "category", "THIS_CATEGORY_NAME_IS_FAR_TOO_LONG");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("category"));
    }

    @Test
    public void unknownCategoryIsAnEmptyListNotAnError() {
        Map<String, Object> env = as(t, "alice", "lookup", "list", "category", "NO_SUCH_CATEGORY");
        assertEquals("OK", code(env));
        assertEquals(0, rows(TestEnv.dataOf(env)).size());
    }

    @Test
    public void injectedTextIsOnlyEverAValue() throws Exception {
        Map<String, Object> env = as(t, "alice", "lookup", "list", "category", "STATE' OR '1'='1");
        assertEquals("OK", code(env));
        assertEquals(0, rows(TestEnv.dataOf(env)).size());
        assertEquals(6L, Fixtures.count(t, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'STATE'"));
    }

    @Test
    public void agentsListsOnlyActiveAgentsByName() throws Exception {
        Fixtures.agent(t, "AG-B", "Beta Agency", "ACTIVE");
        Fixtures.agent(t, "AG-A", "Alpha Agency", "ACTIVE");
        Fixtures.agent(t, "AG-X", "Closed Agency", "INACTIVE");
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "agents")));
        assertEquals(2, rows.size());
        assertEquals("Alpha Agency", rows.get(0).get("agentName"));
        assertEquals("AG-A", rows.get(0).get("agentCode"));
        assertEquals("CO", rows.get(0).get("stateCode"));
        assertNotNull(rows.get(0).get("agentId"));
        assertFalse(has(rows, "agentCode", "AG-X"));
    }

    @Test
    public void agentsIsEmptyWhenThereAreNone() {
        Map<String, Object> env = as(t, "alice", "lookup", "agents");
        assertEquals("OK", code(env));
        assertEquals(0, rows(TestEnv.dataOf(env)).size());
    }

    @Test
    public void plansListsTheActivePaymentPlans() throws Exception {
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "plans")));
        assertEquals(4, rows.size());
        assertTrue(has(rows, "planCode", "ANNUAL"));
        assertTrue(has(rows, "planCode", "MONTH10"));
        exec(t, "UPDATE PAYMENT_PLAN SET ACTIVE_FLAG = 0 WHERE PLAN_CODE = 'QUARTER'");
        rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "plans")));
        assertEquals(3, rows.size());
        assertFalse(has(rows, "planCode", "QUARTER"));
    }

    @Test
    public void coveragesListsTheRateCoverages() {
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "coverages")));
        assertEquals(6, rows.size());
        assertTrue(has(rows, "coverageCode", "DWELL"));
        assertTrue(has(rows, "coverageCode", "LIAB"));
        assertNotNull(rows.get(0).get("description"));
    }

    @Test
    public void everySignedInUserMayReadIncludingAnAuditor() {
        assertEquals("OK", code(as(t, "audra", "lookup", "states")));
        assertEquals("OK", code(as(t, "audra", "lookup", "plans")));
    }

    @Test
    public void signInIsRequired() {
        Map<String, Object> env = t.call("lookup", "states", "{}", null);
        assertEquals("E_AUTH", code(env));
        assertEquals(Integer.valueOf(401), env.get("httpStatus"));
    }

    @Test
    public void unknownActionIsNotFound() {
        Map<String, Object> env = as(t, "alice", "lookup", "save", "category", "STATE");
        assertEquals("E_NOT_FOUND", code(env));
        assertEquals(Integer.valueOf(404), env.get("httpStatus"));
    }

    @Test
    public void readingWritesNoAuditRows() throws Exception {
        long before = Fixtures.count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE LIKE 'lookup/%'");
        as(t, "alice", "lookup", "states");
        assertEquals(before, Fixtures.count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE LIKE 'lookup/%'"));
    }
}
