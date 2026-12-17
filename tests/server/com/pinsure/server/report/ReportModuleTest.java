package com.pinsure.server.report;

import static com.pinsure.server.report.Fixtures.PW;
import static com.pinsure.server.report.Fixtures.as;
import static com.pinsure.server.report.Fixtures.audits;
import static com.pinsure.server.report.Fixtures.code;
import static com.pinsure.server.report.Fixtures.count;
import static com.pinsure.server.report.Fixtures.dec;
import static com.pinsure.server.report.Fixtures.exec;
import static com.pinsure.server.report.Fixtures.fields;
import static com.pinsure.server.report.Fixtures.list;
import static com.pinsure.server.report.Fixtures.map;
import static com.pinsure.server.report.Fixtures.rows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Csv;
import com.pinsure.common.Dates;
import com.pinsure.server.TestEnv;

/**
 * The filtered reports and their CSV export, through the real dispatcher and an embedded Derby database. The clock
 * stands still at 2026-06-01 09:00:00, so the aging buckets and renewal windows are exact.
 */
public class ReportModuleTest {
    private TestEnv t;

    private int ag1;
    private int ag2;
    private int c1;
    private int c2;
    private int p100;
    private int p101;
    private int p102;
    private int p103;
    private int p104;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("report", "auth", "report");
        t.user("adam", PW, false, "ADMIN");
        t.user("alice", PW, false, "AGENT");
        t.user("bob", PW, false, "UNDERWRITER");
        t.user("audra", PW, false, "AUDITOR");
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> run(String user, String reportCode, Object... kv) {
        return as(t, user, "report", "run", withCode(reportCode, kv));
    }

    private Map<String, Object> csv(String user, String reportCode, Object... kv) {
        return as(t, user, "report", "csv", withCode(reportCode, kv));
    }

    private static Object[] withCode(String reportCode, Object[] kv) {
        Object[] a = new Object[kv.length + 2];
        a[0] = "code";
        a[1] = reportCode;
        System.arraycopy(kv, 0, a, 2, kv.length);
        return a;
    }

