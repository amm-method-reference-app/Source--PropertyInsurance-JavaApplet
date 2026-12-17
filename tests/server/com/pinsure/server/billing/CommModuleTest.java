package com.pinsure.server.billing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.policy.PolicyFixture;

/**
 * comm/statement, comm/schedule and comm/scheduleSave on a real Derby database: the statement range and its totals, a
 * chargeback as a negative row, validation messages, rate changes and their audit rows, and permissions. Every test has
 * its own database, so commission rows never leak between tests.
 */
public class CommModuleTest {
    private PolicyFixture f;

    @Before
    public void setUp() throws Exception {
        f = PolicyFixture.create("commmod");
        f.t.user("adj1", PolicyFixture.PW, false, "ADJUSTER");
        f.setDate(2026, 6, 1);
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    /** A new customer's policy of the given agent, bound directly on 2026-06-01 (one NEW commission row). */
    private int policyOf(int agentId) throws Exception {
        Map<String, Object> m = f.freshQuoteBody();
        m.put("agentId", n(agentId));
        int id = f.quote(m);
        f.bindDirect(id);
        return id;
    }

    private Map<String, Object> statement(String user, int agentId, String from, String to) {
        return f.call(user, "comm", "statement", "agentId", n(agentId), "fromDate", from, "toDate", to);
    }

    private Map<String, Object> okStatement(int agentId, String from, String to) {
        return f.ok("bill1", "comm", "statement", "agentId", n(agentId), "fromDate", from, "toDate", to);
    }

    private List<Object> rowsOf(Map<String, Object> data) {
        return PolicyFixture.list(data.get("rows"));
    }

    private Map<String, Object> save(String type, String txn, Object rate) {
        return f.call("bill1", "comm", "scheduleSave", "policyType", type, "txnType", txn, "ratePct", rate);
    }

    private String rateOf(String type, String txn) throws Exception {
        return ((BigDecimal) f.scalar("SELECT RATE_PCT FROM COMMISSION_SCHEDULE WHERE POLICY_TYPE = ? AND TXN_TYPE = ?", type,
                txn)).toPlainString();
    }

    private void assertDenied(String user, String module, String action, String permission, Object... kv) throws Exception {
        String label = module + "/" + action;
        long before = f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' AND "
                + "USERNAME = ? AND DETAIL = ?", label, user, "missing permission " + permission);
        Map<String, Object> env = f.call(user, module, action, kv);
        assertEquals(user + " " + label + ": " + env, "E_DENIED", PolicyFixture.code(env));
        assertEquals(before + 1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' "
                + "AND USERNAME = ? AND DETAIL = ?", label, user, "missing permission " + permission));
    }

    // ------------------------------------------------------------------ statement

    @Test
    public void theStatementListsTheAgentsCommissionWithTotals() throws Exception {
        int first = policyOf(f.agentId);
        int second = policyOf(f.agentId);
        Map<String, Object> data = okStatement(f.agentId, "2026-06-01", "2026-06-01");
        Map<String, Object> agent = PolicyFixture.map(data.get("agent"));
        assertEquals("AG1", agent.get("agentCode"));
        assertEquals("Test Agency One", agent.get("agentName"));
        List<Object> rows = rowsOf(data);
        assertEquals(2, rows.size());
        BigDecimal basisTotal = BigDecimal.ZERO;
        BigDecimal commTotal = BigDecimal.ZERO;
        int[] ids = { first, second };
        for (int i = 0; i < 2; i++) {
            Map<String, Object> r = PolicyFixture.map(rows.get(i));
            assertEquals(n(ids[i]), n(PolicyFixture.intOf(r.get("policyId"))));
            assertEquals(f.policyNo(ids[i]), r.get("policyNo"));
            assertEquals("HO3", r.get("policyType"));
            assertEquals("NEW", r.get("txnType"));
            String customer = (String) f.scalar("SELECT C.FIRST_NAME || ' ' || C.LAST_NAME FROM CUSTOMER C JOIN POLICY P ON "
                    + "P.CUSTOMER_ID = C.CUSTOMER_ID WHERE P.POLICY_ID = ?", n(ids[i]));
            assertEquals(customer, r.get("customerName"));
            BigDecimal base = (BigDecimal) f.scalar("SELECT BASE_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(ids[i]));
            BigDecimal comm = base.multiply(new BigDecimal("0.12")).setScale(2, java.math.RoundingMode.HALF_UP);
            PolicyFixture.assertMoney(base.toPlainString(), r.get("basisAmt"));
            PolicyFixture.assertMoney(comm.toPlainString(), r.get("commissionAmt"));
            basisTotal = basisTotal.add(base);
            commTotal = commTotal.add(comm);
        }
        PolicyFixture.assertMoney(basisTotal.toPlainString(), data.get("totalBasis"));
        PolicyFixture.assertMoney(commTotal.toPlainString(), data.get("totalCommission"));
        PolicyFixture.assertMoney("160.36", PolicyFixture.map(rows.get(0)).get("commissionAmt"));
    }

    @Test
    public void theRangeIncludesBothEndDaysAndNothingOutsideThem() throws Exception {
        policyOf(f.agentId);
        assertEquals(1, rowsOf(okStatement(f.agentId, "2026-06-01", "2026-06-01")).size());
        assertEquals(1, rowsOf(okStatement(f.agentId, "2026-05-01", "2026-06-30")).size());
        assertEquals("the day before", 0, rowsOf(okStatement(f.agentId, "2026-05-01", "2026-05-31")).size());
        assertEquals("the day after", 0, rowsOf(okStatement(f.agentId, "2026-06-02", "2026-06-30")).size());
        Map<String, Object> empty = okStatement(f.agentId, "2026-06-02", "2026-06-30");
        PolicyFixture.assertMoney("0.00", empty.get("totalBasis"));
        PolicyFixture.assertMoney("0.00", empty.get("totalCommission"));
    }

    @Test
    public void aRowIsFoundByTheMomentItWasWrittenNotJustTheStartOfTheDay() throws Exception {
        policyOf(f.agentId);
        f.exec("UPDATE COMMISSION_TXN SET CREATED_AT = ?", java.sql.Timestamp.valueOf("2026-06-01 23:59:59"));
        assertEquals(1, rowsOf(okStatement(f.agentId, "2026-06-01", "2026-06-01")).size());
        f.exec("UPDATE COMMISSION_TXN SET CREATED_AT = ?", java.sql.Timestamp.valueOf("2026-06-01 00:00:00"));
        assertEquals(1, rowsOf(okStatement(f.agentId, "2026-06-01", "2026-06-01")).size());
        assertEquals(0, rowsOf(okStatement(f.agentId, "2026-05-31", "2026-05-31")).size());
    }

    @Test
    public void eachAgentSeesOnlyItsOwnCommission() throws Exception {
        int agent2 = f.addAgent("AG2");
        policyOf(f.agentId);
        int other = policyOf(agent2);
        List<Object> rows = rowsOf(okStatement(agent2, "2026-06-01", "2026-06-01"));
        assertEquals(1, rows.size());
        assertEquals(f.policyNo(other), PolicyFixture.map(rows.get(0)).get("policyNo"));
        Map<String, Object> agent = PolicyFixture.map(okStatement(agent2, "2026-06-01", "2026-06-01").get("agent"));
        assertEquals("AG2", agent.get("agentCode"));
        int agent3 = f.addAgent("AG3");
        assertEquals(0, rowsOf(okStatement(agent3, "2026-06-01", "2026-06-01")).size());
    }

    @Test
    public void aCancellationShowsAsANegativeChargebackRowAndNetsTheTotals() throws Exception {
        int id = policyOf(f.agentId);
        f.ok("uw1", "policy", "cancel", "policyId", n(id), "effectiveDate", "2026-12-01", "reason", "Insured request");
        Map<String, Object> data = okStatement(f.agentId, "2026-06-01", "2026-06-01");
        List<Object> rows = rowsOf(data);
        assertEquals(2, rows.size());
        Map<String, Object> neu = PolicyFixture.map(rows.get(0));
        Map<String, Object> back = PolicyFixture.map(rows.get(1));
        assertEquals("NEW", neu.get("txnType"));
        assertEquals("CHARGEBACK", back.get("txnType"));
        assertEquals(f.policyNo(id), back.get("policyNo"));
        assertTrue(String.valueOf(back.get("commissionAmt")), String.valueOf(back.get("commissionAmt")).startsWith("-"));
        assertTrue(String.valueOf(back.get("basisAmt")), String.valueOf(back.get("basisAmt")).startsWith("-"));
        BigDecimal net = (BigDecimal) f.scalar("SELECT SUM(COMMISSION_AMT) FROM COMMISSION_TXN WHERE POLICY_ID = ?", n(id));
        BigDecimal basis = (BigDecimal) f.scalar("SELECT SUM(BASIS_AMT) FROM COMMISSION_TXN WHERE POLICY_ID = ?", n(id));
        PolicyFixture.assertMoney(net.toPlainString(), data.get("totalCommission"));
        PolicyFixture.assertMoney(basis.toPlainString(), data.get("totalBasis"));
        assertTrue("the chargeback is smaller than the commission", net.signum() > 0);
    }

    @Test
    public void aFlatCancellationNetsTheStatementToZero() throws Exception {
        int id = policyOf(f.agentId);
        f.ok("uw1", "policy", "cancel", "policyId", n(id), "effectiveDate", "2026-06-01", "reason", "Insured request");
        Map<String, Object> data = okStatement(f.agentId, "2026-06-01", "2026-06-01");
        assertEquals(2, rowsOf(data).size());
        PolicyFixture.assertMoney("0.00", data.get("totalCommission"));
        PolicyFixture.assertMoney("0.00", data.get("totalBasis"));
    }

    @Test
    public void theStatementValidatesItsFieldsAndNamesThem() throws Exception {
        Map<String, Object> fields = PolicyFixture.fieldsOf(f.call("bill1", "comm", "statement"));
        assertEquals("Required", fields.get("agentId"));
        assertEquals("Required", fields.get("fromDate"));
        assertEquals("Required", fields.get("toDate"));

        fields = PolicyFixture.fieldsOf(statement("bill1", f.agentId, "01/06/2026", "2026-13-40"));
        assertEquals("Date as yyyy-MM-dd expected", fields.get("fromDate"));
        assertEquals("Date as yyyy-MM-dd expected", fields.get("toDate"));

        fields = PolicyFixture.fieldsOf(f.call("bill1", "comm", "statement", "agentId", "abc", "fromDate", "2026-06-01",
                "toDate", "2026-06-02"));
        assertEquals("Whole number expected", fields.get("agentId"));

        fields = PolicyFixture.fieldsOf(statement("bill1", 0, "2026-06-01", "2026-06-02"));
        assertTrue(String.valueOf(fields), String.valueOf(fields.get("agentId")).startsWith("Must be between 1 and"));

        fields = PolicyFixture.fieldsOf(statement("bill1", f.agentId, "2026-06-02", "2026-06-01"));
        assertEquals("The end of the range cannot be before its start", fields.get("toDate"));
        assertEquals(1, fields.size());
    }

    @Test
    public void theRangeIsLimitedToTwoYears() throws Exception {
        Map<String, Object> ok = statement("bill1", f.agentId, "2024-06-01", "2026-06-02");
        assertEquals("731 days is the longest range: " + ok, "OK", PolicyFixture.code(ok));
        Map<String, Object> fields = PolicyFixture.fieldsOf(statement("bill1", f.agentId, "2024-06-01", "2026-06-03"));
        assertEquals("The range cannot be longer than two years", fields.get("toDate"));
    }

    @Test
    public void anUnknownAgentIsNotFound() throws Exception {
        Map<String, Object> env = statement("bill1", 987654, "2026-06-01", "2026-06-02");
        assertEquals(String.valueOf(env), "E_NOT_FOUND", PolicyFixture.code(env));
    }

    // ------------------------------------------------------------------ schedule

    @Test
    public void theScheduleListsEveryTypeAndTransactionInOrder() throws Exception {
        List<Object> rows = rowsOf(f.ok("agent1", "comm", "schedule"));
        assertEquals(8, rows.size());
        String[] expected = { "DP3/NEW", "DP3/RENEWAL", "HO3/NEW", "HO3/RENEWAL", "HO5/NEW", "HO5/RENEWAL", "HO6/NEW",
                "HO6/RENEWAL" };
        for (int i = 0; i < expected.length; i++) {
            Map<String, Object> r = PolicyFixture.map(rows.get(i));
            assertEquals(expected[i], r.get("policyType") + "/" + r.get("txnType"));
        }
        Map<String, Object> ho3 = PolicyFixture.map(rows.get(2));
        assertEquals("0.12", new BigDecimal(String.valueOf(ho3.get("ratePct"))).stripTrailingZeros().toPlainString());
    }

    @Test
    public void aSavedRateChangesTheNextCommissionButNotThePastOnes() throws Exception {
        int before = policyOf(f.agentId);
        Map<String, Object> env = save("HO3", "NEW", "0.2");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        Map<String, Object> row = PolicyFixture.data(env);
        assertEquals("HO3", row.get("policyType"));
        assertEquals("NEW", row.get("txnType"));
        assertEquals("0.2000", rateOf("HO3", "NEW"));
        int after = policyOf(f.agentId);
        BigDecimal baseBefore = (BigDecimal) f.scalar("SELECT BASE_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(before));
        BigDecimal baseAfter = (BigDecimal) f.scalar("SELECT BASE_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(after));
        PolicyFixture.assertMoney(baseBefore.multiply(new BigDecimal("0.12")).setScale(2, java.math.RoundingMode.HALF_UP)
                .toPlainString(), f.scalar("SELECT COMMISSION_AMT FROM COMMISSION_TXN WHERE POLICY_ID = ?", n(before)));
        PolicyFixture.assertMoney(baseAfter.multiply(new BigDecimal("0.2")).setScale(2, java.math.RoundingMode.HALF_UP)
                .toPlainString(), f.scalar("SELECT COMMISSION_AMT FROM COMMISSION_TXN WHERE POLICY_ID = ?", n(after)));
    }

    @Test
    public void aSavedRateIsAuditedWithTheOldAndNewValue() throws Exception {
        save("HO5", "RENEWAL", "0.1");
        Map<String, Object> audit = f.row("SELECT * FROM AUDIT_LOG WHERE ACTION_CODE = 'comm/scheduleSave' AND OUTCOME = "
                + "'SUCCESS'");
        assertEquals("COMM_SCHEDULE", audit.get("entityType"));
        assertEquals("HO5/RENEWAL", audit.get("entityId"));
        assertEquals("bill1", audit.get("username"));
        assertEquals("rate 0.0900 to 0.1000", audit.get("detail"));
        save("HO5", "RENEWAL", "0.1000");
        assertEquals("rate 0.1000 to 0.1000", f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'comm/scheduleSave' "
                + "ORDER BY AUDIT_ID DESC FETCH FIRST ROW ONLY"));
        assertEquals(2, f.auditCount("comm/scheduleSave", "SUCCESS"));
    }

    @Test
    public void aMissingScheduleRowIsCreatedAndAudited() throws Exception {
        f.exec("DELETE FROM COMMISSION_SCHEDULE WHERE POLICY_TYPE = 'DP3' AND TXN_TYPE = 'RENEWAL'");
        assertEquals(7, rowsOf(f.ok("bill1", "comm", "schedule")).size());
        Map<String, Object> env = save("DP3", "RENEWAL", "0.075");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        assertEquals("0.0750", rateOf("DP3", "RENEWAL"));
        assertEquals(8, rowsOf(f.ok("bill1", "comm", "schedule")).size());
        assertEquals("new rate 0.0750", f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'comm/scheduleSave'"));
    }

    @Test
    public void theLimitsOfARateAreAcceptedAndTheNextValueOutsideIsRefused() throws Exception {
        assertEquals("OK", PolicyFixture.code(save("HO6", "NEW", "0")));
        assertEquals("0.0000", rateOf("HO6", "NEW"));
        assertEquals("OK", PolicyFixture.code(save("HO6", "NEW", "0.5")));
        assertEquals("0.5000", rateOf("HO6", "NEW"));
        assertEquals("OK", PolicyFixture.code(save("HO6", "NEW", "0.1234")));
        assertEquals("0.1234", rateOf("HO6", "NEW"));
        assertEquals("OK", PolicyFixture.code(save("HO6", "NEW", "0.120000")));
        assertEquals("0.1200", rateOf("HO6", "NEW"));
        long audits = f.auditCount("comm/scheduleSave", "SUCCESS");

        String range = "Must be between 0 and 0.5 (a fraction, 0.12 is 12 percent)";
        assertEquals(range, PolicyFixture.fieldsOf(save("HO6", "NEW", "0.5001")).get("ratePct"));
        assertEquals(range, PolicyFixture.fieldsOf(save("HO6", "NEW", "-0.01")).get("ratePct"));
        assertEquals(range, PolicyFixture.fieldsOf(save("HO6", "NEW", "12")).get("ratePct"));
        assertEquals("At most 4 decimal places", PolicyFixture.fieldsOf(save("HO6", "NEW", "0.12345")).get("ratePct"));
        assertEquals("Number expected", PolicyFixture.fieldsOf(save("HO6", "NEW", "twelve")).get("ratePct"));
        assertEquals("Required", PolicyFixture.fieldsOf(save("HO6", "NEW", "")).get("ratePct"));
        assertEquals("0.1200", rateOf("HO6", "NEW"));
        assertEquals("a refused save writes no audit row", audits, f.auditCount("comm/scheduleSave", "SUCCESS"));
        assertEquals(0, f.auditCount("comm/scheduleSave", "FAILURE"));
    }

    @Test
    public void thePolicyTypeAndTransactionMustBeOnesTheSystemKnows() throws Exception {
        Map<String, Object> fields = PolicyFixture.fieldsOf(save("HO9", "CHARGEBACK", "0.1"));
        assertEquals("Not an allowed value", fields.get("policyType"));
        assertEquals("Not an allowed value", fields.get("txnType"));
        fields = PolicyFixture.fieldsOf(f.call("bill1", "comm", "scheduleSave"));
        assertEquals("Required", fields.get("policyType"));
        assertEquals("Required", fields.get("txnType"));
        assertEquals("Required", fields.get("ratePct"));
        assertEquals(8, f.count("SELECT COUNT(*) FROM COMMISSION_SCHEDULE"));
        assertEquals(0, f.auditCount("comm/scheduleSave", "SUCCESS"));
    }

    // ------------------------------------------------------------------ permissions

    @Test
    public void theStatementAndScheduleNeedTheBillingViewPermission() throws Exception {
        String[] viewers = { "agent1", "uw1", "bill1", "aud1" };
        for (int i = 0; i < viewers.length; i++) {
            Map<String, Object> env = statement(viewers[i], f.agentId, "2026-06-01", "2026-06-02");
            assertEquals(viewers[i] + ": " + env, "OK", PolicyFixture.code(env));
            env = f.call(viewers[i], "comm", "schedule");
            assertEquals(viewers[i] + ": " + env, "OK", PolicyFixture.code(env));
        }
        assertDenied("adj1", "comm", "statement", "BILLING_VIEW", "agentId", n(f.agentId), "fromDate", "2026-06-01", "toDate",
                "2026-06-02");
        assertDenied("adj1", "comm", "schedule", "BILLING_VIEW");
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("comm", "schedule", "{}", null)));
    }

    @Test
    public void onlyAUserWhoMayApproveCanChangeTheSchedule() throws Exception {
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "comm", "scheduleSave", "BILLING_APPROVE", "policyType", "HO3", "txnType", "NEW", "ratePct",
                    "0.3");
        }
        assertEquals("0.1200", rateOf("HO3", "NEW"));
        assertEquals(0, f.auditCount("comm/scheduleSave", "SUCCESS"));
        assertEquals("OK", PolicyFixture.code(f.call("bill2", "comm", "scheduleSave", "policyType", "HO3", "txnType", "NEW",
                "ratePct", "0.3")));
        assertEquals("0.3000", rateOf("HO3", "NEW"));
    }

    @Test
    public void anUnknownCommActionIsNotFound() throws Exception {
        Map<String, Object> env = f.call("bill1", "comm", "payout");
        assertEquals(String.valueOf(env), "E_NOT_FOUND", PolicyFixture.code(env));
    }
}
