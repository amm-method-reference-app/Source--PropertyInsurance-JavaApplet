package com.pinsure.server.policy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.Connection;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.common.ApiProtocol;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Ledger;

/**
 * Quote, requote, bind, search and get through the policy module on a real Derby database, with the real reinsurance
 * cession that bind triggers. Figures are worked by hand from the seeded rates: the default quote is base 1336.37,
 * tax 40.09, fee 25.00, total 1401.46 (see RatingEngineTest). Every test uses a customer of its own so the
 * multi-policy discount never moves a premium.
 */
public class PolicyModuleTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("policymod");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
        f.t.env.clearFailures();
    }

    @After
    public void clearFailPoints() {
        f.t.env.clearFailures();
        f.setDate(2026, 6, 1);
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private Map<String, Object> freshBody(Object... kv) {
        Map<String, Object> m = f.freshQuoteBody();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Set<String> fieldNames(Map<String, Object> envelope) {
        assertEquals("E_VALIDATION", PolicyFixture.code(envelope));
        Object fields = PolicyFixture.map(envelope.get("error")).get("fields");
        assertNotNull("error should carry the offending fields", fields);
        return new TreeSet<String>(PolicyFixture.map(fields).keySet());
    }

    // ------------------------------------------------------------------ transition table

    @Test
    public void theTransitionTableAllowsOnlyTheDocumentedMoves() {
        assertEquals(Arrays.asList("REFERRED", "DECLINED", "BOUND", "ACTIVE"), PolicyService.nextStatuses("QUOTE"));
        assertEquals(Arrays.asList("QUOTE", "DECLINED"), PolicyService.nextStatuses("REFERRED"));
        assertEquals(Arrays.asList("ACTIVE", "CANCELLED"), PolicyService.nextStatuses("BOUND"));
        assertEquals(Arrays.asList("CANCELLED", "EXPIRED"), PolicyService.nextStatuses("ACTIVE"));
        assertEquals(Arrays.asList("ACTIVE"), PolicyService.nextStatuses("CANCELLED"));
        assertTrue(PolicyService.nextStatuses("DECLINED").isEmpty());
        assertTrue(PolicyService.nextStatuses("EXPIRED").isEmpty());
        assertTrue(PolicyService.nextStatuses("NOSUCH").isEmpty());

        assertTrue(PolicyService.canMove("CANCELLED", "ACTIVE"));
        assertTrue(PolicyService.canMove("QUOTE", "BOUND"));
        assertFalse(PolicyService.canMove("QUOTE", "CANCELLED"));
        assertFalse(PolicyService.canMove("ACTIVE", "BOUND"));
        assertFalse(PolicyService.canMove("ACTIVE", "QUOTE"));
        assertFalse(PolicyService.canMove("CANCELLED", "EXPIRED"));
        assertFalse(PolicyService.canMove("EXPIRED", "ACTIVE"));
        assertFalse(PolicyService.canMove("DECLINED", "QUOTE"));
        assertFalse(PolicyService.canMove(null, "ACTIVE"));
    }

    @Test
    public void aMoveTheTableForbidsIsRefusedAndWritesNothing() throws Exception {
        int id = f.quote(freshBody());
        f.exec("UPDATE POLICY SET STATUS_CODE = 'DECLINED' WHERE POLICY_ID = ?", Integer.valueOf(id));
        long history = f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ?", Integer.valueOf(id));
        Connection c = f.open();
        try {
            Ctx ctx = f.ctx(c, "uw1");
            try {
                PolicyService.moveTo(ctx, id, "ACTIVE", "BIND", "should not happen");
                fail("DECLINED to ACTIVE must be refused");
            } catch (ApiException ex) {
                assertEquals(ApiProtocol.E_STATE, ex.getCode());
                assertEquals("A policy cannot change from DECLINED to ACTIVE.", ex.getMessage());
            }
            c.rollback();
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals("DECLINED", f.statusOf(id));
        assertEquals(history, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ?", Integer.valueOf(id)));
    }

    // ------------------------------------------------------------------ bind

    /**
     * Quota share 30% of base 1336.37 = 400.91. Surplus: insured value 540000, retention 500000, so 40000 is ceded:
     * 1336.37 x 40000 / 540000 = 98.99. Excess of loss 2% of base = 26.73. Together 526.63.
     */
    @Test
    public void bindThroughTheApiActivatesAndWritesInvoiceCommissionLedgerAndCessions() throws Exception {
        int id = f.quote(freshBody());
        int before = f.rowVersion(id);
        Map<String, Object> d = f.bindApi(id);
        Map<String, Object> pol = PolicyFixture.policyOf(d);
        assertEquals("ACTIVE", pol.get("statusCode"));
        assertEquals("agent1", pol.get("boundBy"));
        assertNotNull(pol.get("boundAt"));
        assertEquals("1401.46", pol.get("totalPremium"));
        assertTrue(PolicyFixture.intOf(pol.get("rowVersion")) > before);
        assertEquals("ACTIVE", f.statusOf(id));

        List<Map<String, Object>> inv = f.rows("SELECT INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, STATUS_CODE "
                + "FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(id));
        assertEquals(1, inv.size());
        PolicyFixture.assertMoney("1401.46", inv.get(0).get("amountDue"));
        PolicyFixture.assertMoney("0.00", inv.get(0).get("amountPaid"));
        assertEquals("OPEN", inv.get(0).get("statusCode"));
        assertEquals("2026-06-01", String.valueOf(inv.get(0).get("dueDate")));

        PolicyFixture.assertMoney("1401.46", f.ledger(id, Ledger.PREMIUM_BILLED));

        List<Map<String, Object>> comm = f.rows("SELECT TXN_TYPE, BASIS_AMT, COMMISSION_AMT FROM COMMISSION_TXN "
                + "WHERE POLICY_ID = ?", Integer.valueOf(id));
        assertEquals(1, comm.size());
        assertEquals("NEW", comm.get(0).get("txnType"));
        PolicyFixture.assertMoney("1336.37", comm.get(0).get("basisAmt"));
        PolicyFixture.assertMoney("160.36", comm.get(0).get("commissionAmt"));

        List<Map<String, Object>> cessions = f.rows("SELECT T.TREATY_NO, C.BASIS_AMT, C.CEDED_AMT FROM CESSION C "
                + "JOIN TREATY T ON T.TREATY_ID = C.TREATY_ID WHERE C.POLICY_ID = ? AND C.CESSION_TYPE = 'PREMIUM' "
                + "ORDER BY T.TREATY_NO", Integer.valueOf(id));
        assertEquals(3, cessions.size());
        assertEquals("TR-QS-01", cessions.get(0).get("treatyNo"));
        PolicyFixture.assertMoney("400.91", cessions.get(0).get("cededAmt"));
        assertEquals("TR-SP-01", cessions.get(1).get("treatyNo"));
        PolicyFixture.assertMoney("98.99", cessions.get(1).get("cededAmt"));
        assertEquals("TR-XL-01", cessions.get(2).get("treatyNo"));
        PolicyFixture.assertMoney("26.73", cessions.get(2).get("cededAmt"));
        PolicyFixture.assertMoney("1336.37", cessions.get(0).get("basisAmt"));
        PolicyFixture.assertMoney("526.63", f.ledger(id, Ledger.CESSION));

        List<Map<String, Object>> hist = f.rows("SELECT EVENT_TYPE, FROM_STATUS, TO_STATUS, USERNAME FROM POLICY_HISTORY "
                + "WHERE POLICY_ID = ? ORDER BY HISTORY_ID", Integer.valueOf(id));
        assertEquals(2, hist.size());
        assertEquals("QUOTE", hist.get(0).get("eventType"));
        assertEquals("BIND", hist.get(1).get("eventType"));
        assertEquals("QUOTE", hist.get(1).get("fromStatus"));
        assertEquals("ACTIVE", hist.get(1).get("toStatus"));
        assertEquals("agent1", hist.get(1).get("username"));

        assertEquals(1, f.auditFor("policy/bind", "SUCCESS", id));
        assertEquals(1, f.auditFor("billing/schedule", "SUCCESS", id));
        assertEquals(1, f.auditFor("comm/record", "SUCCESS", id));
    }

    @Test
    public void aQuoteWithAFutureEffectiveDateIsBoundNotActive() throws Exception {
        int id = f.quote(freshBody("effectiveDate", "2026-07-01"));
        Map<String, Object> pol = PolicyFixture.policyOf(f.bindApi(id));
        assertEquals("BOUND", pol.get("statusCode"));
        assertEquals("BOUND", f.statusOf(id));
        List<Map<String, Object>> inv = f.rows("SELECT DUE_DATE FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(id));
        assertEquals(1, inv.size());
        assertEquals("2026-07-01", String.valueOf(inv.get(0).get("dueDate")));
    }

    @Test
    public void bindWithAStaleRowVersionIsAConflictAndChangesNothing() throws Exception {
        int id = f.quote(freshBody());
        int stale = f.rowVersion(id);
        // A requote bumps the row version, so the version the caller holds is now stale.
        f.ok("agent1", "policy", "requote", "policyId", Integer.valueOf(id), "rowVersion", Integer.valueOf(stale),
                "deductible", Integer.valueOf(2500));
        long failures = f.auditCount("policy/bind", "FAILURE");
        Map<String, Object> env = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(id), "rowVersion",
                Integer.valueOf(stale));
        assertEquals("E_CONFLICT", PolicyFixture.code(env));
        assertEquals("QUOTE", f.statusOf(id));
        assertEquals(0, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(failures + 1, f.auditCount("policy/bind", "FAILURE"));
        // The current version binds.
        f.bindApi(id);
        assertEquals("ACTIVE", f.statusOf(id));
    }

    @Test
    public void onlyAQuoteCanBeBound() throws Exception {
        int active = f.freshActivePolicy();
        Map<String, Object> env = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(active), "rowVersion",
                Integer.valueOf(f.rowVersion(active)));
        assertEquals("E_STATE", PolicyFixture.code(env));
        assertEquals("Only a quote can be bound.", PolicyFixture.message(env));

        int referred = f.quote(f.freshQuoteBody(700, props("protectionClass", Integer.valueOf(9))));
        assertEquals("REFERRED", f.statusOf(referred));
        Map<String, Object> env2 = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(referred),
                "rowVersion", Integer.valueOf(f.rowVersion(referred)));
        assertEquals("E_STATE", PolicyFixture.code(env2));
        assertEquals("REFERRED", f.statusOf(referred));

        int declined = f.quote(f.freshQuoteBody(549, null));
        assertEquals("DECLINED", f.statusOf(declined));
        Map<String, Object> env3 = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(declined),
                "rowVersion", Integer.valueOf(f.rowVersion(declined)));
        assertEquals("E_STATE", PolicyFixture.code(env3));
        assertEquals("DECLINED", f.statusOf(declined));
        assertEquals(0, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID IN (?, ?)", Integer.valueOf(referred),
                Integer.valueOf(declined)));
    }

    @Test
    public void bindValidatesItsInput() {
        Map<String, Object> missing = f.call("agent1", "policy", "bind");
        Set<String> names = fieldNames(missing);
        assertTrue(names.contains("policyId"));
        assertTrue(names.contains("rowVersion"));
        Map<String, Object> absent = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(987654), "rowVersion",
                Integer.valueOf(1));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(absent));
    }

    @Test
    public void aMoratoriumRefusesBindUntilItIsLifted() throws Exception {
        // Territory CO2 is used only here, so no other test sees this moratorium.
        Map<String, Object> created = f.ok("uw1", "uw", "moratoriumCreate", "stateCode", "CO", "territoryCode", "CO2",
                "policyType", "HO3", "reasonText", "Synthetic wildfire pause", "effectiveDate", "2026-01-01", "endDate",
                "2027-12-31");
        int moratoriumId = PolicyFixture.intOf(PolicyFixture.map(created.get("moratorium")).get("moratoriumId"));
        int id = f.quote(f.freshQuoteBody(700, props("territoryCode", "CO2")));
        assertEquals("QUOTE", f.statusOf(id));
        Map<String, Object> ws = PolicyFixture.map(f.ok("agent1", "policy", "ratePreview", "customerId",
                f.scalar("SELECT CUSTOMER_ID FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(id)), "propertyId",
                f.scalar("SELECT PROPERTY_ID FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(id)), "agentId",
                Integer.valueOf(f.agentId), "policyType", "HO3", "termMonths", Integer.valueOf(12), "effectiveDate",
                "2026-06-01", "deductible", Integer.valueOf(1000), "paymentPlanCode", "ANNUAL", "coverages",
                PolicyFixture.defaultCoverages()).get("worksheet"));
        assertNotNull("the worksheet reports the moratorium", ws.get("moratorium"));

        long failures = f.auditCount("policy/bind", "FAILURE");
        Map<String, Object> env = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(id), "rowVersion",
                Integer.valueOf(f.rowVersion(id)));
        assertEquals("E_MORATORIUM", PolicyFixture.code(env));
        assertTrue(PolicyFixture.message(env), PolicyFixture.message(env).contains("Synthetic wildfire pause"));
        assertEquals("QUOTE", f.statusOf(id));
        assertEquals(0, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(failures + 1, f.auditCount("policy/bind", "FAILURE"));

        f.ok("uw1", "uw", "moratoriumLift", "moratoriumId", Integer.valueOf(moratoriumId));
        f.bindApi(id);
        assertEquals("ACTIVE", f.statusOf(id));
    }

    @Test
    public void aReferralApprovedByTheUnderwriterLetsTheQuoteBind() throws Exception {
        int id = f.quote(f.freshQuoteBody(700, props("protectionClass", Integer.valueOf(9))));
        assertEquals("REFERRED", f.statusOf(id));
        Object referralId = f.scalar("SELECT REFERRAL_ID FROM UW_REFERRAL WHERE POLICY_ID = ?", Integer.valueOf(id));
        f.ok("uw1", "uw", "decide", "referralId", referralId, "decision", "APPROVED", "note", "Fire station added nearby");
        assertEquals("QUOTE", f.statusOf(id));
        f.bindApi(id);
        assertEquals("ACTIVE", f.statusOf(id));
        // The approval, not a re-rate to a clean quote, is what allowed it: the same reason is still there.
        assertEquals("APPROVED", f.scalar("SELECT STATUS_CODE FROM UW_REFERRAL WHERE POLICY_ID = ?", Integer.valueOf(id)));
    }

    @Test
    public void bindFailsAsOneUnitWhenSomethingBreaksAfterTheInvoicesAreWritten() throws Exception {
        int id = f.quote(freshBody());
        int version = f.rowVersion(id);
        long failures = f.auditCount("policy/bind", "FAILURE");
        f.t.env.injectFailure("policy.bind.afterInvoices");
        Map<String, Object> env;
        try {
            env = f.call("agent1", "policy", "bind", "policyId", Integer.valueOf(id), "rowVersion",
                    Integer.valueOf(version));
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals("E_INTERNAL", PolicyFixture.code(env));
        assertEquals("QUOTE", f.statusOf(id));
        assertEquals(version, f.rowVersion(id));
        assertNull(f.scalar("SELECT BOUND_AT FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM COMMISSION_TXN WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(0, f.auditFor("policy/bind", "SUCCESS", id));
        assertEquals(0, f.auditFor("billing/schedule", "SUCCESS", id));
        assertEquals(failures + 1, f.auditCount("policy/bind", "FAILURE"));
        // The failure left nothing behind, so the same request now works and creates exactly one invoice.
        f.bindApi(id);
        assertEquals("ACTIVE", f.statusOf(id));
        assertEquals(1, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", Integer.valueOf(id)));
    }

    // ------------------------------------------------------------------ requote

    /**
     * Deductible 2500 changes the factor to 0.90, so the product is 0.88445 x 0.90 = 0.796005. Lines: DWELL 840.58,
     * OTHSTR 29.42, PERSPROP 231.16, LOSSUSE 33.62, LIAB 67.25, MEDPAY 0.70 = 1202.73; tax 36.08; total 1263.81.
     */
    @Test
    public void requoteReratesKeepsTheOtherFieldsAndBumpsTheVersion() throws Exception {
        int id = f.quote(freshBody());
        int version = f.rowVersion(id);
        Map<String, Object> d = f.ok("agent1", "policy", "requote", "policyId", Integer.valueOf(id), "rowVersion",
                Integer.valueOf(version), "deductible", Integer.valueOf(2500));
        Map<String, Object> pol = PolicyFixture.policyOf(d);
        assertEquals("QUOTE", pol.get("statusCode"));
        assertEquals("2500.00", pol.get("deductibleAmt"));
        assertEquals("1202.73", pol.get("basePremium"));
        assertEquals("36.08", pol.get("taxAmt"));
        assertEquals("1263.81", pol.get("totalPremium"));
        assertEquals("HO3", pol.get("policyType"));
        assertEquals("ANNUAL", pol.get("paymentPlanCode"));
        Map<String, Object> ws = PolicyFixture.map(d.get("worksheet"));
        Map<String, Object> ded = PolicyFixture.map(PolicyFixture.map(ws.get("factors")).get("DEDUCTIBLE"));
        assertEquals("D2500", ded.get("code"));
        assertEquals("0.9000", ded.get("value"));
        assertEquals("0.796005", ws.get("factorProduct"));
        assertTrue(PolicyFixture.intOf(pol.get("rowVersion")) > version);
        assertEquals(6, f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(1, f.auditFor("policy/requote", "SUCCESS", id));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'REQUOTE'",
                Integer.valueOf(id)));
    }

    @Test
    public void requoteMovesBetweenQuoteAndReferredWithTheNewCoverages() throws Exception {
        int id = f.quote(freshBody());
        // Dwelling 239999 is below 80% of the 300000 replacement value, so the quote is referred.
        f.ok("agent1", "policy", "requote", "policyId", Integer.valueOf(id), "rowVersion",
                Integer.valueOf(f.rowVersion(id)), "coverages", PolicyFixture.coverages("DWELL", "239999.00"));
        assertEquals("REFERRED", f.statusOf(id));
        List<Map<String, Object>> refs = f.rows("SELECT REASON_CODE, STATUS_CODE FROM UW_REFERRAL WHERE POLICY_ID = ?",
                Integer.valueOf(id));
        assertEquals(1, refs.size());
        assertEquals("ITV", refs.get(0).get("reasonCode"));
        assertEquals("PENDING", refs.get(0).get("statusCode"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", Integer.valueOf(id)));

        // Back to the full coverage set: the pending referral is replaced by none and the quote is a QUOTE again.
        f.ok("agent1", "policy", "requote", "policyId", Integer.valueOf(id), "rowVersion",
                Integer.valueOf(f.rowVersion(id)), "coverages", PolicyFixture.defaultCoverages());
        assertEquals("QUOTE", f.statusOf(id));
        assertEquals(0, f.count("SELECT COUNT(*) FROM UW_REFERRAL WHERE POLICY_ID = ?", Integer.valueOf(id)));
        assertEquals(6, f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", Integer.valueOf(id)));
    }

    @Test
    public void requoteRefusesAnInForcePolicyAndMissingFields() throws Exception {
        int active = f.freshActivePolicy();
        Map<String, Object> env = f.call("agent1", "policy", "requote", "policyId", Integer.valueOf(active), "rowVersion",
                Integer.valueOf(f.rowVersion(active)), "deductible", Integer.valueOf(500));
        assertEquals("E_STATE", PolicyFixture.code(env));
        assertEquals("ACTIVE", f.statusOf(active));

        int quote = f.quote(freshBody());
        Set<String> names = fieldNames(f.call("agent1", "policy", "requote", "policyId", Integer.valueOf(quote)));
        assertTrue(names.contains("rowVersion"));
        Map<String, Object> badDeductible = f.call("agent1", "policy", "requote", "policyId", Integer.valueOf(quote),
                "rowVersion", Integer.valueOf(f.rowVersion(quote)), "deductible", Integer.valueOf(750));
        assertTrue(fieldNames(badDeductible).contains("deductible"));
        assertEquals("QUOTE", f.statusOf(quote));
    }

    // ------------------------------------------------------------------ authorization

    @Test
    public void callsWithoutThePermissionAreDeniedAndAudited() throws Exception {
        int active = f.freshActivePolicy();
        long denied = f.auditCount("policy/cancel", "DENIED");
        Map<String, Object> cancel = f.call("agent1", "policy", "cancel", "policyId", Integer.valueOf(active),
                "effectiveDate", "2026-12-01", "reason", "Agent has no cancel right");
        assertEquals("E_DENIED", PolicyFixture.code(cancel));
        assertEquals(denied + 1, f.auditCount("policy/cancel", "DENIED"));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'policy/cancel' AND OUTCOME = 'DENIED' "
                + "AND DETAIL = 'missing permission POLICY_CANCEL'") >= 1);
        assertEquals("ACTIVE", f.statusOf(active));

        Map<String, Object> quote = f.callMap("bill1", "policy", "quote", f.quoteBody());
        assertEquals("E_DENIED", PolicyFixture.code(quote));
        Map<String, Object> bind = f.call("aud1", "policy", "bind", "policyId", Integer.valueOf(active), "rowVersion",
                Integer.valueOf(1));
        assertEquals("E_DENIED", PolicyFixture.code(bind));
        Map<String, Object> reinstate = f.call("agent1", "policy", "reinstate", "policyId", Integer.valueOf(active),
                "reason", "nope");
        assertEquals("E_DENIED", PolicyFixture.code(reinstate));
        Map<String, Object> renew = f.call("bill1", "policy", "renew", "policyId", Integer.valueOf(active));
        assertEquals("E_DENIED", PolicyFixture.code(renew));
    }

    @Test
    public void aCallWithoutASessionIsRefused() {
        Map<String, Object> env = f.t.call("policy", "search", "{}", null);
        assertEquals("E_AUTH", PolicyFixture.code(env));
    }

    // ------------------------------------------------------------------ search and get

    @Test
    public void searchFiltersByNumberStatusAndHonoursTheLimit() throws Exception {
        int a = f.quote(freshBody());
        int b = f.quote(f.freshQuoteBody(549, null));
        String noA = (String) f.scalar("SELECT POLICY_NO FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(a));

        Map<String, Object> byNo = f.ok("aud1", "policy", "search", "policyNo", noA);
        List<Object> rows = PolicyFixture.list(byNo.get("rows"));
        assertEquals(1, rows.size());
        Map<String, Object> row = PolicyFixture.map(rows.get(0));
        assertEquals(noA, row.get("policyNo"));
        assertEquals("QUOTE", row.get("status"));
        assertEquals("1401.46", row.get("totalPremium"));
        assertEquals(Boolean.FALSE, byNo.get("truncated"));

        Map<String, Object> declined = f.ok("aud1", "policy", "search", "status", "DECLINED");
        boolean found = false;
        for (Object o : PolicyFixture.list(declined.get("rows"))) {
            assertEquals("DECLINED", PolicyFixture.map(o).get("status"));
            found = found || ((Number) PolicyFixture.map(o).get("policyId")).intValue() == b;
        }
        assertTrue("the declined quote is listed", found);

        Map<String, Object> limited = f.ok("aud1", "policy", "search", "limit", Integer.valueOf(1));
        assertEquals(1, PolicyFixture.list(limited.get("rows")).size());
        assertEquals(Boolean.TRUE, limited.get("truncated"));

        Map<String, Object> bad = f.call("aud1", "policy", "search", "status", "BOGUS");
        assertTrue(fieldNames(bad).contains("status"));
    }

    @Test
    public void getReturnsEverythingAboutThePolicyAndOmitsTheRatingDetail() throws Exception {
        int id = f.freshActivePolicy();
        Map<String, Object> d = f.ok("aud1", "policy", "get", "policyId", Integer.valueOf(id));
        for (String key : new String[] {"policy", "property", "coverages", "history", "endorsements", "referrals",
                "invoices", "claims", "allowedActions"}) {
            assertTrue("missing " + key, d.containsKey(key));
        }
        Map<String, Object> pol = PolicyFixture.policyOf(d);
        assertFalse("the stored rating detail is not part of the policy row", pol.containsKey("ratingDetail"));
        assertEquals("ACTIVE", pol.get("statusCode"));
        assertEquals("Test Agency One", pol.get("agentName"));
        assertEquals("Pat", String.valueOf(pol.get("customerName")).substring(0, 3));
        assertEquals(6, PolicyFixture.list(d.get("coverages")).size());
        List<Object> invoices = PolicyFixture.list(d.get("invoices"));
        assertEquals(1, invoices.size());
        assertEquals("1401.46", PolicyFixture.map(invoices.get(0)).get("amountDue"));
        assertFalse(PolicyFixture.list(d.get("history")).isEmpty());
        assertTrue(PolicyFixture.list(d.get("allowedActions")).isEmpty());

        Map<String, Object> missing = f.call("aud1", "policy", "get", "policyId", Integer.valueOf(987654));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(missing));
        assertTrue(fieldNames(f.call("aud1", "policy", "get")).contains("policyId"));
    }

    @Test
    public void allowedActionsFollowTheStatusAndThePermissionsOfTheCaller() throws Exception {
        int quote = f.quote(freshBody());
        List<Object> forAgent = PolicyFixture.list(f.ok("agent1", "policy", "get", "policyId", Integer.valueOf(quote))
                .get("allowedActions"));
        assertTrue(forAgent.contains("requote"));
        assertTrue(forAgent.contains("bind"));
        assertFalse(forAgent.contains("cancel"));

        int active = f.freshActivePolicy();
        List<Object> agentActive = PolicyFixture.list(f.ok("agent1", "policy", "get", "policyId",
                Integer.valueOf(active)).get("allowedActions"));
        assertTrue(agentActive.contains("endorse"));
        assertTrue(agentActive.contains("renew"));
        assertFalse("an agent cannot cancel", agentActive.contains("cancel"));
        assertFalse(agentActive.contains("bind"));
        List<Object> uwActive = PolicyFixture.list(f.ok("uw1", "policy", "get", "policyId", Integer.valueOf(active))
                .get("allowedActions"));
        assertTrue(uwActive.contains("cancel"));
        assertTrue(uwActive.contains("endorse"));
        assertFalse(uwActive.contains("reinstate"));
    }
}