    private static Map<String, Object> ok(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "OK", code(envelope));
        return TestEnv.dataOf(envelope);
    }

    private static List<Object> row(Map<String, Object> data, int i) {
        return list(list(data.get("rows")).get(i));
    }

    private static int rowCount(Map<String, Object> data) {
        return list(data.get("rows")).size();
    }

    /** Integers compare as numbers (the wire parses them as Long); everything else must be equal text. */
    private static void assertRow(List<Object> actual, Object... expected) {
        assertEquals("cells of " + actual, expected.length, actual.size());
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] instanceof Integer) {
                assertTrue("cell " + i + " of " + actual, actual.get(i) instanceof Number);
                assertEquals("cell " + i + " of " + actual, ((Integer) expected[i]).longValue(),
                        ((Number) actual.get(i)).longValue());
            } else {
                assertEquals("cell " + i + " of " + actual, expected[i], actual.get(i));
            }
        }
    }

    private static Timestamp at(String day, int hour) {
        return new Timestamp(Dates.parse(day).getTime() + hour * 3600000L);
    }

    private int policy(String no, int customer, int agent, String type, String status, String from, String to,
            String total) throws Exception {
        Object o = Fixtures.scalar(t, "SELECT MIN(PROPERTY_ID) FROM PROPERTY WHERE CUSTOMER_ID = ?",
                Integer.valueOf(customer));
        int property = ((Number) o).intValue();
        return Fixtures.policy(t, no, customer, property, agent, type, status, from, to, total);
    }

    /** Five policies of two agents and two customers. */
    private void seedPolicies() throws Exception {
        ag1 = Fixtures.agent(t, "AG1", "Agent One", "ACTIVE");
        ag2 = Fixtures.agent(t, "AG2", "Agent Two", "ACTIVE");
        c1 = Fixtures.customer(t, "C-1", "Jane", "Smith", "ACTIVE");
        c2 = Fixtures.customer(t, "C-2", "Tom", "Jones", "ACTIVE");
        Fixtures.property(t, c1);
        Fixtures.property(t, c2);
        p100 = policy("P-100", c1, ag1, "HO3", "ACTIVE", "2025-07-01", "2026-07-01", "1200.00");
        p101 = policy("P-101", c2, ag2, "HO5", "ACTIVE", "2025-12-01", "2026-12-01", "2000.50");
        p102 = policy("P-102", c1, ag1, "HO3", "QUOTE", "2026-06-15", "2027-06-15", "900.00");
        p103 = policy("P-103", c2, ag1, "HO6", "CANCELLED", "2025-01-01", "2026-01-01", "500.00");
        p104 = policy("P-104", c1, ag2, "HO3", "ACTIVE", "2025-06-01", "2026-06-01", "800.00");
    }

    /** Five claims; three are open. */
    private void seedClaims() throws Exception {
        Fixtures.claim(t, "CL-1", p100, "2026-05-01", "2026-05-10", "FNOL", null, "5000.00", "0.00");
        Fixtures.claim(t, "CL-2", p100, "2026-03-01", "2026-03-10", "ASSIGNED", "carol", "8000.00", "3000.00");
        Fixtures.claim(t, "CL-3", p101, "2025-12-01", "2025-12-02", "INVESTIGATING", "carol", "10000.00", "12000.00");
        Fixtures.claim(t, "CL-4", p101, "2026-02-01", "2026-02-01", "CLOSED", null, "0.00", "2000.00");
        Fixtures.claim(t, "CL-5", p103, "2025-11-01", "2025-11-01", "SETTLED", null, "1000.00", "1000.00");
    }

    /** Eleven invoices on the aging boundaries (today is 2026-06-01). */
    private void seedInvoices() throws Exception {
        Fixtures.invoice(t, "INV-1", p100, 1, "2026-06-15", "300.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-2", p100, 2, "2026-06-01", "300.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-3", p100, 3, "2026-05-31", "300.00", "100.00", "0.00", "PARTIAL");
        Fixtures.invoice(t, "INV-4", p101, 1, "2026-05-02", "500.00", "0.00", "25.00", "OPEN");
        Fixtures.invoice(t, "INV-5", p101, 2, "2026-05-01", "500.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-6", p101, 3, "2026-04-02", "100.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-7", p104, 1, "2026-04-01", "400.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-8", p104, 2, "2026-03-03", "50.00", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-9", p104, 3, "2026-03-02", "75.50", "0.00", "0.00", "OPEN");
        Fixtures.invoice(t, "INV-10", p103, 1, "2025-01-01", "999.00", "999.00", "0.00", "PAID");
        Fixtures.invoice(t, "INV-11", p103, 2, "2025-02-01", "1000.00", "0.00", "0.00", "VOID");
    }

    private void commission(int agent, String type, String basis, String amount, String day, int hour) throws Exception {
        exec(t, "INSERT INTO COMMISSION_TXN (AGENT_ID, POLICY_ID, TXN_TYPE, BASIS_AMT, COMMISSION_AMT, CREATED_AT) "
                + "VALUES (?,?,?,?,?,?)", Integer.valueOf(agent), Integer.valueOf(p100), type, dec(basis), dec(amount),
                at(day, hour));
    }

    private void seedCommissions() throws Exception {
        commission(ag1, "NEW", "1200.00", "144.00", "2026-05-10", 10);
        commission(ag1, "RENEWAL", "1000.00", "80.00", "2026-05-20", 10);
        commission(ag1, "CHARGEBACK", "200.00", "-24.00", "2026-04-15", 10);
        commission(ag2, "NEW", "2000.50", "260.07", "2026-05-15", 10);
    }

    private int treaty(String no) throws Exception {
        return ((Number) Fixtures.scalar(t, "SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = ?", no)).intValue();
    }

    private int cession(String treatyNo, int policy, int claimId, String type, String basis, String ceded)
            throws Exception {
        if (claimId == 0) {
            return exec(t, "INSERT INTO CESSION (TREATY_ID, POLICY_ID, CESSION_TYPE, BASIS_AMT, CEDED_AMT, CREATED_AT) "
                    + "VALUES (?,?,?,?,?,?)", Integer.valueOf(treaty(treatyNo)), Integer.valueOf(policy), type,
                    dec(basis), dec(ceded), at("2026-05-01", 10));
        }
        return exec(t, "INSERT INTO CESSION (TREATY_ID, POLICY_ID, CLAIM_ID, CESSION_TYPE, BASIS_AMT, CEDED_AMT, "
                + "CREATED_AT) VALUES (?,?,?,?,?,?,?)", Integer.valueOf(treaty(treatyNo)), Integer.valueOf(policy),
                Integer.valueOf(claimId), type, dec(basis), dec(ceded), at("2026-05-02", 10));
    }

    private int claimId(String no) throws Exception {
        return ((Number) Fixtures.scalar(t, "SELECT CLAIM_ID FROM CLAIM WHERE CLAIM_NO = ?", no)).intValue();
    }

    private void seedCessions() throws Exception {
        cession("TR-QS-01", p100, 0, "PREMIUM", "1200.00", "360.00");
        cession("TR-QS-01", p101, 0, "PREMIUM", "2000.50", "600.15");
        cession("TR-QS-01", p100, claimId("CL-2"), "LOSS", "3000.00", "900.00");
        cession("TR-QS-01", p100, claimId("CL-1"), "LOSS", "5000.00", "1500.00");
        cession("TR-QS-01", p100, claimId("CL-2"), "LOSS", "8000.00", "2400.00");
        cession("TR-SP-01", p101, 0, "PREMIUM", "2000.50", "1000.25");
    }

    private void seedAudit(String user, String action, String entityType, String entityId, String outcome, Timestamp when)
            throws Exception {
        exec(t, "INSERT INTO AUDIT_LOG (EVENT_TIME, USERNAME, ACTION_CODE, ENTITY_TYPE, ENTITY_ID, OUTCOME, DETAIL) "
                + "VALUES (?,?,?,?,?,?,?)", when, user, action, entityType, entityId, outcome, "seeded");
    }

    private void seedEverything() throws Exception {
        seedPolicies();
        seedClaims();
        seedInvoices();
        seedCommissions();
        seedCessions();
        Fixtures.jobRun(t, "RENEWAL", "2026-05-01", "SUCCESS");
        Fixtures.jobRun(t, "PAYMENT", "2026-05-02", "SUCCESS");
        Fixtures.jobRun(t, "RENEWAL", "2026-05-03", "PARTIAL");
        seedAudit("seedA", "policy/bind", "POLICY", "7", "SUCCESS", at("2026-05-10", 9));
    }

    // ------------------------------------------------------------------ catalog, access, validation

    @Test
    public void catalogHidesTheReportsTheCallerMayNotRun() {
        Map<String, Object> agent = ok(as(t, "alice", "report", "catalog"));
        List<String> agentCodes = codes(agent);
        assertEquals(9, agentCodes.size());
        assertFalse(agentCodes.contains("JOB_HISTORY"));
        assertFalse(agentCodes.contains("AUDIT_EXTRACT"));
        assertTrue(agentCodes.contains("POLICY_LIST"));
        assertEquals(9, ((Number) agent.get("count")).intValue());

        Map<String, Object> admin = ok(as(t, "adam", "report", "catalog"));
        assertEquals(11, codes(admin).size());
        assertTrue(codes(admin).contains("JOB_HISTORY"));
        assertTrue(codes(admin).contains("AUDIT_EXTRACT"));
        assertEquals(11, codes(ok(as(t, "audra", "report", "catalog"))).size());
        assertEquals(9, codes(ok(as(t, "bob", "report", "catalog"))).size());
    }

    private static List<String> codes(Map<String, Object> data) {
        List<String> out = new ArrayList<String>();
        List<Map<String, Object>> rows = rows(data);
        for (int i = 0; i < rows.size(); i++) {
            assertNotNull(rows.get(i).get("title"));
            assertNotNull(rows.get(i).get("filters"));
            out.add((String) rows.get(i).get("code"));
        }
        return out;
    }

    @Test
    public void catalogNamesTheFiltersOfEachReport() {
        List<Map<String, Object>> rows = rows(ok(as(t, "adam", "report", "catalog")));
        for (int i = 0; i < rows.size(); i++) {
            if ("POLICY_LIST".equals(rows.get(i).get("code"))) {
                assertEquals(Arrays.asList((Object) "status", "fromDate", "toDate", "agentId"), rows.get(i).get("filters"));
            }
            if ("CLAIMS_AGING".equals(rows.get(i).get("code"))) {
                assertTrue(list(rows.get(i).get("filters")).isEmpty());
            }
        }
    }

    @Test
    public void signInIsRequiredAndUnknownActionsAreNotFound() {
        Map<String, Object> env = t.call("report", "run", "{\"code\":\"POLICY_LIST\"}", null);
        assertEquals("E_AUTH", code(env));
        assertEquals(Integer.valueOf(401), env.get("httpStatus"));
        assertEquals("E_NOT_FOUND", code(as(t, "adam", "report", "dropEverything")));
    }

    @Test
    public void withoutTheReportPermissionNothingRuns() throws Exception {
        exec(t, "DELETE FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AGENT' AND PERM_CODE = 'REPORT_RUN'");
        seedPolicies();
        Map<String, Object> env = run("alice", "POLICY_LIST");
        assertEquals("E_DENIED", code(env));
        assertEquals(Integer.valueOf(403), env.get("httpStatus"));
        assertFalse(env.containsKey("data"));
        assertEquals("E_DENIED", code(as(t, "alice", "report", "catalog")));
        assertEquals("E_DENIED", code(csv("alice", "POLICY_LIST")));
        assertEquals(1L, audits(t, "report/run", "DENIED"));
        assertEquals(1L, audits(t, "report/csv", "DENIED"));
        assertEquals(1L, audits(t, "report/catalog", "DENIED"));
        assertEquals(0L, audits(t, "report/csv", "SUCCESS"));
    }

    @Test
    public void theCodeIsRequiredAndMustBeAKnownReport() throws Exception {
        Map<String, Object> env = as(t, "adam", "report", "run");
        assertEquals("E_VALIDATION", code(env));
        assertEquals(Integer.valueOf(400), env.get("httpStatus"));
        assertEquals("Required", fields(env).get("code"));
        env = run("adam", "NO_SUCH_REPORT");
        assertEquals("E_VALIDATION", code(env));
        assertEquals("Not an allowed value", fields(env).get("code"));
        env = run("adam", "policy_list");
        assertEquals("E_VALIDATION", code(env));
        env = run("adam", "POLICY_LIST'; DROP TABLE POLICY; --");
        assertEquals("E_VALIDATION", code(env));
        assertEquals("E_VALIDATION", code(csv("adam", "NO_SUCH_REPORT")));
        assertEquals(0L, audits(t, "report/csv", "SUCCESS"));
    }

    @Test
    public void filterErrorsNameTheField() throws Exception {
        Map<String, Object> env = run("adam", "POLICY_LIST", "status", "FNOL");
        assertEquals("E_VALIDATION", code(env));
        assertEquals("Not an allowed value", fields(env).get("status"));
        env = run("adam", "CLAIMS_LIST", "status", "ACTIVE");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("status"));
        env = run("adam", "POLICY_LIST", "fromDate", "01/05/2026", "toDate", "2026-13-40");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("fromDate"));
        assertNotNull(fields(env).get("toDate"));
        env = run("adam", "POLICY_LIST", "fromDate", "2026-05-10", "toDate", "2026-05-09");
        assertEquals("E_VALIDATION", code(env));
        assertEquals("Must not be before fromDate", fields(env).get("toDate"));
        assertEquals("E_VALIDATION", code(run("adam", "POLICY_LIST", "agentId", Integer.valueOf(0))));
        assertEquals("E_VALIDATION", code(run("adam", "POLICY_LIST", "agentId", "abc")));
        assertEquals("E_VALIDATION", code(run("adam", "POLICY_LIST", "status", "ACTIVE' OR '1'='1")));
        env = run("adam", "POLICY_RENEWALS", "days", Integer.valueOf(0));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("days"));
        assertEquals("E_VALIDATION", code(run("adam", "POLICY_RENEWALS", "days", Integer.valueOf(3651))));
        assertEquals("OK", code(run("adam", "POLICY_RENEWALS", "days", Integer.valueOf(3650))));
        assertEquals("OK", code(run("adam", "POLICY_RENEWALS", "days", Integer.valueOf(1))));
        env = run("adam", "BORDEREAUX", "treatyId", Integer.valueOf(0));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("treatyId"));
        env = run("adam", "BORDEREAUX", "treatyId", Integer.valueOf(99999));
        assertEquals("E_VALIDATION", code(env));
        assertEquals("No such treaty", fields(env).get("treatyId"));
    }

    @Test
    public void aFilterThatDoesNotBelongToTheReportIsIgnored() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "LOSS_RATIO", "status", "FNOL", "days", Integer.valueOf(0)));
        assertTrue(map(data.get("filters")).isEmpty());
    }

    // ------------------------------------------------------------------ policy reports

    @Test
    public void policyListShowsEveryPolicyInNumberOrder() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "POLICY_LIST"));
        assertEquals("Policy list", data.get("title"));
        assertEquals("2026-06-01 09:00:00", data.get("generatedAt"));
        assertEquals(Arrays.asList((Object) "Policy no", "Customer", "Type", "Status", "Effective", "Expires", "Agent",
                "Total premium"), data.get("headers"));
        assertEquals(5, rowCount(data));
        assertEquals(5, ((Number) data.get("rowCount")).intValue());
        assertEquals(Boolean.FALSE, data.get("truncated"));
        assertRow(row(data, 0), "P-100", "Smith, Jane", "HO3", "ACTIVE", "2025-07-01", "2026-07-01", "AG1", "1200.00");
        assertRow(row(data, 1), "P-101", "Jones, Tom", "HO5", "ACTIVE", "2025-12-01", "2026-12-01", "AG2", "2000.50");
        assertRow(row(data, 4), "P-104", "Smith, Jane", "HO3", "ACTIVE", "2025-06-01", "2026-06-01", "AG2", "800.00");
        assertTrue(map(data.get("filters")).isEmpty());
    }

    @Test
    public void policyListFiltersByStatusDatesAndAgent() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "POLICY_LIST", "status", "ACTIVE"));
        assertEquals(3, rowCount(data));
        assertEquals("ACTIVE", map(data.get("filters")).get("status"));

        // the dates filter the effective date and both ends are inclusive
        data = ok(run("adam", "POLICY_LIST", "fromDate", "2025-07-01", "toDate", "2025-12-01"));
        assertEquals(2, rowCount(data));
        assertEquals("P-100", row(data, 0).get(0));
        assertEquals("P-101", row(data, 1).get(0));
        assertEquals("2025-07-01", map(data.get("filters")).get("fromDate"));
        assertEquals("2025-12-01", map(data.get("filters")).get("toDate"));
        assertEquals(1, rowCount(ok(run("adam", "POLICY_LIST", "fromDate", "2025-12-01", "toDate", "2025-12-01"))));
        assertEquals(0, rowCount(ok(run("adam", "POLICY_LIST", "fromDate", "2025-12-02", "toDate", "2026-06-14"))));

        data = ok(run("adam", "POLICY_LIST", "agentId", Integer.valueOf(ag2)));
        assertEquals(2, rowCount(data));
        assertEquals("P-101", row(data, 0).get(0));
        assertEquals("P-104", row(data, 1).get(0));
        assertEquals(String.valueOf(ag2), map(data.get("filters")).get("agentId"));

        data = ok(run("adam", "POLICY_LIST", "agentId", Integer.valueOf(ag2), "status", "ACTIVE", "fromDate",
                "2025-08-01"));
        assertEquals(1, rowCount(data));
        assertEquals("P-101", row(data, 0).get(0));
    }

    @Test
    public void policyRenewalsListsActivePoliciesInTheWindowEarliestFirst() throws Exception {
        seedPolicies();
        Fixtures.exec(t, "UPDATE POLICY SET RENEWAL_STATUS = 'OFFERED' WHERE POLICY_NO = 'P-100'");
        Map<String, Object> data = ok(run("adam", "POLICY_RENEWALS"));
        assertEquals("Policies due for renewal", data.get("title"));
        assertEquals(2, rowCount(data));
        assertRow(row(data, 0), "P-104", "Smith, Jane", "HO3", "2026-06-01", Integer.valueOf(0), "", "AG2", "800.00");
        assertRow(row(data, 1), "P-100", "Smith, Jane", "HO3", "2026-07-01", Integer.valueOf(30), "OFFERED", "AG1",
                "1200.00");
        assertEquals("60", map(data.get("filters")).get("days"));
    }

    @Test
    public void policyRenewalsWindowIsInclusiveAndConfigurable() throws Exception {
        seedPolicies();
        // P-101 expires 183 days from today
        assertEquals(2, rowCount(ok(run("adam", "POLICY_RENEWALS", "days", Integer.valueOf(182)))));
        Map<String, Object> data = ok(run("adam", "POLICY_RENEWALS", "days", Integer.valueOf(183)));
        assertEquals(3, rowCount(data));
        assertRow(row(data, 2), "P-101", "Jones, Tom", "HO5", "2026-12-01", Integer.valueOf(183), "", "AG2", "2000.50");
        // the default comes from RENEWAL_LEAD_DAYS
        exec(t, "UPDATE APP_CONFIG SET CONFIG_VALUE = '10' WHERE CONFIG_KEY = 'RENEWAL_LEAD_DAYS'");
        data = ok(run("adam", "POLICY_RENEWALS"));
        assertEquals(1, rowCount(data));
        assertEquals("P-104", row(data, 0).get(0));
        assertEquals("10", map(data.get("filters")).get("days"));
        // a policy that already expired yesterday is not listed
        exec(t, "UPDATE POLICY SET EXPIRATION_DATE = ? WHERE POLICY_NO = 'P-104'", Dates.parse("2026-05-31"));
        assertEquals(0, rowCount(ok(run("adam", "POLICY_RENEWALS"))));
    }

    // ------------------------------------------------------------------ claims reports

    @Test
    public void claimsListShowsMoneyAsScaleTwoText() throws Exception {
        seedPolicies();
        seedClaims();
        Map<String, Object> data = ok(run("adam", "CLAIMS_LIST"));
        assertEquals("Claims list", data.get("title"));
        assertEquals(5, rowCount(data));
        assertRow(row(data, 0), "CL-1", "P-100", "2026-05-01", "2026-05-10", "WATER", "FNOL", "", "5000.00", "5000.00",
                "0.00");
        assertRow(row(data, 2), "CL-3", "P-101", "2025-12-01", "2025-12-02", "WATER", "INVESTIGATING", "carol",
                "5000.00", "10000.00", "12000.00");
        assertTrue(row(data, 2).get(9) instanceof String);
    }

    @Test
    public void claimsListFiltersByStatusAssigneeAndLossDate() throws Exception {
        seedPolicies();
        seedClaims();
        Map<String, Object> data = ok(run("adam", "CLAIMS_LIST", "status", "CLOSED"));
        assertEquals(1, rowCount(data));
        assertEquals("CL-4", row(data, 0).get(0));
        data = ok(run("adam", "CLAIMS_LIST", "assignedTo", "carol"));
        assertEquals(2, rowCount(data));
        assertEquals("carol", map(data.get("filters")).get("assignedTo"));
        data = ok(run("adam", "CLAIMS_LIST", "fromDate", "2026-02-01", "toDate", "2026-03-01"));
        assertEquals(2, rowCount(data));
        assertEquals("CL-2", row(data, 0).get(0));
        assertEquals("CL-4", row(data, 1).get(0));
        assertEquals(0, rowCount(ok(run("adam", "CLAIMS_LIST", "assignedTo", "nobody"))));
        assertEquals(0, rowCount(ok(run("adam", "CLAIMS_LIST", "assignedTo", "x' OR '1'='1"))));
        assertEquals(1, rowCount(ok(run("adam", "CLAIMS_LIST", "status", "SETTLED"))));
    }

    @Test
    public void claimsAgingBucketsOpenClaimsByDaysSinceReported() throws Exception {
        seedPolicies();
        seedClaims();
        Map<String, Object> data = ok(run("adam", "CLAIMS_AGING"));
        assertEquals("Open claims aging", data.get("title"));
        assertEquals(Arrays.asList((Object) "Age in days", "Claims", "Reserve", "Paid", "Outstanding reserve"),
                data.get("headers"));
        assertEquals(4, rowCount(data));
        assertRow(row(data, 0), "0-30", Integer.valueOf(1), "5000.00", "0.00", "5000.00");
        assertRow(row(data, 1), "31-60", Integer.valueOf(0), "0.00", "0.00", "0.00");
        assertRow(row(data, 2), "61-90", Integer.valueOf(1), "8000.00", "3000.00", "5000.00");
        // paid is more than reserved, so nothing is outstanding (never negative)
        assertRow(row(data, 3), "90+", Integer.valueOf(1), "10000.00", "12000.00", "0.00");
    }

    @Test
    public void claimsAgingBucketEdgesAndTheClockDecideTheBucket() throws Exception {
        seedPolicies();
        String[] reported = { "2026-06-01", "2026-05-02", "2026-05-01", "2026-04-02", "2026-04-01", "2026-03-03",
            "2026-03-02" };
        for (int i = 0; i < reported.length; i++) {
            Fixtures.claim(t, "CB-" + i, p100, reported[i], reported[i], "FNOL", null, "100.00", "0.00");
        }
        Fixtures.claim(t, "CB-closed", p100, "2026-06-01", "2026-06-01", "CLOSED", null, "100.00", "0.00");
        Fixtures.claim(t, "CB-denied", p100, "2026-06-01", "2026-06-01", "DENIED", null, "100.00", "0.00");
        Map<String, Object> data = ok(run("adam", "CLAIMS_AGING"));
        assertRow(row(data, 0), "0-30", Integer.valueOf(2), "200.00", "0.00", "200.00");
        assertRow(row(data, 1), "31-60", Integer.valueOf(2), "200.00", "0.00", "200.00");
        assertRow(row(data, 2), "61-90", Integer.valueOf(2), "200.00", "0.00", "200.00");
        assertRow(row(data, 3), "90+", Integer.valueOf(1), "100.00", "0.00", "100.00");

        t.clock.advanceMinutes(24 * 60);
        data = ok(run("adam", "CLAIMS_AGING"));
        assertRow(row(data, 0), "0-30", Integer.valueOf(1), "100.00", "0.00", "100.00");
        assertRow(row(data, 1), "31-60", Integer.valueOf(2), "200.00", "0.00", "200.00");
        assertRow(row(data, 2), "61-90", Integer.valueOf(2), "200.00", "0.00", "200.00");
        assertRow(row(data, 3), "90+", Integer.valueOf(2), "200.00", "0.00", "200.00");
        assertEquals("2026-06-02 09:00:00", data.get("generatedAt"));
    }

    // ------------------------------------------------------------------ loss ratio, billing, commission, production

    @Test
    public void lossRatioByPolicyTypeUsesPaidPlusOutstandingOverPremium() throws Exception {
        seedPolicies();
        seedClaims();
        Map<String, Object> data = ok(run("adam", "LOSS_RATIO"));
        assertEquals("Loss ratio by policy type", data.get("title"));
        assertEquals(Arrays.asList((Object) "Policy type", "Policies", "Earned premium", "Claims", "Paid",
                "Outstanding reserve", "Incurred", "Loss ratio %"), data.get("headers"));
        assertEquals(3, rowCount(data));
        // HO3: the quote P-102 is not counted. Premium 1200 + 800; paid 3000; outstanding 5000 + 5000.
        assertRow(row(data, 0), "HO3", Integer.valueOf(2), "2000.00", Integer.valueOf(2), "3000.00", "10000.00",
                "13000.00", "650.00");
        // HO5: 14000 / 2000.50 = 699.825... rounds half up to 699.83
        assertRow(row(data, 1), "HO5", Integer.valueOf(1), "2000.50", Integer.valueOf(2), "14000.00", "0.00",
                "14000.00", "699.83");
        assertRow(row(data, 2), "HO6", Integer.valueOf(1), "500.00", Integer.valueOf(1), "1000.00", "0.00", "1000.00",
                "200.00");
    }

    @Test
    public void lossRatioShowsATypeWithPremiumAndNoClaimsAsZero() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "LOSS_RATIO"));
        assertEquals(3, rowCount(data));
        assertRow(row(data, 0), "HO3", Integer.valueOf(2), "2000.00", Integer.valueOf(0), "0.00", "0.00", "0.00", "0.00");
    }

    @Test
    public void billingAgingBucketsOpenAndPartialInvoicesByDaysPastDue() throws Exception {
        seedPolicies();
        seedInvoices();
        Map<String, Object> data = ok(run("adam", "BILLING_AGING"));
        assertEquals("Billing aging", data.get("title"));
        assertEquals(Arrays.asList((Object) "Days past due", "Invoices", "Amount outstanding"), data.get("headers"));
        assertEquals(5, rowCount(data));
        assertRow(row(data, 0), "Current", Integer.valueOf(2), "600.00");
        // 200.00 left on the partial invoice plus 525.00 (500.00 and a 25.00 late fee)
        assertRow(row(data, 1), "1-30", Integer.valueOf(2), "725.00");
        assertRow(row(data, 2), "31-60", Integer.valueOf(2), "600.00");
        assertRow(row(data, 3), "61-90", Integer.valueOf(2), "450.00");
        assertRow(row(data, 4), "90+", Integer.valueOf(1), "75.50");
        // paid and void invoices never appear
        long total = 0;
        for (int i = 0; i < 5; i++) {
            total += ((Number) row(data, i).get(1)).longValue();
        }
        assertEquals(9L, total);
    }

    @Test
    public void billingAgingMovesWithTheClock() throws Exception {
        seedPolicies();
        seedInvoices();
        t.clock.advanceMinutes(24 * 60);
        Map<String, Object> data = ok(run("adam", "BILLING_AGING"));
        assertRow(row(data, 0), "Current", Integer.valueOf(1), "300.00");
        assertRow(row(data, 1), "1-30", Integer.valueOf(2), "500.00");
        assertRow(row(data, 2), "31-60", Integer.valueOf(2), "1025.00");
        assertRow(row(data, 3), "61-90", Integer.valueOf(2), "500.00");
        assertRow(row(data, 4), "90+", Integer.valueOf(2), "125.50");
    }

    @Test
    public void commissionByAgentTotalsPerAgentAndHonoursTheDateRange() throws Exception {
        seedPolicies();
        seedCommissions();
        Map<String, Object> data = ok(run("adam", "COMMISSION_BY_AGENT"));
        assertEquals("Commission by agent", data.get("title"));
        assertEquals(2, rowCount(data));
        // a chargeback reduces the total: 144.00 + 80.00 - 24.00
        assertRow(row(data, 0), "AG1", "Agent One", Integer.valueOf(3), "2400.00", "200.00");
        assertRow(row(data, 1), "AG2", "Agent Two", Integer.valueOf(1), "2000.50", "260.07");

        data = ok(run("adam", "COMMISSION_BY_AGENT", "fromDate", "2026-05-01", "toDate", "2026-05-20"));
        assertEquals(2, rowCount(data));
        assertRow(row(data, 0), "AG1", "Agent One", Integer.valueOf(2), "2200.00", "224.00");
        data = ok(run("adam", "COMMISSION_BY_AGENT", "fromDate", "2026-05-01", "toDate", "2026-05-19"));
        assertRow(row(data, 0), "AG1", "Agent One", Integer.valueOf(1), "1200.00", "144.00");
        data = ok(run("adam", "COMMISSION_BY_AGENT", "fromDate", "2026-05-16", "toDate", "2026-05-31"));
        assertEquals(1, rowCount(data));
        assertRow(row(data, 0), "AG1", "Agent One", Integer.valueOf(1), "1000.00", "80.00");
        assertEquals(0, rowCount(ok(run("adam", "COMMISSION_BY_AGENT", "fromDate", "2026-06-01"))));
    }

    @Test
    public void productionByAgentCountsBoundPoliciesOnly() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "PRODUCTION_BY_AGENT"));
        assertEquals(Arrays.asList((Object) "Agent", "Agent name", "Policies", "Written premium"), data.get("headers"));
        assertEquals(2, rowCount(data));
        // AG1: P-100 and the cancelled P-103; the quote P-102 is not production
        assertRow(row(data, 0), "AG1", "Agent One", Integer.valueOf(2), "1700.00");
        assertRow(row(data, 1), "AG2", "Agent Two", Integer.valueOf(2), "2800.50");
    }

    // ------------------------------------------------------------------ reinsurance bordereaux

    @Test
    public void bordereauxListsPremiumCessionsAndOnlyTheLatestLossPosition() throws Exception {
        seedPolicies();
        seedClaims();
        seedCessions();
        Map<String, Object> data = ok(run("adam", "BORDEREAUX"));
        assertEquals("Reinsurance bordereaux", data.get("title"));
        assertEquals(5, rowCount(data));
        assertRow(row(data, 0), "TR-QS-01", "P-100", "", "PREMIUM", "1200.00", "360.00", "2026-05-01 10:00:00");
        assertRow(row(data, 1), "TR-QS-01", "P-101", "", "PREMIUM", "2000.50", "600.15", "2026-05-01 10:00:00");
        assertRow(row(data, 2), "TR-QS-01", "P-100", "CL-1", "LOSS", "5000.00", "1500.00", "2026-05-02 10:00:00");
        // the earlier 3000.00 snapshot of CL-2 is superseded
        assertRow(row(data, 3), "TR-QS-01", "P-100", "CL-2", "LOSS", "8000.00", "2400.00", "2026-05-02 10:00:00");
        assertRow(row(data, 4), "TR-SP-01", "P-101", "", "PREMIUM", "2000.50", "1000.25", "2026-05-01 10:00:00");
    }

    @Test
    public void bordereauxFiltersByTreaty() throws Exception {
        seedPolicies();
        seedClaims();
        seedCessions();
        Map<String, Object> data = ok(run("adam", "BORDEREAUX", "treatyId", Integer.valueOf(treaty("TR-SP-01"))));
        assertEquals(1, rowCount(data));
        assertEquals("TR-SP-01", row(data, 0).get(0));
        assertEquals(String.valueOf(treaty("TR-SP-01")), map(data.get("filters")).get("treatyId"));
        data = ok(run("adam", "BORDEREAUX", "treatyId", Integer.valueOf(treaty("TR-QS-01"))));
        assertEquals(4, rowCount(data));
        // a real treaty with no cessions is an empty report, not an error
        data = ok(run("adam", "BORDEREAUX", "treatyId", Integer.valueOf(treaty("TR-XL-01"))));
        assertEquals(0, rowCount(data));
        assertEquals(7, list(data.get("headers")).size());
    }

    // ------------------------------------------------------------------ job history and audit extract

    @Test
    public void jobHistoryIsNewestFirstAndFiltersByJob() throws Exception {
        Fixtures.jobRun(t, "RENEWAL", "2026-05-01", "SUCCESS");
        Fixtures.jobRun(t, "PAYMENT", "2026-05-02", "SUCCESS");
        Fixtures.jobRun(t, "RENEWAL", "2026-05-03", "PARTIAL");
        Map<String, Object> data = ok(run("adam", "JOB_HISTORY"));
        assertEquals("Job run history", data.get("title"));
        assertEquals(3, rowCount(data));
        assertEquals("RENEWAL", row(data, 0).get(1));
        assertEquals("2026-05-03 00:00:00", row(data, 0).get(2));
        assertEquals("PARTIAL", row(data, 0).get(4));
        assertEquals("PAYMENT", row(data, 1).get(1));
        assertEquals("SUCCESS", row(data, 2).get(4));
        assertEquals(10, list(row(data, 0)).size());
        assertEquals(list(data.get("headers")).size(), list(row(data, 0)).size());

        data = ok(run("audra", "JOB_HISTORY", "jobName", "RENEWAL"));
        assertEquals(2, rowCount(data));
        assertEquals("RENEWAL", map(data.get("filters")).get("jobName"));
        assertEquals(0, rowCount(ok(run("adam", "JOB_HISTORY", "jobName", "NO_SUCH_JOB"))));
        assertEquals(0, rowCount(ok(run("adam", "JOB_HISTORY", "jobName", "RENEWAL' OR '1'='1"))));
    }

    @Test
    public void auditExtractFiltersWholeDaysInclusiveAndAuditsItself() throws Exception {
        seedAudit("seedA", "a/earlier", "X", "1", "SUCCESS", at("2026-05-09", 23));
        seedAudit("seedA", "a/first", "X", "2", "SUCCESS", at("2026-05-10", 0));
        seedAudit("seedB", "a/last", "X", "3", "DENIED", at("2026-05-10", 23));
        seedAudit("seedA", "a/later", "X", "4", "FAILURE", at("2026-05-11", 0));
        Map<String, Object> data = ok(run("audra", "AUDIT_EXTRACT", "fromDate", "2026-05-10", "toDate", "2026-05-10"));
        assertEquals("Audit log extract", data.get("title"));
        assertEquals(2, rowCount(data));
        assertEquals(8, list(data.get("headers")).size());
        assertRow(row(data, 0), "2026-05-10 23:00:00", "seedB", "a/last", "X", "3", "DENIED", "seeded", "");
        assertRow(row(data, 1), "2026-05-10 00:00:00", "seedA", "a/first", "X", "2", "SUCCESS", "seeded", "");
        assertEquals(3, rowCount(ok(run("adam", "AUDIT_EXTRACT", "fromDate", "2026-05-10", "toDate", "2026-05-11"))));
        assertEquals(0, rowCount(ok(run("adam", "AUDIT_EXTRACT", "fromDate", "2001-01-01", "toDate", "2001-01-02"))));
        // reading the audit log is itself audited, with the number of rows returned
        assertEquals(3L, audits(t, "report/run", "SUCCESS"));
        assertEquals("AUDIT_EXTRACT", Fixtures.scalar(t, "SELECT ENTITY_ID FROM AUDIT_LOG WHERE ACTION_CODE = 'report/run' "
                + "ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
        assertEquals("rows=2", Fixtures.scalar(t, "SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'report/run' "
                + "ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
    }

    @Test
    public void jobHistoryAndAuditExtractNeedTheirOwnPermission() throws Exception {
        Fixtures.jobRun(t, "RENEWAL", "2026-05-01", "SUCCESS");
        // the report permission alone is not enough
        Map<String, Object> env = run("alice", "JOB_HISTORY");
        assertEquals("E_DENIED", code(env));
        assertEquals(Integer.valueOf(403), env.get("httpStatus"));
        assertFalse(env.containsKey("data"));
        assertEquals("E_DENIED", code(run("alice", "AUDIT_EXTRACT")));
        assertEquals("E_DENIED", code(run("bob", "JOB_HISTORY")));
        assertEquals("E_DENIED", code(csv("alice", "JOB_HISTORY")));
        assertEquals("E_DENIED", code(csv("alice", "AUDIT_EXTRACT")));
        assertEquals(3L, audits(t, "report/run", "DENIED"));
        assertEquals(2L, audits(t, "report/csv", "DENIED"));
        assertEquals("JOB_HISTORY", Fixtures.scalar(t, "SELECT ENTITY_ID FROM AUDIT_LOG WHERE ACTION_CODE = 'report/run' "
                + "AND OUTCOME = 'DENIED' ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
        assertEquals("REPORT", Fixtures.scalar(t, "SELECT ENTITY_TYPE FROM AUDIT_LOG WHERE ACTION_CODE = 'report/run' "
                + "AND OUTCOME = 'DENIED' ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
        // the two extra permissions are independent of each other
        exec(t, "DELETE FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AUDITOR' AND PERM_CODE = 'AUDIT_VIEW'");
        assertEquals("OK", code(run("audra", "JOB_HISTORY")));
        assertEquals("E_DENIED", code(run("audra", "AUDIT_EXTRACT")));
        List<String> auditorCodes = codes(ok(as(t, "audra", "report", "catalog")));
        assertEquals(10, auditorCodes.size());
        assertTrue(auditorCodes.contains("JOB_HISTORY"));
        assertFalse(auditorCodes.contains("AUDIT_EXTRACT"));
    }

    // ------------------------------------------------------------------ empty state

    @Test
    public void everyReportWithNoDataReturnsItsHeadersAndNoRows() throws Exception {
        String[] reports = { "POLICY_LIST", "POLICY_RENEWALS", "CLAIMS_LIST", "CLAIMS_AGING", "LOSS_RATIO",
            "BILLING_AGING", "COMMISSION_BY_AGENT", "PRODUCTION_BY_AGENT", "BORDEREAUX", "JOB_HISTORY" };
        for (int i = 0; i < reports.length; i++) {
            Map<String, Object> data = ok(run("adam", reports[i]));
            assertEquals(reports[i], 0, rowCount(data));
            assertEquals(reports[i], 0, ((Number) data.get("rowCount")).intValue());
            assertEquals(reports[i], Boolean.FALSE, data.get("truncated"));
            assertFalse(reports[i], list(data.get("headers")).isEmpty());
            assertNotNull(reports[i], data.get("title"));
            assertEquals(reports[i], "2026-06-01 09:00:00", data.get("generatedAt"));
        }
        Map<String, Object> data = ok(run("adam", "AUDIT_EXTRACT", "fromDate", "2001-01-01", "toDate", "2001-01-02"));
        assertEquals(0, rowCount(data));
        assertEquals(8, list(data.get("headers")).size());
    }

    @Test
    public void aFilterThatMatchesNothingIsAnEmptyReportNotAnError() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "POLICY_LIST", "status", "EXPIRED"));
        assertEquals(0, rowCount(data));
        assertEquals(8, list(data.get("headers")).size());
        assertEquals("EXPIRED", map(data.get("filters")).get("status"));
    }

    @Test
    public void everyReportKeepsItsRowsTheSameWidthAsItsHeaders() throws Exception {
        seedEverything();
        String[] reports = { "POLICY_LIST", "POLICY_RENEWALS", "CLAIMS_LIST", "CLAIMS_AGING", "LOSS_RATIO",
            "BILLING_AGING", "COMMISSION_BY_AGENT", "PRODUCTION_BY_AGENT", "BORDEREAUX", "JOB_HISTORY", "AUDIT_EXTRACT" };
        for (int i = 0; i < reports.length; i++) {
            Map<String, Object> data = ok(run("adam", reports[i]));
            int width = list(data.get("headers")).size();
            assertTrue(reports[i], rowCount(data) > 0);
            for (int r = 0; r < rowCount(data); r++) {
                assertEquals(reports[i] + " row " + r, width, row(data, r).size());
                for (int c = 0; c < width; c++) {
                    Object cell = row(data, r).get(c);
                    assertTrue(reports[i] + " cell " + r + "/" + c, cell instanceof String || cell instanceof Number);
                    assertFalse(reports[i] + " cell " + r + "/" + c, cell instanceof Double);
                }
            }
            Map<String, Object> exported = ok(csv("adam", reports[i]));
            int exportedRows = ((Number) exported.get("rowCount")).intValue();
            if (!"AUDIT_EXTRACT".equals(reports[i])) {
                // the audit log grows with every call, so only its own line count can be compared
                assertEquals(reports[i], rowCount(data), exportedRows);
            }
            String text = (String) exported.get("csv");
            assertTrue(reports[i], text.endsWith("\r\n"));
            assertEquals(reports[i], exportedRows + 1, text.split("\r\n").length);
        }
    }

    // ------------------------------------------------------------------ CSV export

    @Test
    public void csvOfAnEmptyReportHasOnlyTheHeaderLine() throws Exception {
        Map<String, Object> data = ok(csv("adam", "POLICY_LIST"));
        assertEquals("Policy no,Customer,Type,Status,Effective,Expires,Agent,Total premium\r\n", data.get("csv"));
        assertEquals("POLICY_LIST-20260601.csv", data.get("fileName"));
        assertEquals(0, ((Number) data.get("rowCount")).intValue());
        assertEquals("2026-06-01 09:00:00", data.get("generatedAt"));
        assertEquals(Boolean.FALSE, data.get("truncated"));
    }

    @Test
    public void csvQuotesTheCustomerNamesWithCommas() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(csv("adam", "POLICY_LIST", "status", "ACTIVE"));
        assertEquals("Policy no,Customer,Type,Status,Effective,Expires,Agent,Total premium\r\n"
                + "P-100,\"Smith, Jane\",HO3,ACTIVE,2025-07-01,2026-07-01,AG1,1200.00\r\n"
                + "P-101,\"Jones, Tom\",HO5,ACTIVE,2025-12-01,2026-12-01,AG2,2000.50\r\n"
                + "P-104,\"Smith, Jane\",HO3,ACTIVE,2025-06-01,2026-06-01,AG2,800.00\r\n", data.get("csv"));
        assertEquals(3, ((Number) data.get("rowCount")).intValue());
        assertEquals("2026-06-01 09:00:00", data.get("generatedAt"));
    }

    @Test
    public void csvEscapesQuotesNewlinesLeadingSpacesAndFormulaCharacters() throws Exception {
        ag1 = Fixtures.agent(t, "AG1", "Agent One", "ACTIVE");
        int ag3 = Fixtures.agent(t, "AG3", "-HYPERLINK", "ACTIVE");
        String[][] names = { { "Pat", "O\"Brien" }, { "Ann", "Line\nBreak" }, { "Jane", "=SUM(1,2)" },
            { "Joe", "@home" }, { "Al", " Pad" } };
        for (int i = 0; i < names.length; i++) {
            int customer = Fixtures.customer(t, "CE-" + i, names[i][0], names[i][1], "ACTIVE");
            int property = Fixtures.property(t, customer);
            Fixtures.policy(t, "P-20" + i, customer, property, ag1, "HO3", "ACTIVE", "2026-01-01", "2027-01-01", "100.00");
        }
        int customer = Fixtures.customer(t, "CE-9", "Zed", "Plain", "ACTIVE");
        Fixtures.policy(t, "P-205", customer, Fixtures.property(t, customer), ag3, "HO3", "ACTIVE", "2026-01-01",
                "2027-01-01", "100.00");

        Map<String, Object> data = ok(csv("adam", "POLICY_LIST"));
        String expected = "Policy no,Customer,Type,Status,Effective,Expires,Agent,Total premium\r\n"
                + "P-200,\"O\"\"Brien, Pat\",HO3,ACTIVE,2026-01-01,2027-01-01,AG1,100.00\r\n"
                + "P-201,\"Line\nBreak, Ann\",HO3,ACTIVE,2026-01-01,2027-01-01,AG1,100.00\r\n"
                + "P-202,\"'=SUM(1,2), Jane\",HO3,ACTIVE,2026-01-01,2027-01-01,AG1,100.00\r\n"
                + "P-203,\"'@home, Joe\",HO3,ACTIVE,2026-01-01,2027-01-01,AG1,100.00\r\n"
                + "P-204,\" Pad, Al\",HO3,ACTIVE,2026-01-01,2027-01-01,AG1,100.00\r\n"
                + "P-205,\"Plain, Zed\",HO3,ACTIVE,2026-01-01,2027-01-01,AG3,100.00\r\n";
        assertEquals(expected, data.get("csv"));

        // the on-screen report keeps the raw text; only the file neutralises formulas
        Map<String, Object> screen = ok(run("adam", "POLICY_LIST"));
        assertEquals("=SUM(1,2), Jane", row(screen, 2).get(1));
        assertEquals("O\"Brien, Pat", row(screen, 0).get(1));
        assertEquals("Line\nBreak, Ann", row(screen, 1).get(1));

        // a formula character at the start of any column is neutralised, here the agent name
        data = ok(csv("adam", "PRODUCTION_BY_AGENT"));
        assertEquals("Agent,Agent name,Policies,Written premium\r\n"
                + "AG1,Agent One,5,500.00\r\n"
                + "AG3,'-HYPERLINK,1,100.00\r\n", data.get("csv"));
    }

    @Test
    public void csvIsTruncatedAtTheConfiguredLimitAndSaysSo() throws Exception {
        seedPolicies();
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "report");
        Map<String, Object> data = TestEnv.dataOf(small.call("report", "csv", Fixtures.body("code", "POLICY_LIST"),
                small.token("adam")));
        assertEquals(2, ((Number) data.get("rowCount")).intValue());
        assertEquals(Boolean.TRUE, data.get("truncated"));
        assertEquals(3, ((String) data.get("csv")).split("\r\n").length);
        assertTrue(((String) Fixtures.scalar(t, "SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'report/csv'"))
                .contains("truncated"));
    }

    @Test
    public void csvWritesAnAuditRowForEachExport() throws Exception {
        seedPolicies();
        ok(csv("adam", "POLICY_LIST"));
        ok(csv("alice", "PRODUCTION_BY_AGENT"));
        assertEquals(2L, audits(t, "report/csv", "SUCCESS"));
        assertEquals("adam", Fixtures.scalar(t, "SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'report/csv' "
                + "ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
        assertEquals("POLICY_LIST", Fixtures.scalar(t, "SELECT ENTITY_ID FROM AUDIT_LOG WHERE ACTION_CODE = 'report/csv' "
                + "ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
        assertEquals("REPORT", Fixtures.scalar(t, "SELECT ENTITY_TYPE FROM AUDIT_LOG WHERE ACTION_CODE = 'report/csv' "
                + "ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
        assertEquals("rows=5", Fixtures.scalar(t, "SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'report/csv' "
                + "ORDER BY AUDIT_ID FETCH FIRST ROW ONLY"));
    }

    @Test
    public void aFailedExportLeavesNoSuccessAuditRow() throws Exception {
        seedPolicies();
        t.env.injectFailure("report.csv");
        Map<String, Object> env = csv("adam", "POLICY_LIST");
        assertEquals("E_INTERNAL", code(env));
        assertEquals(Integer.valueOf(500), env.get("httpStatus"));
        assertFalse(env.containsKey("data"));
        assertEquals(0L, audits(t, "report/csv", "SUCCESS"));
        assertEquals(1L, audits(t, "report/csv", "FAILURE"));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'report/csv'"));
        t.env.clearFailures();
        ok(csv("adam", "POLICY_LIST"));
        assertEquals(1L, audits(t, "report/csv", "SUCCESS"));
    }

    @Test
    public void ordinaryRunsAreReadOnlyAndWriteNoAuditRow() throws Exception {
        seedEverything();
        long before = count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE LIKE 'report/%'");
        ok(run("adam", "POLICY_LIST"));
        ok(run("adam", "LOSS_RATIO"));
        ok(run("adam", "JOB_HISTORY"));
        ok(as(t, "adam", "report", "catalog"));
        assertEquals(before, count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE LIKE 'report/%'"));
    }

    // ------------------------------------------------------------------ bounds

    @Test
    public void rowReportsAreBoundedByTheConfiguredLimit() throws Exception {
        seedPolicies();
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "report");
        String token = small.token("adam");
        Map<String, Object> data = TestEnv.dataOf(small.call("report", "run", Fixtures.body("code", "POLICY_LIST"), token));
        assertEquals(2, rowCount(data));
        assertEquals(2, ((Number) data.get("rowCount")).intValue());
        assertEquals(Boolean.TRUE, data.get("truncated"));
        assertEquals("P-100", row(data, 0).get(0));
        // exactly at the limit is not truncated
        data = TestEnv.dataOf(small.call("report", "run", Fixtures.body("code", "POLICY_LIST", "agentId",
                Integer.valueOf(ag2)), token));
        assertEquals(2, rowCount(data));
        assertEquals(Boolean.FALSE, data.get("truncated"));
    }

    @Test
    public void aRequestedLimitCannotExceedTheConfiguredOne() throws Exception {
        seedPolicies();
        Map<String, Object> data = ok(run("adam", "POLICY_LIST", "limit", Integer.valueOf(3)));
        assertEquals(3, rowCount(data));
        assertEquals(Boolean.TRUE, data.get("truncated"));
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "report");
        data = TestEnv.dataOf(small.call("report", "run", Fixtures.body("code", "POLICY_LIST", "limit",
                Integer.valueOf(1000)), small.token("adam")));
        assertEquals(2, rowCount(data));
        assertEquals(Boolean.TRUE, data.get("truncated"));
    }

    @Test
    public void summaryReportsAreNeverCut() throws Exception {
        seedPolicies();
        seedClaims();
        seedInvoices();
        Fixtures.Limited small = new Fixtures.Limited(t, 1, "auth", "report");
        String token = small.token("adam");
        String[][] expected = { { "LOSS_RATIO", "3" }, { "CLAIMS_AGING", "4" }, { "BILLING_AGING", "5" } };
        for (int i = 0; i < expected.length; i++) {
            Map<String, Object> data = TestEnv.dataOf(small.call("report", "run", Fixtures.body("code", expected[i][0]),
                    token));
            assertEquals(expected[i][0], Integer.parseInt(expected[i][1]), rowCount(data));
            assertEquals(expected[i][0], Boolean.FALSE, data.get("truncated"));
        }
    }

    // ------------------------------------------------------------------ CSV writer itself

    @Test
    public void csvWriterQuotesCommasQuotesAndNewlines() {
        assertEquals("plain", Csv.escape("plain"));
        assertEquals("", Csv.escape(null));
        assertEquals("\"a,b\"", Csv.escape("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", Csv.escape("say \"hi\""));
        assertEquals("\"two\nlines\"", Csv.escape("two\nlines"));
        assertEquals("\"two\r\nlines\"", Csv.escape("two\r\nlines"));
        assertEquals("\"a\rb\"", Csv.escape("a\rb"));
        assertEquals("\" padded\"", Csv.escape(" padded"));
        assertEquals("\"padded \"", Csv.escape("padded "));
        assertEquals("\"all,\"\"three\"\"\nat once\"", Csv.escape("all,\"three\"\nat once"));
        assertEquals("12.50", Csv.escape(new java.math.BigDecimal("12.50")));
    }

    @Test
    public void csvWriterNeutralisesFormulasButNotNumbers() {
        assertEquals("'=1+1", Csv.escape("=1+1"));
        assertEquals("'@SUM(A1)", Csv.escape("@SUM(A1)"));
        assertEquals("'+cmd", Csv.escape("+cmd"));
        assertEquals("'-cmd", Csv.escape("-cmd"));
        assertEquals("'\tcmd", Csv.escape("\tcmd"));
        assertEquals("\"'=a,b\"", Csv.escape("=a,b"));
        // a signed number is a number, not a formula
        assertEquals("-12.50", Csv.escape("-12.50"));
        assertEquals("+5", Csv.escape("+5"));
        assertEquals("-24.00", Csv.escape(new java.math.BigDecimal("-24.00")));
        // a formula character in the middle is harmless
        assertEquals("a=b", Csv.escape("a=b"));
    }

    @Test
    public void csvTableUsesCrLfAndWritesTheHeaderFirst() {
        List<List<Object>> rows = new ArrayList<List<Object>>();
        rows.add(Arrays.asList((Object) "a,b", "c", null));
        rows.add(Arrays.asList((Object) "x", "say \"hi\"", Long.valueOf(7)));
        assertEquals("H1,H2,H3\r\n\"a,b\",c,\r\nx,\"say \"\"hi\"\"\",7\r\n",
                Csv.table(Arrays.asList("H1", "H2", "H3"), rows));
        assertEquals("H1\r\n", Csv.table(Arrays.asList("H1"), new ArrayList<List<Object>>()));
    }
}
