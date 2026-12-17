package com.pinsure.server.customer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.policy.PolicyFixture;

/**
 * customer/search, get, create, update, deactivate on a real Derby database. The fixture clock stands at 2026-06-01
 * during every test, so the age rule is checked against that day. All people here are synthetic.
 */
public class CustomerModuleTest {
    private static PolicyFixture f;
    private static int seq;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("customermod");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private static synchronized String uniqueLast() {
        seq++;
        StringBuilder sb = new StringBuilder("Tester");
        int v = seq;
        do {
            sb.append((char) ('a' + v % 26));
            v /= 26;
        } while (v > 0);
        // The closing letter keeps one generated name from being a prefix of another.
        return sb.append("Z").toString();
    }

    private static Map<String, Object> valid(String last) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("firstName", "Sam");
        m.put("lastName", last);
        m.put("dateOfBirth", "1985-03-20");
        m.put("addressLine1", "5 Example Road");
        m.put("city", "Boulder");
        m.put("stateCode", "CO");
        m.put("postalCode", "80301");
        m.put("creditScore", n(720));
        m.put("email", "sam@example.test");
        m.put("phone", "555-0111");
        return m;
    }

    private static Map<String, Object> with(Map<String, Object> m, Object... kv) {
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private Map<String, Object> create(String user, Map<String, Object> body) {
        return f.callMap(user, "customer", "create", body);
    }

    private Map<String, Object> customerOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "OK", PolicyFixture.code(envelope));
        return PolicyFixture.map(PolicyFixture.data(envelope).get("customer"));
    }

    private int created(String last) {
        return PolicyFixture.intOf(customerOf(create("agent1", valid(last))).get("customerId"));
    }

    private static Map<String, Object> fieldsOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "E_VALIDATION", PolicyFixture.code(envelope));
        Object fields = PolicyFixture.map(envelope.get("error")).get("fields");
        assertNotNull("a validation error names its fields", fields);
        return PolicyFixture.map(fields);
    }

    private int version(int customerId) throws Exception {
        return PolicyFixture.intOf(f.scalar("SELECT ROW_VERSION FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(customerId)));
    }

    // ------------------------------------------------------------------ create

    @Test
    public void aValidCustomerIsStoredWithNumberTierVersionAndAuditRow() throws Exception {
        String last = uniqueLast();
        Map<String, Object> c = customerOf(create("agent1", valid(last)));
        assertTrue(String.valueOf(c.get("customerNo")), String.valueOf(c.get("customerNo")).matches("CU\\d{7}"));
        assertEquals("Sam", c.get("firstName"));
        assertEquals(last, c.get("lastName"));
        assertEquals("1985-03-20", c.get("dateOfBirth"));
        assertEquals("CO", String.valueOf(c.get("stateCode")).trim());
        assertEquals(720, PolicyFixture.intOf(c.get("creditScore")));
        assertEquals("STANDARD", c.get("riskTier"));
        assertEquals("ACTIVE", c.get("statusCode"));
        assertEquals(1, PolicyFixture.intOf(c.get("rowVersion")));
        assertEquals("agent1", c.get("createdBy"));

        int id = PolicyFixture.intOf(c.get("customerId"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'customer/create' "
                + "AND OUTCOME = 'SUCCESS' AND ENTITY_TYPE = 'CUSTOMER' AND ENTITY_ID = ? AND USERNAME = 'agent1'",
                String.valueOf(id)));
        assertEquals("customer numbers are unique", 1, f.count("SELECT COUNT(*) FROM CUSTOMER WHERE CUSTOMER_NO = ?",
                c.get("customerNo")));
    }

    @Test
    public void theRiskTierFollowsTheCreditScoreBoundaries() {
        assertEquals("PREFERRED", CustomerModule.riskTier(850));
        assertEquals("PREFERRED", CustomerModule.riskTier(750));
        assertEquals("STANDARD", CustomerModule.riskTier(749));
        assertEquals("STANDARD", CustomerModule.riskTier(650));
        assertEquals("SUBSTANDARD", CustomerModule.riskTier(649));
        assertEquals("SUBSTANDARD", CustomerModule.riskTier(300));

        assertEquals("PREFERRED", customerOf(create("agent1", with(valid(uniqueLast()), "creditScore", n(750))))
                .get("riskTier"));
        assertEquals("SUBSTANDARD", customerOf(create("agent1", with(valid(uniqueLast()), "creditScore", n(649))))
                .get("riskTier"));
    }

    @Test
    public void everyRequiredFieldIsNamedWhenMissing() throws Exception {
        long before = f.count("SELECT COUNT(*) FROM CUSTOMER");
        Map<String, Object> fields = fieldsOf(f.call("agent1", "customer", "create"));
        for (String name : new String[] {"firstName", "lastName", "dateOfBirth", "addressLine1", "city", "stateCode",
                "postalCode", "creditScore"}) {
            assertTrue("missing field " + name + " should be named: " + fields, fields.containsKey(name));
            assertEquals("Required", fields.get(name));
        }
        assertFalse("optional fields are not demanded", fields.containsKey("email"));
        assertFalse(fields.containsKey("phone"));
        assertEquals(before, f.count("SELECT COUNT(*) FROM CUSTOMER"));
    }

    @Test
    public void aCustomerUnderEighteenIsRefusedButExactlyEighteenIsAccepted() throws Exception {
        Map<String, Object> fields = fieldsOf(create("agent1", with(valid(uniqueLast()), "dateOfBirth", "2008-06-02")));
        assertEquals("Customer must be at least 18 years old", fields.get("dateOfBirth"));
        assertEquals("OK", PolicyFixture.code(create("agent1", with(valid(uniqueLast()), "dateOfBirth", "2008-06-01"))));
    }

    @Test
    public void aBirthDateTodayOrInTheFutureAndABadDateAreRefused() {
        assertEquals("Must be in the past", fieldsOf(create("agent1", with(valid(uniqueLast()), "dateOfBirth",
                "2026-06-01"))).get("dateOfBirth"));
        assertEquals("Must be in the past", fieldsOf(create("agent1", with(valid(uniqueLast()), "dateOfBirth",
                "2030-01-01"))).get("dateOfBirth"));
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "dateOfBirth", "31/12/1980")))
                .containsKey("dateOfBirth"));
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "dateOfBirth", "1980-02-30")))
                .containsKey("dateOfBirth"));
    }

    @Test
    public void creditScoreMustBeBetween300And850() {
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "creditScore", n(299)))).containsKey("creditScore"));
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "creditScore", n(851)))).containsKey("creditScore"));
        assertEquals("OK", PolicyFixture.code(create("agent1", with(valid(uniqueLast()), "creditScore", n(300)))));
        assertEquals("OK", PolicyFixture.code(create("agent1", with(valid(uniqueLast()), "creditScore", n(850)))));
    }

    @Test
    public void stateEmailAndLengthRulesNameTheFieldAtFault() {
        assertEquals("Not a supported state", fieldsOf(create("agent1", with(valid(uniqueLast()), "stateCode", "ZZ")))
                .get("stateCode"));
        assertEquals("Not a valid e-mail address", fieldsOf(create("agent1", with(valid(uniqueLast()), "email",
                "not-an-address"))).get("email"));
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "email", "@example.test"))).containsKey("email"));
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "email", "someone@"))).containsKey("email"));
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 61; i++) {
            tooLong.append('x');
        }
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "lastName", tooLong.toString())))
                .containsKey("lastName"));
        assertTrue(fieldsOf(create("agent1", with(valid(uniqueLast()), "firstName", "   "))).containsKey("firstName"));
    }

    @Test
    public void severalErrorsAreReportedTogether() {
        Map<String, Object> body = with(valid(uniqueLast()), "creditScore", n(100), "email", "bad", "stateCode", "ZZ");
        Map<String, Object> fields = fieldsOf(create("agent1", body));
        assertTrue(fields.containsKey("creditScore"));
        assertTrue(fields.containsKey("email"));
        assertEquals("Please correct the highlighted fields.", PolicyFixture.message(create("agent1", body)));
    }

    @Test
    public void aDuplicateIsRefusedUnlessForcedAndTheForcedRowIsMarkedInTheAudit() throws Exception {
        String last = uniqueLast();
        Map<String, Object> first = customerOf(create("agent1", valid(last)));
        long failures = f.auditCount("customer/create", "FAILURE");
        long rows = f.count("SELECT COUNT(*) FROM CUSTOMER");

        Map<String, Object> dup = create("agent1", with(valid(last), "firstName", "SAM", "lastName", last.toUpperCase()));
        assertEquals("E_DUPLICATE", PolicyFixture.code(dup));
        assertTrue(PolicyFixture.message(dup), PolicyFixture.message(dup).contains(String.valueOf(first.get("customerNo"))));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM CUSTOMER"));
        assertEquals(failures + 1, f.auditCount("customer/create", "FAILURE"));

        Map<String, Object> forced = customerOf(create("agent1", with(valid(last), "force", Boolean.TRUE)));
        int forcedId = PolicyFixture.intOf(forced.get("customerId"));
        assertTrue(forcedId != PolicyFixture.intOf(first.get("customerId")));
        assertEquals(rows + 1, f.count("SELECT COUNT(*) FROM CUSTOMER"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'customer/create' AND ENTITY_ID = ? "
                + "AND DETAIL LIKE '%(forced)'", String.valueOf(forcedId)));

        // A different postal code, or a different birth date, is a different person.
        assertEquals("OK", PolicyFixture.code(create("agent1", with(valid(last), "postalCode", "80302"))));
        assertEquals("OK", PolicyFixture.code(create("agent1", with(valid(last), "dateOfBirth", "1985-03-21"))));
    }

    @Test
    public void createNeedsTheEditPermissionAndADeniedAttemptIsAudited() throws Exception {
        long denied = f.auditCount("customer/create", "DENIED");
        long rows = f.count("SELECT COUNT(*) FROM CUSTOMER");
        assertEquals("E_DENIED", PolicyFixture.code(create("aud1", valid(uniqueLast()))));
        assertEquals("E_DENIED", PolicyFixture.code(create("bill1", valid(uniqueLast()))));
        assertEquals(denied + 2, f.auditCount("customer/create", "DENIED"));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM CUSTOMER"));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'customer/create' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'aud1' AND DETAIL = 'missing permission CUSTOMER_EDIT'") >= 1);
        // The underwriter may edit customers too.
        assertEquals("OK", PolicyFixture.code(create("uw1", valid(uniqueLast()))));
    }

    // ------------------------------------------------------------------ update

    @Test
    public void anUpdateChangesOnlyTheFieldsSentAndBumpsTheVersion() throws Exception {
        String last = uniqueLast();
        Map<String, Object> c = customerOf(create("agent1", valid(last)));
        int id = PolicyFixture.intOf(c.get("customerId"));
        Map<String, Object> u = customerOf(f.call("uw1", "customer", "update", "customerId", n(id), "rowVersion",
                n(PolicyFixture.intOf(c.get("rowVersion"))), "city", "Longmont", "phone", "555-0222"));
        assertEquals("Longmont", u.get("city"));
        assertEquals("555-0222", u.get("phone"));
        assertEquals(last, u.get("lastName"));
        assertEquals("1985-03-20", u.get("dateOfBirth"));
        assertEquals("sam@example.test", u.get("email"));
        assertEquals(2, PolicyFixture.intOf(u.get("rowVersion")));
        assertEquals("uw1", u.get("updatedBy"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'customer/update' AND OUTCOME = 'SUCCESS' "
                + "AND ENTITY_ID = ? AND USERNAME = 'uw1'", String.valueOf(id)));
    }

    @Test
    public void changingTheCreditScoreRecomputesTheRiskTier() throws Exception {
        Map<String, Object> c = customerOf(create("agent1", with(valid(uniqueLast()), "creditScore", n(720))));
        int id = PolicyFixture.intOf(c.get("customerId"));
        Map<String, Object> u = customerOf(f.call("agent1", "customer", "update", "customerId", n(id), "rowVersion", n(1),
                "creditScore", n(780)));
        assertEquals("PREFERRED", u.get("riskTier"));
        Map<String, Object> d = customerOf(f.call("agent1", "customer", "update", "customerId", n(id), "rowVersion", n(2),
                "creditScore", n(600)));
        assertEquals("SUBSTANDARD", d.get("riskTier"));
        assertEquals(3, PolicyFixture.intOf(d.get("rowVersion")));
    }

    @Test
    public void aStaleRowVersionIsAConflictAndNothingChanges() throws Exception {
        int id = created(uniqueLast());
        customerOf(f.call("agent1", "customer", "update", "customerId", n(id), "rowVersion", n(1), "city", "Aurora"));
        long failures = f.auditCount("customer/update", "FAILURE");
        Map<String, Object> stale = f.call("agent1", "customer", "update", "customerId", n(id), "rowVersion", n(1), "city",
                "Pueblo");
        assertEquals("E_CONFLICT", PolicyFixture.code(stale));
        assertEquals("Aurora", f.scalar("SELECT CITY FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(id)));
        assertEquals(2, version(id));
        assertEquals(failures + 1, f.auditCount("customer/update", "FAILURE"));
    }

    @Test
    public void anInvalidUpdateAfterTheLockRollsTheVersionBack() throws Exception {
        int id = created(uniqueLast());
        Map<String, Object> bad = f.call("agent1", "customer", "update", "customerId", n(id), "rowVersion", n(1),
                "stateCode", "ZZ");
        assertEquals("Not a supported state", fieldsOf(bad).get("stateCode"));
        assertEquals("the failed update did not consume the version", 1, version(id));
        assertEquals("CO", String.valueOf(f.scalar("SELECT STATE_CODE FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(id))).trim());
        // A date of birth that makes the customer a minor is caught on the merged values too.
        Map<String, Object> minor = f.call("agent1", "customer", "update", "customerId", n(id), "rowVersion", n(1),
                "dateOfBirth", "2020-01-01");
        assertTrue(fieldsOf(minor).containsKey("dateOfBirth"));
        assertEquals(1, version(id));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'customer/update' AND ENTITY_ID = ?",
                String.valueOf(id)));
    }

    @Test
    public void updateValidatesItsKeysAndFindsTheCustomer() {
        Map<String, Object> fields = fieldsOf(f.call("agent1", "customer", "update"));
        assertTrue(fields.containsKey("customerId"));
        assertTrue(fields.containsKey("rowVersion"));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("agent1", "customer", "update", "customerId", n(987654),
                "rowVersion", n(1), "city", "Nowhere")));
        assertEquals("E_VALIDATION", PolicyFixture.code(f.call("agent1", "customer", "update", "customerId", n(0),
                "rowVersion", n(1))));
    }

    @Test
    public void updateNeedsTheEditPermission() throws Exception {
        int id = created(uniqueLast());
        long denied = f.auditCount("customer/update", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(f.call("aud1", "customer", "update", "customerId", n(id), "rowVersion",
                n(1), "city", "Denied City")));
        assertEquals(denied + 1, f.auditCount("customer/update", "DENIED"));
        assertEquals("Boulder", f.scalar("SELECT CITY FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(id)));
        assertEquals(1, version(id));
    }

    // ------------------------------------------------------------------ deactivate

    @Test
    public void aCustomerWithNoOpenPolicyCanBeDeactivatedOnce() throws Exception {
        int id = created(uniqueLast());
        Map<String, Object> c = customerOf(f.call("agent1", "customer", "deactivate", "customerId", n(id), "rowVersion",
                n(1)));
        assertEquals("INACTIVE", c.get("statusCode"));
        assertEquals(2, PolicyFixture.intOf(c.get("rowVersion")));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'customer/deactivate' "
                + "AND OUTCOME = 'SUCCESS' AND ENTITY_ID = ?", String.valueOf(id)));

        Map<String, Object> again = f.call("agent1", "customer", "deactivate", "customerId", n(id), "rowVersion", n(2));
        assertEquals("E_STATE", PolicyFixture.code(again));
        assertEquals("This customer is already inactive.", PolicyFixture.message(again));
        assertEquals("E_CONFLICT", PolicyFixture.code(f.call("agent1", "customer", "deactivate", "customerId", n(id),
                "rowVersion", n(1))));
        assertEquals(2, version(id));
    }

    @Test
    public void aCustomerWithAnOpenOrInForcePolicyCannotBeDeactivated() throws Exception {
        Map<String, Object> body = f.freshQuoteBody();
        int customerId = PolicyFixture.intOf(body.get("customerId"));
        int policyId = f.quote(body);
        long failures = f.auditCount("customer/deactivate", "FAILURE");

        Map<String, Object> withQuote = f.call("agent1", "customer", "deactivate", "customerId", n(customerId),
                "rowVersion", n(1));
        assertEquals("E_STATE", PolicyFixture.code(withQuote));
        assertTrue(PolicyFixture.message(withQuote), PolicyFixture.message(withQuote).contains("open or in-force"));
        assertEquals("ACTIVE", f.scalar("SELECT STATUS_CODE FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(customerId)));
        assertEquals("the refused call did not consume the version", 1, version(customerId));

        f.bindDirect(policyId);
        assertEquals("E_STATE", PolicyFixture.code(f.call("agent1", "customer", "deactivate", "customerId", n(customerId),
                "rowVersion", n(1))));
        assertEquals(failures + 2, f.auditCount("customer/deactivate", "FAILURE"));

        // Once the policy is cancelled nothing is open any more.
        f.ok("uw1", "policy", "cancel", "policyId", n(policyId), "effectiveDate", "2026-06-01", "reason", "Test");
        assertEquals("INACTIVE", customerOf(f.call("agent1", "customer", "deactivate", "customerId", n(customerId),
                "rowVersion", n(version(customerId)))).get("statusCode"));
    }

    @Test
    public void anInactiveCustomerCannotBeQuoted() throws Exception {
        Map<String, Object> body = f.freshQuoteBody();
        int customerId = PolicyFixture.intOf(body.get("customerId"));
        customerOf(f.call("agent1", "customer", "deactivate", "customerId", n(customerId), "rowVersion", n(1)));
        Map<String, Object> fields = fieldsOf(f.callMap("agent1", "policy", "quote", body));
        assertEquals("Customer is inactive.", fields.get("customerId"));
    }

    @Test
    public void deactivateValidatesItsKeysAndNeedsThePermission() throws Exception {
        Map<String, Object> fields = fieldsOf(f.call("agent1", "customer", "deactivate"));
        assertTrue(fields.containsKey("customerId"));
        assertTrue(fields.containsKey("rowVersion"));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("agent1", "customer", "deactivate", "customerId", n(987654),
                "rowVersion", n(1))));
        int id = created(uniqueLast());
        assertEquals("E_DENIED", PolicyFixture.code(f.call("bill1", "customer", "deactivate", "customerId", n(id),
                "rowVersion", n(1))));
        assertEquals("ACTIVE", f.scalar("SELECT STATUS_CODE FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(id)));
    }

    // ------------------------------------------------------------------ search and get

    @Test
    public void searchMatchesByPrefixIgnoringCaseAndNeedsOneCriterion() throws Exception {
        String last = uniqueLast();
        int id = created(last);
        Map<String, Object> d = f.ok("aud1", "customer", "search", "lastName", last.toLowerCase());
        List<Object> rows = PolicyFixture.list(d.get("rows"));
        assertEquals(1, rows.size());
        assertEquals(id, PolicyFixture.intOf(PolicyFixture.map(rows.get(0)).get("customerId")));
        assertEquals(Boolean.FALSE, d.get("truncated"));

        // A shorter prefix finds the same customer (and possibly other test customers).
        Map<String, Object> prefix = f.ok("aud1", "customer", "search", "lastName", "tester");
        boolean found = false;
        for (Object o : PolicyFixture.list(prefix.get("rows"))) {
            found = found || PolicyFixture.intOf(PolicyFixture.map(o).get("customerId")) == id;
        }
        assertTrue("a prefix matches", found);

        Map<String, Object> byNo = f.ok("agent1", "customer", "search", "customerNo", String.valueOf(f.scalar(
                "SELECT CUSTOMER_NO FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(id))));
        assertEquals(1, PolicyFixture.list(byNo.get("rows")).size());

        Map<String, Object> none = f.ok("agent1", "customer", "search", "lastName", "NoSuchPersonAnywhere");
        assertEquals(0, PolicyFixture.list(none.get("rows")).size());

        Map<String, Object> empty = fieldsOf(f.call("agent1", "customer", "search"));
        assertEquals("Enter at least one search field", empty.get("lastName"));
    }

    @Test
    public void searchTreatsPercentAndUnderscoreAsLiteralCharacters() {
        Map<String, Object> d = f.ok("agent1", "customer", "search", "lastName", "%");
        assertEquals("a lone percent sign is not a wildcard", 0, PolicyFixture.list(d.get("rows")).size());
        Map<String, Object> u = f.ok("agent1", "customer", "search", "lastName", "Teste_");
        assertEquals("an underscore is not a single-character wildcard", 0, PolicyFixture.list(u.get("rows")).size());
    }

    @Test
    public void searchHonoursTheRowLimitAndSaysWhenItTruncated() throws Exception {
        String last = uniqueLast();
        created(last);
        customerOf(create("agent1", with(valid(last), "firstName", "Kim", "dateOfBirth", "1990-01-01")));
        customerOf(create("agent1", with(valid(last), "firstName", "Lee", "dateOfBirth", "1991-01-01")));
        Map<String, Object> d = f.ok("agent1", "customer", "search", "lastName", last, "limit", n(2));
        assertEquals(2, PolicyFixture.list(d.get("rows")).size());
        assertEquals(Boolean.TRUE, d.get("truncated"));
        assertEquals(2, PolicyFixture.intOf(d.get("limit")));
        assertEquals(2, PolicyFixture.intOf(d.get("count")));
        Map<String, Object> all = f.ok("agent1", "customer", "search", "lastName", last);
        assertEquals(3, PolicyFixture.list(all.get("rows")).size());
        assertEquals(Boolean.FALSE, all.get("truncated"));
    }

    @Test
    public void getReturnsTheCustomerItsPropertiesPoliciesAndHistory() throws Exception {
        Map<String, Object> body = f.freshQuoteBody();
        int customerId = PolicyFixture.intOf(body.get("customerId"));
        int policyId = f.quote(body);
        Map<String, Object> d = f.ok("aud1", "customer", "get", "customerId", n(customerId));
        assertEquals(customerId, PolicyFixture.intOf(PolicyFixture.map(d.get("customer")).get("customerId")));
        assertEquals(1, PolicyFixture.list(d.get("properties")).size());
        List<Object> policies = PolicyFixture.list(d.get("policies"));
        assertEquals(1, policies.size());
        assertEquals(policyId, PolicyFixture.intOf(PolicyFixture.map(policies.get(0)).get("policyId")));
        assertEquals("1401.46", PolicyFixture.map(policies.get(0)).get("totalPremium"));
        List<Object> history = PolicyFixture.list(d.get("history"));
        assertFalse(history.isEmpty());
        assertEquals("customer/create", PolicyFixture.map(history.get(history.size() - 1)).get("actionCode"));

        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("aud1", "customer", "get", "customerId", n(987654))));
        assertTrue(fieldsOf(f.call("aud1", "customer", "get")).containsKey("customerId"));
    }

    @Test
    public void viewingNeedsAPermissionAndASession() {
        // The billing role may view customers.
        assertEquals("OK", PolicyFixture.code(f.call("bill1", "customer", "search", "lastName", "Fixture")));
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("customer", "search", "{\"lastName\":\"Fixture\"}", null)));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("agent1", "customer", "nosuchaction")));
    }

    @Test
    public void auditRowsNeverCarryAPassword() throws Exception {
        created(uniqueLast());
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE LOWER(DETAIL) LIKE '%password%' "
                + "AND ACTION_CODE LIKE 'customer/%'"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE DETAIL LIKE ?", "%" + PolicyFixture.PW + "%"));
    }
}
