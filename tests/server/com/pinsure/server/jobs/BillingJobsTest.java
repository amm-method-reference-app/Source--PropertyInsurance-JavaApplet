package com.pinsure.server.jobs;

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

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.ApiException;
import com.pinsure.server.Db;
import com.pinsure.server.Job;
import com.pinsure.server.Users;
import com.pinsure.server.policy.PolicyFixture;

/**
 * RENEWAL, EXPIRATION and PAYMENT, driven the way the job runner drives them: {@code select} once, then {@code process}
 * for each item in its own transaction (commit when it succeeds, rollback when it throws). Every test starts on a new
 * database, so a run only ever sees the policies of that test. The clock is fixed at 2026-06-01 09:00 and is moved by
 * hand; the default policy takes effect on 2026-06-01 and expires on 2027-06-01.
 */
public class BillingJobsTest {
    private PolicyFixture f;
    private Exception lastFailure;

    @Before
    public void setUp() throws Exception {
        f = PolicyFixture.create("billjobs");
        lastFailure = null;
    }

    // ------------------------------------------------------------------ helpers

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private List<Object> select(Job job) throws Exception {
        Connection c = f.open();
        try {
            List<Object> items = job.select(f.ctx(c, "batch"));
            c.commit();
            return items;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** One select, then one transaction per item. Returns {read, ok, failed}; the last failure is kept. */
    private int[] run(Job job) throws Exception {
        List<Object> items = select(job);
        int ok = 0;
        int failed = 0;
        lastFailure = null;
        for (int i = 0; i < items.size(); i++) {
            Connection c = f.open();
            try {
                job.process(f.ctx(c, "batch"), items.get(i));
                c.commit();
                ok++;
            } catch (Exception ex) {
                Db.rollbackQuietly(c);
                failed++;
                lastFailure = ex;
            } finally {
                Db.closeQuietly(c);
            }
        }
        return new int[] { items.size(), ok, failed };
    }

    /** Processes one item in its own committed transaction; exceptions reach the caller (after a rollback). */
    private void process(Job job, Object item) throws Exception {
        Connection c = f.open();
        try {
            job.process(f.ctx(c, "batch"), item);
            c.commit();
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
    }

    private static void assertRun(int[] actual, int read, int ok, int failed) {
        assertEquals("items read", read, actual[0]);
        assertEquals("items ok", ok, actual[1]);
        assertEquals("items failed", failed, actual[2]);
    }

    private int active() throws Exception {
        return f.billedPolicy("ANNUAL", null, 12);
    }

    private int policyFor(int agentId) throws Exception {
        Map<String, Object> m = f.freshQuoteBody();
        m.put("agentId", n(agentId));
        int id = f.quote(m);
        f.bindDirect(id);
        return id;
    }

    private Map<String, Object> pol(int id) throws Exception {
        return f.row("SELECT * FROM POLICY WHERE POLICY_ID = ?", n(id));
    }

    private int renewalOf(int id) throws Exception {
        assertEquals("renewals of policy " + id, 1, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id)));
        return ((Number) f.scalar("SELECT POLICY_ID FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id))).intValue();
    }

    private String policyNo(int id) throws Exception {
        return f.policyNo(id);
    }

    private void addUser(String username, String email, String role) throws Exception {
        Connection c = f.open();
        try {
            Users.create(c, f.t.clock.now(), username, username + " (test)", email, Arrays.asList(role), PolicyFixture.PW,
                    1000, false);
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
    }

    private void disableUser(String username) throws Exception {
        f.exec("UPDATE APP_USER SET STATUS_CODE = 'DISABLED' WHERE USERNAME = ?", username);
    }

    private void setConfig(String key, String value) throws Exception {
        f.exec("UPDATE APP_CONFIG SET CONFIG_VALUE = ? WHERE CONFIG_KEY = ?", value, key);
    }

    private List<Map<String, Object>> tasks() throws Exception {
        return f.rows("SELECT * FROM TASK ORDER BY TASK_ID");
    }

    private int invoiceId(int policyId, int installment) throws Exception {
        return ((Number) f.scalar("SELECT INVOICE_ID FROM INVOICE WHERE POLICY_ID = ? AND INSTALLMENT_NO = ?", n(policyId),
                n(installment))).intValue();
    }

    private Map<String, Object> invoice(int invoiceId) throws Exception {
        return f.row("SELECT * FROM INVOICE WHERE INVOICE_ID = ?", n(invoiceId));
    }

    private String auditDetail(String action, Object entityId) throws Exception {
        return (String) f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = ? AND ENTITY_ID = ? AND OUTCOME = 'SUCCESS'",
                action, String.valueOf(entityId));
    }

    private long historyCount(int policyId, String eventType) throws Exception {
        return f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = ?", n(policyId), eventType);
    }

    private void assertIds(List<Object> actual, Object... expected) {
        assertEquals(Arrays.asList(expected).toString(), actual.toString());
    }

    // ------------------------------------------------------------------ job identity

    @Test
    public void theJobsAnswerToTheNamesTheContractGives() {
        assertEquals("RENEWAL", new RenewalJob().name());
        assertEquals("EXPIRATION", new ExpirationJob().name());
        assertEquals("PAYMENT", new PaymentJob().name());
        assertTrue(new RenewalJob().description().length() > 0);
        assertTrue(new ExpirationJob().description().length() > 0);
        assertTrue(new PaymentJob().description().length() > 0);
    }

    // ------------------------------------------------------------------ renewal: selection

    @Test
    public void theRenewalWindowOpensSixtyDaysBeforeExpirationAndClosesWhenThePolicyHasExpired() throws Exception {
        int id = active();
        Job job = new RenewalJob();
        f.setDate(2027, 4, 1);
        assertEquals(0, select(job).size());
        f.setDate(2027, 4, 2);
        assertIds(select(job), n(id));
        f.setDate(2027, 6, 1);
        assertIds(select(job), n(id));
        f.setDate(2027, 6, 2);
        assertEquals("a policy past its expiration is left to the expiration job", 0, select(job).size());
    }

    @Test
    public void theLeadTimeIsReadFromTheConfigurationOnEachRun() throws Exception {
        int id = active();
        Job job = new RenewalJob();
        setConfig("RENEWAL_LEAD_DAYS", "10");
        f.setDate(2027, 4, 2);
        assertEquals(0, select(job).size());
        f.setDate(2027, 5, 21);
        assertEquals(0, select(job).size());
        f.setDate(2027, 5, 22);
        assertIds(select(job), n(id));
        setConfig("RENEWAL_LEAD_DAYS", "90");
        f.setDate(2027, 3, 3);
        assertIds(select(job), n(id));
        f.setDate(2027, 3, 2);
        assertEquals(0, select(job).size());
    }

    @Test
    public void onlyActivePoliciesWithoutAnotherRenewalAreSelected() throws Exception {
        Job job = new RenewalJob();
        int cancelled = active();
        f.exec("UPDATE POLICY SET STATUS_CODE = 'CANCELLED' WHERE POLICY_ID = ?", n(cancelled));
        int quote = f.quote(f.freshQuoteBody());
        int viaApi = active();
        f.ok("agent1", "policy", "renew", "policyId", n(viaApi));
        int plain = active();
        f.setDate(2027, 4, 2);
        List<Object> items = select(job);
        assertIds(items, n(plain));
        assertTrue(quote != plain && cancelled != plain);
    }

    @Test
    public void aCancelledRenewalDoesNotStopTheNextOneButADeclinedOneDoes() throws Exception {
        Job job = new RenewalJob();
        int first = active();
        int second = active();
        f.ok("agent1", "policy", "renew", "policyId", n(first));
        f.ok("agent1", "policy", "renew", "policyId", n(second));
        f.exec("UPDATE POLICY SET STATUS_CODE = 'CANCELLED' WHERE PRIOR_POLICY_ID = ?", n(first));
        f.exec("UPDATE POLICY SET STATUS_CODE = 'DECLINED' WHERE PRIOR_POLICY_ID = ?", n(second));
        f.setDate(2027, 4, 2);
        assertIds(select(job), n(first));
    }

    // ------------------------------------------------------------------ renewal: process

    @Test
    public void aPolicyInTheWindowGetsAnOfferedRenewalLinkedToIt() throws Exception {
        int id = active();
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        int renewalId = renewalOf(id);
        Map<String, Object> old = pol(id);
        Map<String, Object> ren = pol(renewalId);
        assertEquals("ACTIVE", old.get("statusCode"));
        assertEquals("QUOTE", ren.get("statusCode"));
        assertEquals("OFFERED", ren.get("renewalStatus"));
        assertEquals(n(id), ren.get("priorPolicyId"));
        assertEquals(1, PolicyFixture.intOf(ren.get("renewalCount")));
        assertEquals("2027-06-01", String.valueOf(ren.get("effectiveDate")));
        assertEquals("2028-06-01", String.valueOf(ren.get("expirationDate")));
        assertEquals(old.get("policyType"), ren.get("policyType"));
        assertEquals(old.get("customerId"), ren.get("customerId"));
        assertEquals(old.get("agentId"), ren.get("agentId"));
        assertEquals(old.get("paymentPlanCode"), ren.get("paymentPlanCode"));
        assertEquals(0, ((java.math.BigDecimal) old.get("totalPremium")).compareTo((java.math.BigDecimal) ren.get("totalPremium")));
        assertEquals(f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", n(id)),
                f.count("SELECT COUNT(*) FROM POLICY_COVERAGE WHERE POLICY_ID = ?", n(renewalId)));
        assertEquals(0, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", n(renewalId)));
        assertEquals("batch", ren.get("createdBy"));
    }

    @Test
    public void theRenewalIsAuditedAsTheBatchUserAndGetsAFollowUpTask() throws Exception {
        int id = active();
        f.setDate(2027, 4, 2);
        run(new RenewalJob());
        int renewalId = renewalOf(id);
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'policy/renew' AND ENTITY_ID = ? AND "
                + "USERNAME = 'batch' AND OUTCOME = 'SUCCESS'", String.valueOf(id)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'policy/renewal' AND ENTITY_ID = ? AND "
                + "USERNAME = 'batch'", String.valueOf(renewalId)));
        assertEquals("renewal offered", auditDetail("policy/offer", renewalId));
        assertEquals("renewal of " + policyNo(id) + " created, task for uw1", auditDetail("job/renewal", renewalId));
        assertEquals(1, historyCount(renewalId, "RENEWAL"));
        List<Map<String, Object>> tasks = tasks();
        assertEquals(1, tasks.size());
        Map<String, Object> t = tasks.get(0);
        assertEquals("TASK", t.get("taskKind"));
        assertEquals("Renewal offered: " + policyNo(id), t.get("title"));
        assertEquals("uw1", t.get("assignedTo"));
        assertEquals("NORMAL", t.get("priority"));
        assertEquals("OPEN", t.get("statusCode"));
        assertEquals("POLICY", t.get("entityType"));
        assertEquals(n(renewalId), t.get("entityId"));
        assertEquals("2027-04-09", String.valueOf(t.get("dueDate")));
        assertEquals("batch", t.get("createdBy"));
        assertEquals("Renewal " + policyNo(renewalId) + " of " + policyNo(id) + " is QUOTE, total "
                + PolicyFixture.policyOf(f.ok("agent1", "policy", "get", "policyId", n(renewalId))).get("totalPremium")
                + ", effective 2027-06-01.", t.get("description"));
    }

    @Test
    public void theTaskGoesToTheAgentsOwnUserWhenTheUsernameIsTheAgentCode() throws Exception {
        addUser("ag1", null, "AGENT");
        int id = active();
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        assertEquals("ag1", tasks().get(0).get("assignedTo"));
        assertEquals("renewal of " + policyNo(id) + " created, task for ag1", auditDetail("job/renewal", renewalOf(id)));
    }

    @Test
    public void theTaskGoesToTheUserWhoseEmailMatchesTheAgentWhenNoUsernameDoes() throws Exception {
        int agent2 = f.addAgent("AG2");
        addUser("broker2", "AG2@Example.Test", "AGENT");
        policyFor(agent2);
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        assertEquals("broker2", tasks().get(0).get("assignedTo"));
    }

    @Test
    public void aDisabledAgentUserOrOneWithoutTheAgentRoleIsNotChosen() throws Exception {
        addUser("ag1", null, "AGENT");
        disableUser("ag1");
        active();
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        assertEquals("uw1", tasks().get(0).get("assignedTo"));

        PolicyFixture g = PolicyFixture.create("billjobs2");
        g.t.user("ag1", PolicyFixture.PW, false, "BILLING");
        g.billedPolicy("ANNUAL", null, 12);
        g.setDate(2027, 4, 2);
        Connection c = g.open();
        try {
            List<Object> items = new RenewalJob().select(g.ctx(c, "batch"));
            assertEquals(1, items.size());
            new RenewalJob().process(g.ctx(c, "batch"), items.get(0));
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals("uw1", g.row("SELECT ASSIGNED_TO FROM TASK").get("assignedTo"));
    }

    @Test
    public void withNoOneToAssignTheRenewalIsStillCreatedAndTheAuditRowSaysSo() throws Exception {
        disableUser("uw1");
        int id = active();
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        int renewalId = renewalOf(id);
        assertEquals("OFFERED", pol(renewalId).get("renewalStatus"));
        assertEquals(0, tasks().size());
        assertEquals("renewal of " + policyNo(id) + " created, nobody to assign the follow-up task to",
                auditDetail("job/renewal", renewalId));
    }

    @Test
    public void aReferredRenewalIsOfferedWithItsReferralsAndAHighPriorityTask() throws Exception {
        int id = active();
        f.exec("UPDATE PROPERTY SET PRIOR_CLAIMS_5YR = 3 WHERE PROPERTY_ID = (SELECT PROPERTY_ID FROM POLICY WHERE POLICY_ID = ?)",
                n(id));
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        int renewalId = renewalOf(id);
        Map<String, Object> ren = pol(renewalId);
        assertEquals("REFERRED", ren.get("statusCode"));
        assertEquals("OFFERED", ren.get("renewalStatus"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM UW_REFERRAL WHERE POLICY_ID = ? AND REASON_CODE = 'CLAIMS' AND "
                + "STATUS_CODE = 'PENDING'", n(renewalId)));
        Map<String, Object> t = tasks().get(0);
        assertEquals("HIGH", t.get("priority"));
        assertEquals("Renewal needs attention: " + policyNo(id), t.get("title"));
        assertTrue(String.valueOf(t.get("description")).indexOf(" is REFERRED, total ") > 0);
    }

    @Test
    public void aDeclinedRenewalIsNotOfferedAndIsNotCreatedAgainOnTheNextRun() throws Exception {
        int id = active();
        f.exec("UPDATE CUSTOMER SET CREDIT_SCORE = 500 WHERE CUSTOMER_ID = (SELECT CUSTOMER_ID FROM POLICY WHERE POLICY_ID = ?)",
                n(id));
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        int renewalId = renewalOf(id);
        Map<String, Object> ren = pol(renewalId);
        assertEquals("DECLINED", ren.get("statusCode"));
        assertNull(ren.get("renewalStatus"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'policy/offer'"));
        Map<String, Object> t = tasks().get(0);
        assertEquals("HIGH", t.get("priority"));
        assertEquals("Renewal needs attention: " + policyNo(id), t.get("title"));
        assertRun(run(new RenewalJob()), 0, 0, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id)));
        assertEquals(1, tasks().size());
    }

    @Test
    public void aSecondRunFindsNothingToDo() throws Exception {
        int id = active();
        int other = active();
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 2, 2, 0);
        long policies = f.count("SELECT COUNT(*) FROM POLICY");
        long audits = f.count("SELECT COUNT(*) FROM AUDIT_LOG");
        assertRun(run(new RenewalJob()), 0, 0, 0);
        assertEquals(policies, f.count("SELECT COUNT(*) FROM POLICY"));
        assertEquals(audits, f.count("SELECT COUNT(*) FROM AUDIT_LOG"));
        assertEquals(2, tasks().size());
        assertTrue(renewalOf(id) != renewalOf(other));
    }

    @Test
    public void anItemThatNoLongerQualifiesIsIgnoredWhenItIsProcessed() throws Exception {
        Job job = new RenewalJob();
        int cancelled = active();
        int renewed = active();
        f.ok("agent1", "policy", "renew", "policyId", n(renewed));
        f.exec("UPDATE POLICY SET STATUS_CODE = 'CANCELLED' WHERE POLICY_ID = ?", n(cancelled));
        long policies = f.count("SELECT COUNT(*) FROM POLICY");
        process(job, n(cancelled));
        process(job, n(renewed));
        assertEquals(policies, f.count("SELECT COUNT(*) FROM POLICY"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(cancelled)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(renewed)));
        assertEquals(0, tasks().size());
        try {
            process(job, n(987654));
            fail("an unknown policy cannot be renewed");
        } catch (ApiException ex) {
            assertEquals("E_NOT_FOUND", ex.getCode());
        }
    }

    @Test
    public void aFailureAfterTheQuoteRollsBackTheWholeItemAndTheNextRunSucceeds() throws Exception {
        int id = active();
        int version = f.rowVersion(id);
        long audits = f.count("SELECT COUNT(*) FROM AUDIT_LOG");
        f.setDate(2027, 4, 2);
        long auditsLater = f.count("SELECT COUNT(*) FROM AUDIT_LOG");
        f.t.env.injectFailure("job.renewal.afterQuote");
        try {
            assertRun(run(new RenewalJob()), 1, 0, 1);
        } finally {
            f.t.env.clearFailures();
        }
        assertTrue(lastFailure instanceof IllegalStateException);
        assertEquals("Injected failure at job.renewal.afterQuote", lastFailure.getMessage());
        assertEquals(0, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(id)));
        assertEquals(0, tasks().size());
        assertEquals(version, f.rowVersion(id));
        assertEquals(auditsLater, f.count("SELECT COUNT(*) FROM AUDIT_LOG"));
        assertEquals(audits, auditsLater);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        assertEquals("OFFERED", pol(renewalOf(id)).get("renewalStatus"));
        assertEquals(1, tasks().size());
    }

    // ------------------------------------------------------------------ expiration

    @Test
    public void aBoundPolicyBecomesActiveOnItsEffectiveDay() throws Exception {
        Map<String, Object> m = f.freshQuoteBody();
        m.put("effectiveDate", "2026-07-01");
        int id = f.quote(m);
        f.bindDirect(id);
        assertEquals("BOUND", f.statusOf(id));
        Job job = new ExpirationJob();
        f.setDate(2026, 6, 30);
        assertEquals(0, select(job).size());
        f.setDate(2026, 7, 1);
        assertIds(select(job), "ACTIVATE:" + id);
        assertRun(run(job), 1, 1, 0);
        assertEquals("ACTIVE", f.statusOf(id));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'ACTIVATE' AND "
                + "FROM_STATUS = 'BOUND' AND TO_STATUS = 'ACTIVE' AND USERNAME = 'batch' AND NOTE_TEXT = 'effective date "
                + "reached'", n(id)));
        assertEquals("BOUND to ACTIVE: effective date reached", auditDetail("policy/activate", id));
        assertRun(run(job), 0, 0, 0);
        assertEquals(1, historyCount(id, "ACTIVATE"));
    }

    @Test
    public void anActivePolicyExpiresTheDayAfterItsExpirationDate() throws Exception {
        int id = active();
        Job job = new ExpirationJob();
        f.setDate(2027, 6, 1);
        assertEquals("on the expiration date itself the policy is still in force", 0, select(job).size());
        f.setDate(2027, 6, 2);
        assertIds(select(job), "EXPIRE:" + id);
        assertRun(run(job), 1, 1, 0);
        assertEquals("EXPIRED", f.statusOf(id));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'EXPIRE' AND "
                + "FROM_STATUS = 'ACTIVE' AND TO_STATUS = 'EXPIRED' AND USERNAME = 'batch'", n(id)));
        assertEquals("ACTIVE to EXPIRED: expiration date passed", auditDetail("policy/expire", id));
        assertRun(run(job), 0, 0, 0);
        assertEquals(1, historyCount(id, "EXPIRE"));
    }

    @Test
    public void expiringAPolicyDoesNotTouchItsBillingRecords() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        java.math.BigDecimal billed = f.ledger(id, "PREMIUM_BILLED");
        long invoices = f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", n(id));
        f.setDate(2027, 6, 2);
        assertRun(run(new ExpirationJob()), 1, 1, 0);
        assertEquals("EXPIRED", f.statusOf(id));
        assertEquals(0, billed.compareTo(f.ledger(id, "PREMIUM_BILLED")));
        assertEquals(invoices, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ?", n(id)));
    }

    @Test
    public void aBoundPolicyAlreadyPastItsExpirationIsActivatedAndExpiredInOneItem() throws Exception {
        Map<String, Object> m = f.freshQuoteBody();
        m.put("effectiveDate", "2026-07-01");
        m.put("termMonths", n(6));
        int id = f.quote(m);
        f.bindDirect(id);
        assertEquals("BOUND", f.statusOf(id));
        f.setDate(2027, 2, 1);
        Job job = new ExpirationJob();
        assertIds(select(job), "ACTIVATE:" + id);
        assertRun(run(job), 1, 1, 0);
        assertEquals("EXPIRED", f.statusOf(id));
        assertEquals(1, historyCount(id, "ACTIVATE"));
        assertEquals(1, historyCount(id, "EXPIRE"));
        assertRun(run(job), 0, 0, 0);
    }

    @Test
    public void anOfferedRenewalLapsesTheDayAfterItsEffectiveDateButOtherQuotesAreLeftAlone() throws Exception {
        int id = active();
        int renewalId = PolicyFixture.intOf(PolicyFixture.policyOf(f.ok("agent1", "policy", "renew", "policyId", n(id)))
                .get("policyId"));
        f.exec("UPDATE POLICY SET RENEWAL_STATUS = 'OFFERED' WHERE POLICY_ID = ?", n(renewalId));
        int plainQuote = f.quote(f.freshQuoteBody());
        Job job = new ExpirationJob();
        f.setDate(2027, 6, 1);
        assertEquals(0, select(job).size());
        f.setDate(2027, 6, 2);
        assertIds(select(job), "LAPSE:" + renewalId, "EXPIRE:" + id);
        assertRun(run(job), 2, 2, 0);
        Map<String, Object> ren = pol(renewalId);
        assertEquals("QUOTE", ren.get("statusCode"));
        assertEquals("LAPSED", ren.get("renewalStatus"));
        assertEquals("EXPIRED", f.statusOf(id));
        assertEquals("QUOTE", f.statusOf(plainQuote));
        assertNull(pol(plainQuote).get("renewalStatus"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM POLICY_HISTORY WHERE POLICY_ID = ? AND EVENT_TYPE = 'LAPSE' AND "
                + "USERNAME = 'batch'", n(renewalId)));
        assertEquals("renewal offer lapsed", auditDetail("policy/lapse", renewalId));
        assertRun(run(job), 0, 0, 0);
        assertEquals("a lapsed offer lets the policy be renewed by hand again", 0,
                f.count("SELECT COUNT(*) FROM POLICY P WHERE P.POLICY_ID = ? AND " + com.pinsure.server.policy.PolicyService.OPEN_RENEWAL_EXISTS,
                        n(id)));
    }

    @Test
    public void aCancelledPolicyIsNeverExpired() throws Exception {
        int id = active();
        f.exec("UPDATE POLICY SET STATUS_CODE = 'CANCELLED' WHERE POLICY_ID = ?", n(id));
        f.setDate(2027, 7, 1);
        assertRun(run(new ExpirationJob()), 0, 0, 0);
        assertEquals("CANCELLED", f.statusOf(id));
    }

    @Test
    public void aFailureBetweenActivatingAndExpiringRollsBackTheItem() throws Exception {
        Map<String, Object> m = f.freshQuoteBody();
        m.put("effectiveDate", "2026-07-01");
        m.put("termMonths", n(6));
        int id = f.quote(m);
        f.bindDirect(id);
        f.setDate(2027, 2, 1);
        long audits = f.count("SELECT COUNT(*) FROM AUDIT_LOG");
        f.t.env.injectFailure("job.expiration.afterActivate");
        try {
            assertRun(run(new ExpirationJob()), 1, 0, 1);
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals("Injected failure at job.expiration.afterActivate", lastFailure.getMessage());
        assertEquals("BOUND", f.statusOf(id));
        assertEquals(0, historyCount(id, "ACTIVATE"));
        assertEquals(audits, f.count("SELECT COUNT(*) FROM AUDIT_LOG"));
        assertRun(run(new ExpirationJob()), 1, 1, 0);
        assertEquals("EXPIRED", f.statusOf(id));
    }

    @Test
    public void staleOrUnknownExpirationItemsChangeNothingOrAreRefused() throws Exception {
        int id = active();
        int quote = f.quote(f.freshQuoteBody());
        Job job = new ExpirationJob();
        long history = f.count("SELECT COUNT(*) FROM POLICY_HISTORY");
        long audits = f.count("SELECT COUNT(*) FROM AUDIT_LOG");
        process(job, "EXPIRE:" + id);
        process(job, "ACTIVATE:" + id);
        process(job, "LAPSE:" + quote);
        assertEquals("ACTIVE", f.statusOf(id));
        assertEquals("QUOTE", f.statusOf(quote));
        assertEquals(history, f.count("SELECT COUNT(*) FROM POLICY_HISTORY"));
        assertEquals(audits, f.count("SELECT COUNT(*) FROM AUDIT_LOG"));
        try {
            process(job, "PURGE:" + id);
            fail("an unknown item kind is refused");
        } catch (IllegalArgumentException ex) {
            assertEquals("Unknown expiration item: PURGE:" + id, ex.getMessage());
        }
        try {
            process(job, "EXPIRE:987654");
            fail("an unknown policy is refused");
        } catch (ApiException ex) {
            assertEquals("E_NOT_FOUND", ex.getCode());
        }
    }

    // ------------------------------------------------------------------ all three together

    @Test
    public void aPolicyIsRenewedThenExpiredWhileItsRenewalTakesOverAndIsRenewedInTurn() throws Exception {
        int id = active();
        f.setDate(2027, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        int renewalId = renewalOf(id);
        f.bindDirect(renewalId);
        assertEquals("BOUND", f.statusOf(renewalId));

        f.setDate(2027, 6, 1);
        assertRun(run(new ExpirationJob()), 1, 1, 0);
        assertEquals("ACTIVE", f.statusOf(renewalId));
        assertEquals("ACTIVE", f.statusOf(id));

        f.setDate(2027, 6, 2);
        assertRun(run(new ExpirationJob()), 1, 1, 0);
        assertEquals("EXPIRED", f.statusOf(id));
        assertEquals("ACTIVE", f.statusOf(renewalId));

        f.setDate(2028, 4, 2);
        assertRun(run(new RenewalJob()), 1, 1, 0);
        int third = renewalOf(renewalId);
        assertEquals(2, PolicyFixture.intOf(pol(third).get("renewalCount")));
        assertEquals("2028-06-01", String.valueOf(pol(third).get("effectiveDate")));
        assertEquals("OFFERED", pol(third).get("renewalStatus"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM POLICY WHERE PRIOR_POLICY_ID = ?", n(third)));
    }

    // ------------------------------------------------------------------ payment: late fee

    @Test
    public void aLateFeeIsAddedOnceWhenAnInvoiceIsMoreThanTheGraceDaysPastDue() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        int inv2 = invoiceId(id, 2);
        Job job = new PaymentJob();
        f.setDate(2026, 6, 1);
        assertEquals("due today is not overdue", 0, select(job).size());
        f.setDate(2026, 6, 11);
        assertEquals("ten days past due is still inside the grace period", 0, select(job).size());
        f.setDate(2026, 6, 12);
        assertIds(select(job), n(inv1));
        assertRun(run(job), 1, 1, 0);
        PolicyFixture.assertMoney("15.00", invoice(inv1).get("lateFeeAmt"));
        PolicyFixture.assertMoney("500.00", invoice(inv1).get("amountDue"));
        PolicyFixture.assertMoney("0.00", invoice(inv2).get("lateFeeAmt"));
        assertEquals("OPEN", invoice(inv1).get("statusCode"));
        PolicyFixture.assertMoney("15.00", f.ledger(id, "LATE_FEE"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE POLICY_ID = ? AND ENTRY_TYPE = 'LATE_FEE' AND "
                + "CREATED_BY = 'batch' AND REF_NO = ?", n(id), invoice(inv1).get("invoiceNo")));
        assertEquals("late fee 15.00 on " + invoice(inv1).get("invoiceNo"), auditDetail("billing/lateFee", id));
        assertEquals("no notice before the notice days", 0, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0, tasks().size());
        assertRun(run(job), 0, 0, 0);
        f.setDate(2026, 6, 20);
        assertRun(run(job), 0, 0, 0);
        PolicyFixture.assertMoney("15.00", f.ledger(id, "LATE_FEE"));
        PolicyFixture.assertMoney("1015.00", f.ok("bill1", "billing", "account", "policyId", n(id)).get("balance"));
    }

    @Test
    public void aPartlyPaidInvoiceStillGetsTheFeeOnTheUnpaidBalance() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        f.pay(id, "100.00");
        assertEquals("PARTIAL", invoice(inv1).get("statusCode"));
        f.setDate(2026, 6, 12);
        assertRun(run(new PaymentJob()), 1, 1, 0);
        PolicyFixture.assertMoney("15.00", invoice(inv1).get("lateFeeAmt"));
        assertEquals("PARTIAL", invoice(inv1).get("statusCode"));
        PolicyFixture.assertMoney("915.00", f.ok("bill1", "billing", "account", "policyId", n(id)).get("balance"));
    }

    @Test
    public void aPlanWithoutALateFeeAddsNoneButStillGetsTheNotice() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int inv1 = invoiceId(id, 1);
        Job job = new PaymentJob();
        f.setDate(2026, 6, 20);
        assertEquals(0, select(job).size());
        f.setDate(2026, 7, 1);
        assertEquals("30 days past due is not more than 30", 0, select(job).size());
        f.setDate(2026, 7, 2);
        assertIds(select(job), n(inv1));
        assertRun(run(job), 1, 1, 0);
        PolicyFixture.assertMoney("0.00", invoice(inv1).get("lateFeeAmt"));
        PolicyFixture.assertMoney("0.00", f.ledger(id, "LATE_FEE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/lateFee'"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(1, tasks().size());
    }

    @Test
    public void thePaidAndVoidInvoicesAreNotChased() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        int inv2 = invoiceId(id, 2);
        f.pay(id, "500.00");
        assertEquals("PAID", invoice(inv1).get("statusCode"));
        f.exec("UPDATE INVOICE SET STATUS_CODE = 'VOID', DUE_DATE = ? WHERE INVOICE_ID = ?", java.sql.Date.valueOf("2026-06-15"),
                n(inv2));
        f.setDate(2026, 9, 1);
        Job job = new PaymentJob();
        assertRun(run(job), 0, 0, 0);
        process(job, n(inv1));
        process(job, n(inv2));
        PolicyFixture.assertMoney("0.00", invoice(inv1).get("lateFeeAmt"));
        PolicyFixture.assertMoney("0.00", invoice(inv2).get("lateFeeAmt"));
        PolicyFixture.assertMoney("0.00", f.ledger(id, "LATE_FEE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0, tasks().size());
    }

    @Test
    public void theGraceAndNoticeDaysAreReadFromTheConfigurationOnEachRun() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        setConfig("INVOICE_GRACE_DAYS", "5");
        setConfig("NONPAY_NOTICE_DAYS", "15");
        Job job = new PaymentJob();
        f.setDate(2026, 6, 6);
        assertEquals(0, select(job).size());
        f.setDate(2026, 6, 7);
        assertIds(select(job), n(inv1));
        assertRun(run(job), 1, 1, 0);
        assertEquals(0, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        f.setDate(2026, 6, 16);
        assertEquals(0, select(job).size());
        f.setDate(2026, 6, 17);
        assertIds(select(job), n(inv1));
        assertRun(run(job), 1, 1, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        PolicyFixture.assertMoney("15.00", f.ledger(id, "LATE_FEE"));
    }

    // ------------------------------------------------------------------ payment: notice

    @Test
    public void anInvoiceMoreThanThirtyDaysPastDueGetsAFeeANoticeAndATaskInOneItem() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        f.pay(id, "200.00");
        String customer = (String) f.scalar("SELECT C.FIRST_NAME || ' ' || C.LAST_NAME FROM CUSTOMER C JOIN POLICY P ON "
                + "P.CUSTOMER_ID = C.CUSTOMER_ID WHERE P.POLICY_ID = ?", n(id));
        f.setDate(2026, 7, 2);
        Job job = new PaymentJob();
        assertRun(run(job), 1, 1, 0);
        PolicyFixture.assertMoney("15.00", invoice(inv1).get("lateFeeAmt"));

        Map<String, Object> corr = f.row("SELECT * FROM CORRESPONDENCE");
        assertEquals("NONPAY", corr.get("templateCode"));
        assertEquals("INVOICE", corr.get("entityType"));
        assertEquals(n(inv1), corr.get("entityId"));
        assertEquals(customer, corr.get("recipientName"));
        assertEquals("GENERATED", corr.get("statusCode"));
        assertEquals("batch", corr.get("createdBy"));
        assertEquals("Payment overdue on policy " + policyNo(id), corr.get("subjectText"));
        String body = (String) corr.get("bodyText");
        assertTrue(body, body.indexOf("Dear " + customer + ",") >= 0);
        assertTrue(body, body.indexOf("payment of 315.00 that was due on 2026-06-01 for policy " + policyNo(id)) > 0);
        assertTrue(body, body.indexOf("Generated on 2026-07-02.") > 0);
        assertEquals("every merge field is filled", -1, body.indexOf("{{"));

        List<Map<String, Object>> tasks = tasks();
        assertEquals(1, tasks.size());
        Map<String, Object> t = tasks.get(0);
        assertEquals("TASK", t.get("taskKind"));
        assertEquals("Non-payment: " + policyNo(id), t.get("title"));
        assertEquals("Invoice " + invoice(inv1).get("invoiceNo") + " is 31 days past due, 315.00 outstanding. A notice was "
                + "generated.", t.get("description"));
        assertEquals("bill1", t.get("assignedTo"));
        assertEquals("HIGH", t.get("priority"));
        assertEquals("OPEN", t.get("statusCode"));
        assertEquals("POLICY", t.get("entityType"));
        assertEquals(n(id), t.get("entityId"));
        assertEquals("2026-07-05", String.valueOf(t.get("dueDate")));
        assertEquals("batch", t.get("createdBy"));
        assertEquals("notice for " + policyNo(id) + ", 31 days past due, 315.00, task for bill1",
                auditDetail("job/nonpay", inv1));

        assertRun(run(job), 0, 0, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(1, tasks().size());
        PolicyFixture.assertMoney("15.00", f.ledger(id, "LATE_FEE"));
    }

    @Test
    public void eachInvoiceGetsItsOwnFeeAndNoticeOnlyOnce() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        int inv2 = invoiceId(id, 2);
        Job job = new PaymentJob();
        f.setDate(2026, 7, 2);
        assertRun(run(job), 1, 1, 0);
        f.setDate(2027, 1, 5);
        assertIds(select(job), n(inv2));
        assertRun(run(job), 1, 1, 0);
        PolicyFixture.assertMoney("15.00", invoice(inv1).get("lateFeeAmt"));
        PolicyFixture.assertMoney("15.00", invoice(inv2).get("lateFeeAmt"));
        PolicyFixture.assertMoney("30.00", f.ledger(id, "LATE_FEE"));
        assertEquals(2, f.count("SELECT COUNT(*) FROM CORRESPONDENCE WHERE TEMPLATE_CODE = 'NONPAY' AND ENTITY_TYPE = "
                + "'INVOICE'"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE WHERE ENTITY_ID = ?", n(inv1)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE WHERE ENTITY_ID = ?", n(inv2)));
        assertEquals(2, tasks().size());
        assertRun(run(job), 0, 0, 0);
    }

    @Test
    public void theNoticeTaskFallsBackToTheNextBillingUserThenTheAgentUserThenAnUnderwriter() throws Exception {
        f.billedPolicy("ANNUAL", "700.00", 12);
        f.setDate(2026, 7, 2);
        disableUser("bill1");
        assertRun(run(new PaymentJob()), 1, 1, 0);
        assertEquals("bill2", tasks().get(0).get("assignedTo"));

        PolicyFixture g = PolicyFixture.create("billjobs3");
        g.billedPolicy("ANNUAL", "700.00", 12);
        g.exec("UPDATE APP_USER SET STATUS_CODE = 'DISABLED' WHERE USERNAME IN ('bill1', 'bill2')");
        g.setDate(2026, 7, 2);
        Connection c = g.open();
        try {
            Job job = new PaymentJob();
            List<Object> items = job.select(g.ctx(c, "batch"));
            job.process(g.ctx(c, "batch"), items.get(0));
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        assertEquals("uw1", g.row("SELECT ASSIGNED_TO FROM TASK").get("assignedTo"));
    }

    @Test
    public void theAgentsOwnUserIsPreferredToAnUnderwriterWhenNoBillingUserIsLeft() throws Exception {
        addUser("ag1", null, "AGENT");
        f.billedPolicy("ANNUAL", "700.00", 12);
        disableUser("bill1");
        disableUser("bill2");
        f.setDate(2026, 7, 2);
        assertRun(run(new PaymentJob()), 1, 1, 0);
        assertEquals("ag1", tasks().get(0).get("assignedTo"));
    }

    @Test
    public void withNobodyToAssignTheNoticeIsStillGeneratedAndTheAuditRowSaysSo() throws Exception {
        int id = f.billedPolicy("ANNUAL", "700.00", 12);
        int inv1 = invoiceId(id, 1);
        disableUser("bill1");
        disableUser("bill2");
        disableUser("uw1");
        f.setDate(2026, 7, 2);
        assertRun(run(new PaymentJob()), 1, 1, 0);
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0, tasks().size());
        assertEquals("notice for " + policyNo(id) + ", 31 days past due, 700.00, no task assignee",
                auditDetail("job/nonpay", inv1));
    }

    @Test
    public void aMissingNoticeTemplateRollsBackTheItemIncludingItsLateFee() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        f.exec("UPDATE DOC_TEMPLATE SET TEMPLATE_CODE = 'NONPAYX' WHERE TEMPLATE_CODE = 'NONPAY'");
        f.setDate(2026, 7, 2);
        long audits = f.count("SELECT COUNT(*) FROM AUDIT_LOG");
        Job job = new PaymentJob();
        assertRun(run(job), 1, 0, 1);
        assertTrue(lastFailure instanceof IllegalStateException);
        assertEquals("Document template NONPAY is missing", lastFailure.getMessage());
        PolicyFixture.assertMoney("0.00", invoice(inv1).get("lateFeeAmt"));
        PolicyFixture.assertMoney("0.00", f.ledger(id, "LATE_FEE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0, tasks().size());
        assertEquals(audits, f.count("SELECT COUNT(*) FROM AUDIT_LOG"));

        f.exec("UPDATE DOC_TEMPLATE SET TEMPLATE_CODE = 'NONPAY' WHERE TEMPLATE_CODE = 'NONPAYX'");
        assertRun(run(job), 1, 1, 0);
        PolicyFixture.assertMoney("15.00", invoice(inv1).get("lateFeeAmt"));
        PolicyFixture.assertMoney("15.00", f.ledger(id, "LATE_FEE"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
    }

    @Test
    public void anInvoiceThatIsPaidBeforeItIsProcessedGetsNeitherFeeNorNotice() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        int inv1 = invoiceId(id, 1);
        f.setDate(2026, 7, 2);
        Job job = new PaymentJob();
        List<Object> items = select(job);
        assertIds(items, n(inv1));
        f.pay(id, "500.00");
        process(job, items.get(0));
        PolicyFixture.assertMoney("0.00", invoice(inv1).get("lateFeeAmt"));
        assertEquals("PAID", invoice(inv1).get("statusCode"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0, tasks().size());
        assertFalse(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE IN ('billing/lateFee', 'job/nonpay')") > 0);
        assertNotNull(invoice(inv1));
    }

    @Test
    public void everyJobCanRunOnAnEmptyDatabaseAndOnAnUntouchedOne() throws Exception {
        Job[] jobs = { new RenewalJob(), new ExpirationJob(), new PaymentJob() };
        for (int i = 0; i < jobs.length; i++) {
            assertRun(run(jobs[i]), 0, 0, 0);
        }
        active();
        for (int i = 0; i < jobs.length; i++) {
            assertRun(run(jobs[i]), 0, 0, 0);
        }
        Map<String, Object> unused = new LinkedHashMap<String, Object>();
        assertEquals(0, unused.size());
        assertEquals(0, tasks().size());
    }
}
