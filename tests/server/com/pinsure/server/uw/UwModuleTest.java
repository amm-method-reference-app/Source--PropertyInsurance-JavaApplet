package com.pinsure.server.uw;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.policy.PolicyFixture;

/**
 * uw/referrals, decide, worksheet, moratoriums, moratoriumCreate, moratoriumLift, rates, rateBaseSave and
 * rateFactorSave on a real Derby database. A protection class of 9 refers a quote (reason PROT_CLASS); three prior
 * claims add the reason CLAIMS. Tests that change a rate use a combination no other test quotes on: DP3/OH/SUPERIOR
 * for validation and limits, HO6/WA/SUPERIOR for an update, DP3/WA/FRAME for an insert and HO3/WA/MASONRY for the
 * effect on a rating.
 */
public class UwModuleTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("uwmod");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String repeat(char ch, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(ch);
        }
        return sb.toString();
    }

    /** A new REFERRED quote (protection class 9 unless other property overrides are given). */
    private int referred(Object... propertyKv) throws Exception {
        Map<String, Object> over = propertyKv.length == 0 ? props("protectionClass", n(9)) : props(propertyKv);
        int id = f.quote(f.freshQuoteBody(700, over));
        assertEquals("REFERRED", f.statusOf(id));
        return id;
    }

    private int referralOf(int policyId) throws Exception {
        return PolicyFixture.intOf(f.scalar("SELECT MIN(REFERRAL_ID) FROM UW_REFERRAL WHERE POLICY_ID = ?", n(policyId)));
    }

    private Map<String, Object> decide(String user, int referralId, String decision, String note) {
        return f.call(user, "uw", "decide", "referralId", n(referralId), "decision", decision, "note", note);
    }

    private static Map<String, Object> fieldsOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "E_VALIDATION", PolicyFixture.code(envelope));
        Object fields = PolicyFixture.map(envelope.get("error")).get("fields");
        assertNotNull("a validation error names its fields", fields);
        return PolicyFixture.map(fields);
    }

    private long historyCount(int policyId) throws Exception {
        return f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ?", n(policyId));
    }

    private Map<String, Object> lastHistory(int policyId) throws Exception {
        List<Map<String, Object>> rows = f.rows("SELECT * FROM POLICY_HISTORY WHERE POLICY_ID = ? ORDER BY HISTORY_ID DESC",
                n(policyId));
        return rows.get(0);
    }

    private Map<String, Object> propertyIn(String territory) {
        Map<String, Object> m = PolicyFixture.propertyDefaults(f.customerId);
        m.put("territoryCode", territory);
        return m;
    }

    private Map<String, Object> preview(Map<String, Object> body, String effectiveDate) {
        Map<String, Object> m = new LinkedHashMap<String, Object>(body);
        m.put("effectiveDate", effectiveDate);
        return PolicyFixture.map(f.okMap("agent1", "policy", "ratePreview", m).get("worksheet"));
    }

    // ------------------------------------------------------------------ referrals

    @Test
    public void thePendingQueueShowsTheReferralWithItsPolicyAndCustomer() throws Exception {
        int id = referred();
        Map<String, Object> d = f.ok("uw1", "uw", "referrals");
        Map<String, Object> mine = null;
        List<Object> rows = PolicyFixture.list(d.get("rows"));
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = PolicyFixture.map(rows.get(i));
            assertEquals("PENDING", r.get("statusCode"));
            if (PolicyFixture.intOf(r.get("policyId")) == id) {
                mine = r;
            }
        }
        assertNotNull("the referral of the new quote is listed", mine);
        assertEquals(referralOf(id), PolicyFixture.intOf(mine.get("referralId")));
        assertEquals("PROT_CLASS", mine.get("reasonCode"));
        assertTrue(String.valueOf(mine.get("reasonText")), String.valueOf(mine.get("reasonText")).contains("Protection class 9"));
        assertEquals("REFERRED", mine.get("policyStatus"));
        assertEquals("HO3", mine.get("policyType"));
        assertEquals("agent1", mine.get("requestedBy"));
        assertNull(mine.get("decidedBy"));
        assertTrue(String.valueOf(mine.get("customerName")).startsWith("Pat Fresh"));
        assertEquals(f.scalar("SELECT POLICY_NO FROM POLICY WHERE POLICY_ID = ?", n(id)), mine.get("policyNo"));
        assertEquals(f.scalar("SELECT TOTAL_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(id)).toString(),
                mine.get("totalPremium"));
        assertEquals(Boolean.FALSE, d.get("truncated"));
    }

    @Test
    public void theQueueCanBeFilteredByStatusAndRefusesAnUnknownStatus() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        assertEquals("OK", PolicyFixture.code(decide("uw1", ref, "APPROVED", "Checked the fire station list")));
        for (Object o : PolicyFixture.list(f.ok("uw1", "uw", "referrals").get("rows"))) {
            assertFalse("a decided referral leaves the pending queue", PolicyFixture.intOf(PolicyFixture.map(o)
                    .get("policyId")) == id);
        }
        boolean seen = false;
        for (Object o : PolicyFixture.list(f.ok("uw1", "uw", "referrals", "status", "APPROVED").get("rows"))) {
            Map<String, Object> r = PolicyFixture.map(o);
            assertEquals("APPROVED", r.get("statusCode"));
            if (PolicyFixture.intOf(r.get("policyId")) == id) {
                seen = true;
                assertEquals("uw1", r.get("decidedBy"));
                assertEquals("Checked the fire station list", r.get("decisionNote"));
                assertNotNull(r.get("decidedAt"));
            }
        }
        assertTrue(seen);
        assertEquals("Not an allowed value", fieldsOf(f.call("uw1", "uw", "referrals", "status", "MAYBE")).get("status"));
        // A second approved referral guarantees that a limit of one truncates.
        assertEquals("OK", PolicyFixture.code(decide("uw1", referralOf(referred()), "APPROVED", "Second approval")));
        Map<String, Object> limited = f.ok("aud1", "uw", "referrals", "status", "APPROVED", "limit", n(1));
        assertEquals(1, PolicyFixture.list(limited.get("rows")).size());
        assertEquals(Boolean.TRUE, limited.get("truncated"));
    }

    @Test
    public void viewingTheQueueNeedsUwViewAndASession() throws Exception {
        assertEquals("OK", PolicyFixture.code(f.call("aud1", "uw", "referrals")));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "referrals")));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("bill1", "uw", "referrals")));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/referrals' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'agent1' AND DETAIL = 'missing permission UW_VIEW'") >= 1);
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("uw", "referrals", "{}", null)));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("uw1", "uw", "nosuchaction")));
    }

    // ------------------------------------------------------------------ decide

    @Test
    public void approvingTheReferralReturnsTheQuoteToQuoteAndRecordsWhoDecided() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        long history = historyCount(id);
        long audit = f.auditCount("uw/decide", "SUCCESS");
        Map<String, Object> env = decide("uw1", ref, "APPROVED", "Fire station added nearby");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        Map<String, Object> d = PolicyFixture.data(env);
        assertEquals("APPROVED", PolicyFixture.map(d.get("referral")).get("statusCode"));
        assertEquals("QUOTE", PolicyFixture.map(d.get("policy")).get("statusCode"));
        assertEquals("QUOTE", f.statusOf(id));
        Map<String, Object> row = f.row("SELECT * FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref));
        assertEquals("APPROVED", row.get("statusCode"));
        assertEquals("uw1", row.get("decidedBy"));
        assertEquals("Fire station added nearby", row.get("decisionNote"));
        assertNotNull(row.get("decidedAt"));
        assertEquals(history + 1, historyCount(id));
        Map<String, Object> h = lastHistory(id);
        assertEquals("UW_APPROVE", h.get("eventType"));
        assertEquals("REFERRED", String.valueOf(h.get("fromStatus")).trim());
        assertEquals("QUOTE", String.valueOf(h.get("toStatus")).trim());
        assertEquals("uw1", h.get("username"));
        assertEquals(audit + 1, f.auditCount("uw/decide", "SUCCESS"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/decide' AND ENTITY_TYPE = "
                + "'UW_REFERRAL' AND ENTITY_ID = ? AND USERNAME = 'uw1' AND DETAIL LIKE 'APPROVED 1 referral(s) of %'",
                String.valueOf(ref)));
        assertEquals(1, f.auditFor("policy/uw_approve", "SUCCESS", id));
    }

    @Test
    public void decliningTheReferralDeclinesThePolicyAndItCanNeverBeBound() throws Exception {
        int id = referred();
        Map<String, Object> env = decide("uw1", referralOf(id), "DECLINED", "Too close to the wildfire zone");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        assertEquals("DECLINED", f.statusOf(id));
        assertEquals("DECLINED", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE POLICY_ID = ?", n(id)));
        assertEquals("UW_DECLINE", lastHistory(id).get("eventType"));
        assertEquals(1, f.auditFor("policy/uw_decline", "SUCCESS", id));
        Map<String, Object> bind = f.call("agent1", "policy", "bind", "policyId", n(id), "rowVersion", n(f.rowVersion(id)));
        assertEquals("E_STATE", PolicyFixture.code(bind));
        assertEquals("DECLINED", f.statusOf(id));
    }

    @Test
    public void approvingWithConditionsAlsoReturnsTheQuoteAndLetsItBind() throws Exception {
        int id = referred();
        assertEquals("OK", PolicyFixture.code(decide("uw1", referralOf(id), "CONDITIONAL", "Needs a monitored alarm")));
        assertEquals("QUOTE", f.statusOf(id));
        assertEquals("CONDITIONAL", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE POLICY_ID = ?", n(id)));
        assertEquals("UW_APPROVE", lastHistory(id).get("eventType"));
        f.bindApi(id);
        assertEquals("ACTIVE", f.statusOf(id));
    }

    @Test
    public void oneDecisionCoversEveryPendingReferralOfThePolicy() throws Exception {
        int id = referred("protectionClass", n(9), "priorClaims5yr", n(3));
        List<Map<String, Object>> refs = f.rows("SELECT REASON_CODE FROM UW_REFERRAL WHERE POLICY_ID = ? ORDER BY REFERRAL_ID",
                n(id));
        assertEquals(2, refs.size());
        assertEquals("PROT_CLASS", refs.get(0).get("reasonCode"));
        assertEquals("CLAIMS", refs.get(1).get("reasonCode"));
        assertEquals("OK", PolicyFixture.code(decide("uw1", referralOf(id), "APPROVED", "Reviewed the loss runs")));
        assertEquals(2, f.count("SELECT COUNT(*) FROM UW_REFERRAL WHERE POLICY_ID = ? AND STATUS_CODE = 'APPROVED' "
                + "AND DECIDED_BY = 'uw1'", n(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM UW_REFERRAL WHERE POLICY_ID = ? AND STATUS_CODE = 'PENDING'", n(id)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/decide' AND DETAIL LIKE "
                + "'APPROVED 2 referral(s) of %' AND ENTITY_ID = ?", String.valueOf(referralOf(id))));
        assertEquals("QUOTE", f.statusOf(id));
    }

    @Test
    public void aReferralCanBeDecidedOnlyOnce() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        assertEquals("OK", PolicyFixture.code(decide("uw1", ref, "APPROVED", "First look")));
        long failures = f.auditCount("uw/decide", "FAILURE");
        long history = historyCount(id);
        Map<String, Object> again = decide("uw1", ref, "DECLINED", "Changed my mind");
        assertEquals(String.valueOf(again), "E_STATE", PolicyFixture.code(again));
        assertEquals("This referral was already decided (APPROVED).", PolicyFixture.message(again));
        assertEquals("QUOTE", f.statusOf(id));
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertEquals("First look", f.scalar("SELECT DECISION_NOTE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertEquals(history, historyCount(id));
        assertEquals(failures + 1, f.auditCount("uw/decide", "FAILURE"));
    }

    @Test
    public void aPolicyThatIsNotWaitingForADecisionRefusesIt() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        // Force an inconsistent state: the referral is pending but the policy has already moved on.
        f.exec("UPDATE POLICY SET STATUS_CODE = 'QUOTE' WHERE POLICY_ID = ?", n(id));
        Map<String, Object> env = decide("uw1", ref, "APPROVED", "Late decision");
        assertEquals(String.valueOf(env), "E_STATE", PolicyFixture.code(env));
        assertEquals("The policy is QUOTE and is not waiting for a decision.", PolicyFixture.message(env));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertEquals("QUOTE", f.statusOf(id));
    }

    @Test
    public void decideValidatesEveryField() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        Map<String, Object> none = fieldsOf(f.call("uw1", "uw", "decide"));
        assertEquals("Required", none.get("referralId"));
        assertEquals("Required", none.get("decision"));
        assertEquals("Required", none.get("note"));
        assertEquals("Not an allowed value", fieldsOf(decide("uw1", ref, "MAYBE", "Unsure")).get("decision"));
        assertEquals("Not an allowed value", fieldsOf(decide("uw1", ref, "PENDING", "Unsure")).get("decision"));
        assertEquals("Required", fieldsOf(decide("uw1", ref, "APPROVED", "   ")).get("note"));
        assertEquals("At most 300 characters", fieldsOf(decide("uw1", ref, "APPROVED", repeat('n', 301))).get("note"));
        assertEquals("Must be between 1 and 2147483647", fieldsOf(decide("uw1", 0, "APPROVED", "Zero")).get("referralId"));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertEquals("REFERRED", f.statusOf(id));
        // A note of exactly 300 characters is accepted.
        assertEquals("OK", PolicyFixture.code(decide("uw1", ref, "APPROVED", repeat('n', 300))));
        assertEquals(300, String.valueOf(f.scalar("SELECT DECISION_NOTE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)))
                .length());
    }

    @Test
    public void anUnknownReferralIsNotFound() throws Exception {
        Map<String, Object> env = decide("uw1", 987654, "APPROVED", "No such referral");
        assertEquals("E_NOT_FOUND", PolicyFixture.code(env));
        assertEquals("Referral was not found.", PolicyFixture.message(env));
    }

    @Test
    public void onlyAnUnderwriterWithTheDecidePermissionMayDecide() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        long denied = f.auditCount("uw/decide", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(decide("agent1", ref, "APPROVED", "Agents cannot approve")));
        assertEquals("E_DENIED", PolicyFixture.code(decide("bill1", ref, "APPROVED", "Billing cannot approve")));
        assertEquals("E_DENIED", PolicyFixture.code(decide("aud1", ref, "APPROVED", "Auditors cannot approve")));
        assertEquals(denied + 3, f.auditCount("uw/decide", "DENIED"));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/decide' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'agent1' AND DETAIL = 'missing permission UW_DECIDE'") >= 1);
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertEquals("REFERRED", f.statusOf(id));
    }

    @Test
    public void aFailureAfterTheMoveLeavesTheReferralPendingAndThePolicyReferred() throws Exception {
        int id = referred();
        int ref = referralOf(id);
        long history = historyCount(id);
        long failures = f.auditCount("uw/decide", "FAILURE");
        f.t.env.injectFailure("uw.decide.afterMove");
        Map<String, Object> env;
        try {
            env = decide("uw1", ref, "APPROVED", "Interrupted");
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals("REFERRED", f.statusOf(id));
        assertEquals("PENDING", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertNull(f.scalar("SELECT DECIDED_BY FROM UW_REFERRAL WHERE REFERRAL_ID = ?", n(ref)));
        assertEquals(history, historyCount(id));
        assertEquals(0, f.auditFor("policy/uw_approve", "SUCCESS", id));
        assertEquals(failures + 1, f.auditCount("uw/decide", "FAILURE"));
        // Nothing was left behind, so the same decision now succeeds.
        assertEquals("OK", PolicyFixture.code(decide("uw1", ref, "APPROVED", "Second attempt")));
        assertEquals("QUOTE", f.statusOf(id));
    }

    // ------------------------------------------------------------------ worksheet

    @Test
    public void theWorksheetOfAQuoteHasTheStoredFiguresAndNoReferralReasons() throws Exception {
        int id = f.quote(f.freshQuoteBody());
        Map<String, Object> ws = PolicyFixture.map(f.ok("uw1", "uw", "worksheet", "policyId", n(id)).get("worksheet"));
        assertEquals("QUOTE", ws.get("outcome"));
        assertEquals(6, PolicyFixture.list(ws.get("lines")).size());
        PolicyFixture.assertMoney("1336.37", ws.get("base"));
        PolicyFixture.assertMoney("40.09", ws.get("tax"));
        PolicyFixture.assertMoney("25.00", ws.get("fee"));
        PolicyFixture.assertMoney("1401.46", ws.get("total"));
        assertEquals(0, new BigDecimal(String.valueOf(ws.get("factorProduct"))).compareTo(new BigDecimal("0.88445")));
        assertEquals(0, PolicyFixture.list(ws.get("referralReasons")).size());
        assertEquals(0, PolicyFixture.list(ws.get("declineReasons")).size());
        // The auditor may read it too.
        assertEquals("OK", PolicyFixture.code(f.call("aud1", "uw", "worksheet", "policyId", n(id))));
    }

    @Test
    public void theWorksheetOfAReferredQuoteNamesTheReasons() throws Exception {
        int id = referred("protectionClass", n(9), "priorClaims5yr", n(3));
        Map<String, Object> ws = PolicyFixture.map(f.ok("uw1", "uw", "worksheet", "policyId", n(id)).get("worksheet"));
        assertEquals("REFERRED", ws.get("outcome"));
        List<Object> reasons = PolicyFixture.list(ws.get("referralReasons"));
        assertEquals(2, reasons.size());
        assertEquals("PROT_CLASS", PolicyFixture.map(reasons.get(0)).get("code"));
        assertEquals("CLAIMS", PolicyFixture.map(reasons.get(1)).get("code"));
    }

    @Test
    public void theWorksheetNeedsAKnownPolicyWithAStoredWorksheetAndTheViewPermission() throws Exception {
        assertEquals("Required", fieldsOf(f.call("uw1", "uw", "worksheet")).get("policyId"));
        Map<String, Object> absent = f.call("uw1", "uw", "worksheet", "policyId", n(987654));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(absent));
        assertEquals("Policy was not found.", PolicyFixture.message(absent));
        int id = f.quote(f.freshQuoteBody());
        f.exec("UPDATE POLICY SET RATING_DETAIL = NULL WHERE POLICY_ID = ?", n(id));
        Map<String, Object> none = f.call("uw1", "uw", "worksheet", "policyId", n(id));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(none));
        assertEquals("Rating worksheet was not found.", PolicyFixture.message(none));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "worksheet", "policyId", n(id))));
    }

    // ------------------------------------------------------------------ moratoriums

    @Test
    public void aMoratoriumIsStoredActiveAndAudited() throws Exception {
        long audit = f.auditCount("uw/moratoriumCreate", "SUCCESS");
        Map<String, Object> d = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "WA", "territoryCode", "WA1",
                "policyType", "DP3", "reasonText", "Synthetic flood pause", "effectiveDate", "2026-01-01", "endDate",
                "2026-12-31");
        Map<String, Object> m = PolicyFixture.map(d.get("moratorium"));
        int id = PolicyFixture.intOf(m.get("moratoriumId"));
        assertEquals("WA", String.valueOf(m.get("stateCode")).trim());
        assertEquals("WA1", m.get("territoryCode"));
        assertEquals("DP3", m.get("policyType"));
        assertEquals("Synthetic flood pause", m.get("reasonText"));
        assertEquals("2026-01-01", m.get("effectiveDate"));
        assertEquals("2026-12-31", m.get("endDate"));
        assertEquals(1, PolicyFixture.intOf(m.get("activeFlag")));
        assertEquals("uw1", m.get("createdBy"));
        assertEquals(audit + 1, f.auditCount("uw/moratoriumCreate", "SUCCESS"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/moratoriumCreate' AND ENTITY_TYPE = "
                + "'MORATORIUM' AND ENTITY_ID = ? AND DETAIL = 'WA/WA1 DP3 2026-01-01 to 2026-12-31'", String.valueOf(id)));
        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", n(id));
    }

    @Test
    public void territoryAndPolicyTypeAreOptionalAndAStateWideMoratoriumHasNeither() throws Exception {
        Map<String, Object> d = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "OH", "reasonText",
                "Synthetic state-wide pause", "effectiveDate", "2026-02-01", "endDate", "2026-02-01");
        Map<String, Object> m = PolicyFixture.map(d.get("moratorium"));
        assertNull(m.get("territoryCode"));
        assertNull(m.get("policyType"));
        // The end date may equal the effective date: a one-day moratorium.
        assertEquals(m.get("effectiveDate"), m.get("endDate"));
        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", m.get("moratoriumId"));
    }

    @Test
    public void moratoriumCreateValidatesEveryField() throws Exception {
        long rows = f.count("SELECT COUNT(*) FROM MORATORIUM");
        long audit = f.auditCount("uw/moratoriumCreate", "SUCCESS");
        Map<String, Object> none = fieldsOf(f.call("uw1", "uw", "moratoriumCreate"));
        assertEquals("Required", none.get("stateCode"));
        assertEquals("Required", none.get("reasonText"));
        assertEquals("Required", none.get("effectiveDate"));
        assertEquals("Required", none.get("endDate"));
        Map<String, Object> bad = fieldsOf(f.call("uw1", "uw", "moratoriumCreate", "stateCode", "ZZ", "territoryCode", "XX9",
                "policyType", "HO9", "reasonText", repeat('r', 201), "effectiveDate", "2026-13-01", "endDate",
                "tomorrow"));
        assertEquals("Not a supported state", bad.get("stateCode"));
        assertEquals("Not a known territory", bad.get("territoryCode"));
        assertEquals("Not an allowed value", bad.get("policyType"));
        assertEquals("At most 200 characters", bad.get("reasonText"));
        assertEquals("Date as yyyy-MM-dd expected", bad.get("effectiveDate"));
        assertEquals("Date as yyyy-MM-dd expected", bad.get("endDate"));
        Map<String, Object> order = fieldsOf(f.call("uw1", "uw", "moratoriumCreate", "stateCode", "WA", "reasonText", "Order",
                "effectiveDate", "2026-06-10", "endDate", "2026-06-09"));
        assertEquals("The end date cannot be before the effective date", order.get("endDate"));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM MORATORIUM"));
        assertEquals(audit, f.auditCount("uw/moratoriumCreate", "SUCCESS"));
    }

    @Test
    public void aMoratoriumBlocksOnlyItsStateTerritoryTypeAndDateWindow() throws Exception {
        // Territory CO2 is quoted only here, so no other test sees this moratorium.
        Map<String, Object> body = f.freshQuoteBody(700, props("territoryCode", "CO2"));
        Map<String, Object> created = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "CO", "territoryCode", "CO2",
                "policyType", "HO3", "reasonText", "Synthetic hail pause", "effectiveDate", "2026-07-01", "endDate",
                "2026-07-31");
        int id = PolicyFixture.intOf(PolicyFixture.map(created.get("moratorium")).get("moratoriumId"));
        assertNull("the day before the window", preview(body, "2026-06-30").get("moratorium"));
        Map<String, Object> first = PolicyFixture.map(preview(body, "2026-07-01").get("moratorium"));
        assertEquals(id, PolicyFixture.intOf(first.get("moratoriumId")));
        assertEquals("Synthetic hail pause", first.get("reasonText"));
        assertNotNull("the last day of the window", preview(body, "2026-07-31").get("moratorium"));
        assertNull("the day after the window", preview(body, "2026-08-01").get("moratorium"));
        // Another policy type, and another territory of the same state, are not covered.
        Map<String, Object> ho5 = new LinkedHashMap<String, Object>(body);
        ho5.put("policyType", "HO5");
        assertNull(preview(ho5, "2026-07-15").get("moratorium"));
        Map<String, Object> otherTerritory = f.freshQuoteBody(700, props("territoryCode", "CO1"));
        assertNull(preview(otherTerritory, "2026-07-15").get("moratorium"));
        assertNotNull(preview(body, "2026-07-15").get("moratorium"));
        // Lifting ends the block at once.
        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", n(id));
        assertNull(preview(body, "2026-07-15").get("moratorium"));
    }

    @Test
    public void liftingAMoratoriumDeactivatesItAndAuditsIt() throws Exception {
        Map<String, Object> created = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "GA", "reasonText",
                "Synthetic pause to lift", "effectiveDate", "2026-03-01", "endDate", "2026-03-31");
        int id = PolicyFixture.intOf(PolicyFixture.map(created.get("moratorium")).get("moratoriumId"));
        Map<String, Object> d = f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", n(id));
        assertEquals(0, PolicyFixture.intOf(PolicyFixture.map(d.get("moratorium")).get("activeFlag")));
        assertEquals(0, PolicyFixture.intOf(f.scalar("SELECT ACTIVE_FLAG FROM MORATORIUM WHERE MORATORIUM_ID = ?", n(id))));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/moratoriumLift' AND ENTITY_TYPE = "
                + "'MORATORIUM' AND ENTITY_ID = ? AND DETAIL = 'lifted' AND OUTCOME = 'SUCCESS'", String.valueOf(id)));
        // A second lift is refused and leaves a failure audit row.
        long failures = f.auditCount("uw/moratoriumLift", "FAILURE");
        Map<String, Object> again = f.call("uw1", "uw", "moratoriumLift", "moratoriumId", n(id));
        assertEquals(String.valueOf(again), "E_STATE", PolicyFixture.code(again));
        assertEquals("This moratorium has already been lifted.", PolicyFixture.message(again));
        assertEquals(failures + 1, f.auditCount("uw/moratoriumLift", "FAILURE"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/moratoriumLift' AND ENTITY_ID = ? "
                + "AND OUTCOME = 'SUCCESS'", String.valueOf(id)));
    }

    @Test
    public void liftingNeedsAKnownMoratoriumAndTheRatesPermission() throws Exception {
        assertEquals("Required", fieldsOf(f.call("uw1", "uw", "moratoriumLift")).get("moratoriumId"));
        Map<String, Object> absent = f.call("uw1", "uw", "moratoriumLift", "moratoriumId", n(987654));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(absent));
        assertEquals("Moratorium was not found.", PolicyFixture.message(absent));
        Map<String, Object> created = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "TX", "reasonText",
                "Synthetic pause for denial test", "effectiveDate", "2026-03-01", "endDate", "2026-03-31");
        int id = PolicyFixture.intOf(PolicyFixture.map(created.get("moratorium")).get("moratoriumId"));
        long denied = f.auditCount("uw/moratoriumLift", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "moratoriumLift", "moratoriumId", n(id))));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("aud1", "uw", "moratoriumLift", "moratoriumId", n(id))));
        assertEquals(denied + 2, f.auditCount("uw/moratoriumLift", "DENIED"));
        assertEquals(1, PolicyFixture.intOf(f.scalar("SELECT ACTIVE_FLAG FROM MORATORIUM WHERE MORATORIUM_ID = ?", n(id))));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("bill1", "uw", "moratoriumCreate", "stateCode", "TX",
                "reasonText", "Not allowed", "effectiveDate", "2026-03-01", "endDate", "2026-03-31")));
        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", n(id));
    }

    @Test
    public void theMoratoriumListIsNewestFirstAndCanShowOnlyTheActiveOnes() throws Exception {
        Map<String, Object> a = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "FL", "territoryCode", "FL2",
                "reasonText", "Synthetic list pause A", "effectiveDate", "2026-04-01", "endDate", "2026-04-30");
        Map<String, Object> b = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "FL", "territoryCode", "FL2",
                "reasonText", "Synthetic list pause B", "effectiveDate", "2026-05-01", "endDate", "2026-05-31");
        int idA = PolicyFixture.intOf(PolicyFixture.map(a.get("moratorium")).get("moratoriumId"));
        int idB = PolicyFixture.intOf(PolicyFixture.map(b.get("moratorium")).get("moratoriumId"));
        assertTrue(idB > idA);
        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", n(idA));
        List<Object> all = PolicyFixture.list(f.ok("aud1", "uw", "moratoriums").get("rows"));
        int posA = -1;
        int posB = -1;
        for (int i = 0; i < all.size(); i++) {
            int rid = PolicyFixture.intOf(PolicyFixture.map(all.get(i)).get("moratoriumId"));
            if (rid == idA) {
                posA = i;
            } else if (rid == idB) {
                posB = i;
            }
        }
        assertTrue(posA >= 0 && posB >= 0);
        assertTrue("the newer moratorium comes first", posB < posA);
        boolean sawLifted = false;
        boolean sawB = false;
        List<Object> active = PolicyFixture.list(f.ok("uw1", "uw", "moratoriums", "activeOnly", Boolean.TRUE).get("rows"));
        for (int i = 0; i < active.size(); i++) {
            Map<String, Object> r = PolicyFixture.map(active.get(i));
            assertEquals(1, PolicyFixture.intOf(r.get("activeFlag")));
            int rid = PolicyFixture.intOf(r.get("moratoriumId"));
            sawLifted |= rid == idA;
            sawB |= rid == idB;
        }
        assertFalse(sawLifted);
        assertTrue(sawB);
        Map<String, Object> limited = f.ok("uw1", "uw", "moratoriums", "limit", n(1));
        assertEquals(1, PolicyFixture.list(limited.get("rows")).size());
        assertEquals(Boolean.TRUE, limited.get("truncated"));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "moratoriums")));
        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", n(idB));
    }

    // ------------------------------------------------------------------ rate tables

    @Test
    public void ratesListsTheBaseCoverageAndFactorTables() throws Exception {
        Map<String, Object> d = f.ok("aud1", "uw", "rates");
        assertEquals(f.count("SELECT COUNT(*) FROM RATE_BASE"), PolicyFixture.list(d.get("base")).size());
        assertEquals(6, PolicyFixture.list(d.get("coverages")).size());
        assertEquals(f.count("SELECT COUNT(*) FROM RATE_FACTOR"), PolicyFixture.list(d.get("factors")).size());
        Map<String, Object> first = PolicyFixture.map(PolicyFixture.list(d.get("base")).get(0));
        for (String key : new String[] {"policyType", "stateCode", "constructionType", "ratePer1000", "minPremium"}) {
            assertTrue(key, first.containsKey(key));
        }
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "rates")));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("bill1", "uw", "rates")));
    }

    @Test
    public void aBaseRateIsUpdatedWithTheOldAndNewValuesInTheAuditDetail() throws Exception {
        Map<String, Object> old = f.row("SELECT RATE_PER_1000, MIN_PREMIUM FROM RATE_BASE WHERE POLICY_TYPE = 'HO6' AND "
                + "STATE_CODE = 'WA' AND CONSTRUCTION_TYPE = 'SUPERIOR'");
        long rows = f.count("SELECT COUNT(*) FROM RATE_BASE");
        Map<String, Object> saved = f.ok("uw1", "uw", "rateBaseSave", "policyType", "HO6", "stateCode", "WA",
                "constructionType", "SUPERIOR", "ratePer1000", "1.6000", "minPremium", "210.00");
        assertEquals("HO6", saved.get("policyType"));
        assertEquals("1.6000", saved.get("ratePer1000"));
        PolicyFixture.assertMoney("210.00", saved.get("minPremium"));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM RATE_BASE"));
        assertEquals(0, new BigDecimal("1.6000").compareTo((BigDecimal) f.scalar("SELECT RATE_PER_1000 FROM RATE_BASE WHERE "
                + "POLICY_TYPE = 'HO6' AND STATE_CODE = 'WA' AND CONSTRUCTION_TYPE = 'SUPERIOR'")));
        String expected = "rate " + ((BigDecimal) old.get("ratePer1000")).toPlainString() + " to 1.6000, minimum "
                + ((BigDecimal) old.get("minPremium")).toPlainString() + " to 210.00";
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/rateBaseSave' AND ENTITY_TYPE = "
                + "'RATE_BASE' AND ENTITY_ID = 'HO6/WA/SUPERIOR' AND OUTCOME = 'SUCCESS' AND DETAIL = ?", expected));
    }

    @Test
    public void aMissingBaseRateIsInserted() throws Exception {
        f.exec("DELETE FROM RATE_BASE WHERE POLICY_TYPE = 'DP3' AND STATE_CODE = 'WA' AND CONSTRUCTION_TYPE = 'FRAME'");
        assertEquals(0, f.count("SELECT COUNT(*) FROM RATE_BASE WHERE POLICY_TYPE = 'DP3' AND STATE_CODE = 'WA' AND "
                + "CONSTRUCTION_TYPE = 'FRAME'"));
        f.ok("uw1", "uw", "rateBaseSave", "policyType", "DP3", "stateCode", "WA", "constructionType", "FRAME",
                "ratePer1000", "3.5000", "minPremium", "450.00");
        assertEquals(1, f.count("SELECT COUNT(*) FROM RATE_BASE WHERE POLICY_TYPE = 'DP3' AND STATE_CODE = 'WA' AND "
                + "CONSTRUCTION_TYPE = 'FRAME'"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/rateBaseSave' AND ENTITY_ID = "
                + "'DP3/WA/FRAME' AND DETAIL = 'new rate 3.5000, minimum 450.00'"));
    }

    @Test
    public void aSavedBaseRateChangesTheNextRating() throws Exception {
        Map<String, Object> body = f.freshQuoteBody(700, props("stateCode", "WA", "territoryCode", "WA1",
                "constructionType", "MASONRY", "city", "Seattle", "postalCode", "98101"));
        Map<String, Object> before = preview(body, "2026-06-01");
        // HO3 3.2000 x Washington 0.85 x masonry 0.88.
        assertEquals("2.3936", String.valueOf(before.get("ratePer1000")));
        f.ok("uw1", "uw", "rateBaseSave", "policyType", "HO3", "stateCode", "WA", "constructionType", "MASONRY",
                "ratePer1000", "2.5000", "minPremium", "350.00");
        Map<String, Object> after = preview(body, "2026-06-01");
        assertEquals("2.5000", String.valueOf(after.get("ratePer1000")));
        assertTrue(new BigDecimal(String.valueOf(after.get("base"))).compareTo(new BigDecimal(String.valueOf(
                before.get("base")))) > 0);
    }

    @Test
    public void aBaseRateIsValidatedAndEveryRefusalLeavesTheTableAlone() throws Exception {
        Map<String, Object> kept = f.row("SELECT RATE_PER_1000, MIN_PREMIUM FROM RATE_BASE WHERE POLICY_TYPE = 'DP3' AND "
                + "STATE_CODE = 'OH' AND CONSTRUCTION_TYPE = 'SUPERIOR'");
        long audit = f.auditCount("uw/rateBaseSave", "SUCCESS");
        Map<String, Object> none = fieldsOf(f.call("uw1", "uw", "rateBaseSave"));
        for (String k : new String[] {"policyType", "stateCode", "constructionType", "ratePer1000", "minPremium"}) {
            assertEquals(k, "Required", none.get(k));
        }
        Map<String, Object> bad = fieldsOf(f.call("uw1", "uw", "rateBaseSave", "policyType", "HO9", "stateCode", "ZZ",
                "constructionType", "STRAW", "ratePer1000", "abc", "minPremium", "0"));
        assertEquals("Not an allowed value", bad.get("policyType"));
        assertEquals("Not a supported state", bad.get("stateCode"));
        assertEquals("Not a known construction type", bad.get("constructionType"));
        assertEquals("Number expected", bad.get("ratePer1000"));
        assertEquals("Must be at least 0.01", bad.get("minPremium"));
        String[] type = {"policyType", "DP3", "stateCode", "OH", "constructionType", "SUPERIOR"};
        assertEquals("Must be between 0.0001 and 100", fieldsOf(f.call("uw1", "uw", "rateBaseSave", concat(type,
                "ratePer1000", "0", "minPremium", "300.00"))).get("ratePer1000"));
        assertEquals("Must be between 0.0001 and 100", fieldsOf(f.call("uw1", "uw", "rateBaseSave", concat(type,
                "ratePer1000", "100.0001", "minPremium", "300.00"))).get("ratePer1000"));
        assertEquals("At most 4 decimal places", fieldsOf(f.call("uw1", "uw", "rateBaseSave", concat(type,
                "ratePer1000", "1.23456", "minPremium", "300.00"))).get("ratePer1000"));
        assertEquals("Must be at most 1000000.00", fieldsOf(f.call("uw1", "uw", "rateBaseSave", concat(type,
                "ratePer1000", "1.0000", "minPremium", "1000000.01"))).get("minPremium"));
        assertEquals("Amount with at most 2 decimals expected", fieldsOf(f.call("uw1", "uw", "rateBaseSave", concat(type,
                "ratePer1000", "1.0000", "minPremium", "10.005"))).get("minPremium"));
        Map<String, Object> now = f.row("SELECT RATE_PER_1000, MIN_PREMIUM FROM RATE_BASE WHERE POLICY_TYPE = 'DP3' AND "
                + "STATE_CODE = 'OH' AND CONSTRUCTION_TYPE = 'SUPERIOR'");
        assertEquals(kept.get("ratePer1000").toString(), now.get("ratePer1000").toString());
        assertEquals(kept.get("minPremium").toString(), now.get("minPremium").toString());
        assertEquals(audit, f.auditCount("uw/rateBaseSave", "SUCCESS"));

        // The limits themselves are accepted: the lowest rate with the lowest minimum, then the highest of both.
        Map<String, Object> low = f.ok("uw1", "uw", "rateBaseSave", concat(type, "ratePer1000", "0.0001", "minPremium",
                "0.01"));
        assertEquals("0.0001", low.get("ratePer1000"));
        PolicyFixture.assertMoney("0.01", low.get("minPremium"));
        Map<String, Object> high = f.ok("uw1", "uw", "rateBaseSave", concat(type, "ratePer1000", "100", "minPremium",
                "1000000.00"));
        assertEquals("100.0000", high.get("ratePer1000"));
        PolicyFixture.assertMoney("1000000.00", high.get("minPremium"));
        assertEquals(audit + 2, f.auditCount("uw/rateBaseSave", "SUCCESS"));
    }

    private static Object[] concat(String[] head, Object... tail) {
        Object[] out = new Object[head.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }

    @Test
    public void baseRatesNeedTheRatesPermission() throws Exception {
        long denied = f.auditCount("uw/rateBaseSave", "DENIED");
        Object[] request = {"policyType", "HO3", "stateCode", "TX", "constructionType", "FRAME", "ratePer1000", "9.0000",
            "minPremium", "350.00"};
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "rateBaseSave", request)));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("aud1", "uw", "rateBaseSave", request)));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("bill1", "uw", "rateBaseSave", request)));
        assertEquals(denied + 3, f.auditCount("uw/rateBaseSave", "DENIED"));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/rateBaseSave' AND OUTCOME = 'DENIED' "
                + "AND DETAIL = 'missing permission UW_RATES'") >= 3);
        assertFalse("9.0000".equals(String.valueOf(f.scalar("SELECT RATE_PER_1000 FROM RATE_BASE WHERE POLICY_TYPE = "
                + "'HO3' AND STATE_CODE = 'TX' AND CONSTRUCTION_TYPE = 'FRAME'"))));
    }

    @Test
    public void aFactorIsInsertedThenUpdatedAndANewTerritoryBecomesUsable() throws Exception {
        long rows = f.count("SELECT COUNT(*) FROM RATE_FACTOR");
        assertEquals("Not a known territory", fieldsOf(f.callMap("agent1", "property", "create", propertyIn("NEWT1")))
                .get("territoryCode"));
        Map<String, Object> created = f.ok("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY", "factorCode", "NEWT1",
                "factorValue", "1.2500");
        assertEquals("TERRITORY", created.get("factorType"));
        assertEquals("NEWT1", created.get("factorCode"));
        assertEquals("1.2500", created.get("factorValue"));
        assertEquals(rows + 1, f.count("SELECT COUNT(*) FROM RATE_FACTOR"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/rateFactorSave' AND ENTITY_TYPE = "
                + "'RATE_FACTOR' AND ENTITY_ID = 'TERRITORY/NEWT1' AND DETAIL = 'new value 1.2500'"));
        assertEquals("OK", PolicyFixture.code(f.callMap("agent1", "property", "create", propertyIn("NEWT1"))));
        Map<String, Object> updated = f.ok("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY", "factorCode", "NEWT1",
                "factorValue", "1.3000");
        assertEquals("1.3000", updated.get("factorValue"));
        assertEquals(rows + 1, f.count("SELECT COUNT(*) FROM RATE_FACTOR"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'uw/rateFactorSave' AND ENTITY_ID = "
                + "'TERRITORY/NEWT1' AND DETAIL = 'value 1.2500 to 1.3000'"));
    }

    @Test
    public void aFactorIsValidatedAndTheLimitsAreAccepted() throws Exception {
        long rows = f.count("SELECT COUNT(*) FROM RATE_FACTOR");
        long audit = f.auditCount("uw/rateFactorSave", "SUCCESS");
        Map<String, Object> none = fieldsOf(f.call("uw1", "uw", "rateFactorSave"));
        assertEquals("Required", none.get("factorType"));
        assertEquals("Required", none.get("factorCode"));
        assertEquals("Required", none.get("factorValue"));
        assertEquals("Not a known factor type", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType", "NOPE",
                "factorCode", "A1", "factorValue", "1.0")).get("factorType"));
        assertEquals("Not a known factor type", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType", "territory",
                "factorCode", "A1", "factorValue", "1.0")).get("factorType"));
        assertEquals("Use capital letters, digits and underscore only", fieldsOf(f.call("uw1", "uw", "rateFactorSave",
                "factorType", "TERRITORY", "factorCode", "bad code", "factorValue", "1.0")).get("factorCode"));
        assertEquals("At most 20 characters", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY",
                "factorCode", repeat('A', 21), "factorValue", "1.0")).get("factorCode"));
        assertEquals("Must be between 0.3 and 3.0", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType",
                "TERRITORY", "factorCode", "LOW1", "factorValue", "0.2999")).get("factorValue"));
        assertEquals("Must be between 0.3 and 3.0", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType",
                "TERRITORY", "factorCode", "HIGH1", "factorValue", "3.0001")).get("factorValue"));
        assertEquals("At most 4 decimal places", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY",
                "factorCode", "PREC1", "factorValue", "1.23456")).get("factorValue"));
        assertEquals("Number expected", fieldsOf(f.call("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY",
                "factorCode", "TEXT1", "factorValue", "high")).get("factorValue"));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM RATE_FACTOR"));
        assertEquals(audit, f.auditCount("uw/rateFactorSave", "SUCCESS"));
        // The smallest and the largest factor are accepted.
        assertEquals("0.3000", f.ok("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY", "factorCode", "EDGE_LO",
                "factorValue", "0.3").get("factorValue"));
        assertEquals("3.0000", f.ok("uw1", "uw", "rateFactorSave", "factorType", "TERRITORY", "factorCode", "EDGE_HI",
                "factorValue", "3").get("factorValue"));
        assertEquals(rows + 2, f.count("SELECT COUNT(*) FROM RATE_FACTOR"));
        assertEquals(audit + 2, f.auditCount("uw/rateFactorSave", "SUCCESS"));
    }

    @Test
    public void factorsNeedTheRatesPermission() throws Exception {
        long denied = f.auditCount("uw/rateFactorSave", "DENIED");
        Object[] request = {"factorType", "TERRITORY", "factorCode", "DENY1", "factorValue", "1.1000"};
        assertEquals("E_DENIED", PolicyFixture.code(f.call("agent1", "uw", "rateFactorSave", request)));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("aud1", "uw", "rateFactorSave", request)));
        assertEquals(denied + 2, f.auditCount("uw/rateFactorSave", "DENIED"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM RATE_FACTOR WHERE FACTOR_CODE = 'DENY1'"));
    }
}
