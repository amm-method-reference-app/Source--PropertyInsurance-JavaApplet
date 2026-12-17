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
 * property/list, create, update on a real Derby database. The fixture clock stands at 2026-06-01, so a year after 2026
 * is "in the future". All addresses are synthetic.
 */
public class PropertyModuleTest {
    private static PolicyFixture f;
    private static int seq;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("propertymod");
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
        StringBuilder sb = new StringBuilder("Proptest");
        int v = seq;
        do {
            sb.append((char) ('a' + v % 26));
            v /= 26;
        } while (v > 0);
        return sb.append("Z").toString();
    }

    private int customer() {
        return f.newCustomer(uniqueLast(), "Robin", 700);
    }

    private static Map<String, Object> with(Map<String, Object> m, Object... kv) {
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> without(Map<String, Object> m, String key) {
        m.remove(key);
        return m;
    }

    private Map<String, Object> create(String user, Map<String, Object> body) {
        return f.callMap(user, "property", "create", body);
    }

    private Map<String, Object> propertyOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "OK", PolicyFixture.code(envelope));
        return PolicyFixture.map(PolicyFixture.data(envelope).get("property"));
    }

    private static Map<String, Object> fieldsOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "E_VALIDATION", PolicyFixture.code(envelope));
        Object fields = PolicyFixture.map(envelope.get("error")).get("fields");
        assertNotNull("a validation error names its fields", fields);
        return PolicyFixture.map(fields);
    }

    private int customerVersion(int customerId) throws Exception {
        return PolicyFixture.intOf(f.scalar("SELECT ROW_VERSION FROM CUSTOMER WHERE CUSTOMER_ID = ?", n(customerId)));
    }

    private Object column(String column, int propertyId) throws Exception {
        return f.scalar("SELECT " + column + " FROM PROPERTY WHERE PROPERTY_ID = ?", n(propertyId));
    }

    // ------------------------------------------------------------------ create

    @Test
    public void aValidPropertyIsStoredAndAuditedAgainstTheProperty() throws Exception {
        int cust = customer();
        long before = f.auditCount("property/create", "SUCCESS");
        Map<String, Object> p = propertyOf(create("agent1", PolicyFixture.propertyDefaults(cust)));
        int id = PolicyFixture.intOf(p.get("propertyId"));
        assertEquals(cust, PolicyFixture.intOf(p.get("customerId")));
        assertEquals("100 Maple Street", p.get("addressLine1"));
        assertEquals("CO", String.valueOf(p.get("stateCode")).trim());
        assertEquals("SINGLE_FAMILY", p.get("propertyType"));
        assertEquals(2010, PolicyFixture.intOf(p.get("yearBuilt")));
        assertEquals(4, PolicyFixture.intOf(p.get("protectionClass")));
        assertEquals("CO1", p.get("territoryCode"));
        PolicyFixture.assertMoney("300000.00", p.get("replacementValue"));
        assertEquals(before + 1, f.auditCount("property/create", "SUCCESS"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'property/create' AND "
                + "ENTITY_TYPE = 'PROPERTY' AND ENTITY_ID = ? AND USERNAME = 'agent1'", String.valueOf(id)));
        assertEquals("agent1", column("CREATED_BY", id));
    }

    @Test
    public void everyRequiredFieldIsNamedWhenMissing() throws Exception {
        int cust = customer();
        String[] required = {"addressLine1", "city", "stateCode", "postalCode", "propertyType", "yearBuilt", "squareFeet",
            "stories", "constructionType", "roofType", "roofYear", "protectionClass", "protectiveDevices", "territoryCode",
            "replacementValue", "priorClaims5yr", "customerId"};
        long rows = f.count("SELECT COUNT(*) FROM PROPERTY");
        for (int i = 0; i < required.length; i++) {
            Map<String, Object> fields = fieldsOf(create("agent1", without(PolicyFixture.propertyDefaults(cust), required[i])));
            assertEquals(required[i], "Required", fields.get(required[i]));
        }
        Map<String, Object> none = fieldsOf(create("agent1", new LinkedHashMap<String, Object>()));
        for (int i = 0; i < required.length; i++) {
            assertTrue(required[i] + " is named", none.containsKey(required[i]));
        }
        assertEquals(rows, f.count("SELECT COUNT(*) FROM PROPERTY"));
    }

    @Test
    public void theEnumeratedFieldsRefuseAnUnknownValue() throws Exception {
        int cust = customer();
        String[] names = {"propertyType", "constructionType", "roofType", "protectiveDevices"};
        for (int i = 0; i < names.length; i++) {
            Map<String, Object> fields = fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), names[i],
                    "CASTLE")));
            assertEquals(names[i], "Not an allowed value", fields.get(names[i]));
        }
        // Every listed value is accepted.
        String[] types = {"SINGLE_FAMILY", "CONDO", "TOWNHOUSE", "MULTI_FAMILY", "MOBILE_HOME"};
        for (int i = 0; i < types.length; i++) {
            assertEquals(types[i], types[i], propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                    "propertyType", types[i]))).get("propertyType"));
        }
        String[] roofs = {"ASPHALT", "TILE", "METAL", "WOOD"};
        for (int i = 0; i < roofs.length; i++) {
            assertEquals(roofs[i], propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "roofType",
                    roofs[i]))).get("roofType"));
        }
        String[] devices = {"NONE", "SMOKE", "ALARM", "SPRINKLER"};
        for (int i = 0; i < devices.length; i++) {
            assertEquals(devices[i], propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                    "protectiveDevices", devices[i]))).get("protectiveDevices"));
        }
        String[] construction = {"FRAME", "MASONRY", "SUPERIOR"};
        for (int i = 0; i < construction.length; i++) {
            assertEquals(construction[i], propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                    "constructionType", construction[i]))).get("constructionType"));
        }
    }

    @Test
    public void numbersOutsideTheirRangesAreRefusedAndTheEdgesAreAccepted() throws Exception {
        int cust = customer();
        Map<String, Object> low = fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "yearBuilt", n(1799),
                "roofYear", n(1799), "squareFeet", n(0), "stories", n(0), "protectionClass", n(0), "priorClaims5yr",
                n(-1))));
        String[] names = {"yearBuilt", "roofYear", "squareFeet", "stories", "protectionClass", "priorClaims5yr"};
        for (int i = 0; i < names.length; i++) {
            assertTrue(names[i], String.valueOf(low.get(names[i])).startsWith("Must be between"));
        }
        assertEquals("Must be between 1800 and 2100", low.get("yearBuilt"));
        assertEquals("Must be between 1 and 6", low.get("stories"));
        assertEquals("Must be between 1 and 10", low.get("protectionClass"));
        Map<String, Object> high = fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "stories", n(7),
                "protectionClass", n(11), "squareFeet", n(1000001), "priorClaims5yr", n(100), "yearBuilt", n(2101))));
        assertEquals("Must be between 1 and 6", high.get("stories"));
        assertEquals("Must be between 1 and 10", high.get("protectionClass"));
        assertEquals("Must be between 1 and 1000000", high.get("squareFeet"));
        assertEquals("Must be between 0 and 99", high.get("priorClaims5yr"));
        assertEquals("Must be between 1800 and 2100", high.get("yearBuilt"));
        // The edges themselves.
        Map<String, Object> edge = propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "yearBuilt",
                n(1800), "roofYear", n(1800), "squareFeet", n(1), "stories", n(1), "protectionClass", n(1),
                "priorClaims5yr", n(0))));
        assertEquals(1800, PolicyFixture.intOf(edge.get("yearBuilt")));
        Map<String, Object> top = propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "stories", n(6),
                "protectionClass", n(10), "squareFeet", n(1000000), "priorClaims5yr", n(99))));
        assertEquals(6, PolicyFixture.intOf(top.get("stories")));
        assertEquals(10, PolicyFixture.intOf(top.get("protectionClass")));
        Map<String, Object> text = fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "yearBuilt",
                "old")));
        assertEquals("Whole number expected", text.get("yearBuilt"));
    }

    @Test
    public void theReplacementValueIsMoneyWithTwoDecimalsAndAtLeastOneCent() throws Exception {
        int cust = customer();
        assertEquals("Amount with at most 2 decimals expected", fieldsOf(create("agent1", with(
                PolicyFixture.propertyDefaults(cust), "replacementValue", "100.005"))).get("replacementValue"));
        assertEquals("Must be at least 0.01", fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                "replacementValue", "0.00"))).get("replacementValue"));
        assertEquals("Amount with at most 2 decimals expected", fieldsOf(create("agent1", with(
                PolicyFixture.propertyDefaults(cust), "replacementValue", "lots"))).get("replacementValue"));
        Map<String, Object> p = propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "replacementValue",
                "0.01")));
        PolicyFixture.assertMoney("0.01", p.get("replacementValue"));
        Map<String, Object> q = propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "replacementValue",
                "250000")));
        PolicyFixture.assertMoney("250000.00", q.get("replacementValue"));
    }

    @Test
    public void textFieldsAreLimitedInLength() throws Exception {
        int cust = customer();
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 81; i++) {
            longText.append('x');
        }
        Map<String, Object> fields = fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "addressLine1",
                longText.toString(), "city", longText.toString(), "stateCode", "COL", "postalCode", "123456789012",
                "territoryCode", "TERRITORY123")));
        assertEquals("At most 80 characters", fields.get("addressLine1"));
        assertEquals("At most 50 characters", fields.get("city"));
        assertEquals("At most 2 characters", fields.get("stateCode"));
        assertEquals("At most 10 characters", fields.get("postalCode"));
        assertEquals("At most 10 characters", fields.get("territoryCode"));
    }

    @Test
    public void theStateAndTheTerritoryMustBeKnown() throws Exception {
        int cust = customer();
        assertEquals("Not a supported state", fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                "stateCode", "ZZ"))).get("stateCode"));
        assertEquals("Not a known territory", fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                "territoryCode", "XX9"))).get("territoryCode"));
        // A real state with its own territory is accepted.
        Map<String, Object> p = propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "stateCode", "TX",
                "territoryCode", "TX2")));
        assertEquals("TX", String.valueOf(p.get("stateCode")).trim());
        assertEquals("TX2", p.get("territoryCode"));
    }

    @Test
    public void theRoofCannotBeOlderThanTheBuildingAndYearsCannotBeInTheFuture() throws Exception {
        int cust = customer();
        assertEquals("The roof cannot be older than the building", fieldsOf(create("agent1", with(
                PolicyFixture.propertyDefaults(cust), "yearBuilt", n(2000), "roofYear", n(1999)))).get("roofYear"));
        // A roof the same year as the building is fine.
        assertEquals(2000, PolicyFixture.intOf(propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                "yearBuilt", n(2000), "roofYear", n(2000)))).get("roofYear")));
        Map<String, Object> future = fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust), "yearBuilt",
                n(2027), "roofYear", n(2027))));
        assertEquals("Cannot be in the future", future.get("yearBuilt"));
        assertEquals("Cannot be in the future", future.get("roofYear"));
        // This year is not the future: the fixture clock stands in 2026.
        assertEquals(2026, PolicyFixture.intOf(propertyOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                "yearBuilt", n(2026), "roofYear", n(2026)))).get("yearBuilt")));
        // The clock moves, so the same year turns into the future.
        f.setDate(2025, 6, 1);
        assertEquals("Cannot be in the future", fieldsOf(create("agent1", with(PolicyFixture.propertyDefaults(cust),
                "yearBuilt", n(2026), "roofYear", n(2025)))).get("yearBuilt"));
    }

    @Test
    public void anUnknownCustomerIsNotFoundAndNothingIsWritten() throws Exception {
        long rows = f.count("SELECT COUNT(*) FROM PROPERTY");
        assertEquals("E_NOT_FOUND", PolicyFixture.code(create("agent1", PolicyFixture.propertyDefaults(987654))));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM PROPERTY"));
        assertEquals("E_VALIDATION", PolicyFixture.code(create("agent1", PolicyFixture.propertyDefaults(0))));
    }

    @Test
    public void aFailedCreateLeavesNoRowAndNoSuccessAuditRow() throws Exception {
        int cust = customer();
        long rows = f.count("SELECT COUNT(*) FROM PROPERTY WHERE CUSTOMER_ID = ?", n(cust));
        long audit = f.auditCount("property/create", "SUCCESS");
        assertEquals("E_VALIDATION", PolicyFixture.code(create("agent1", with(PolicyFixture.propertyDefaults(cust), "stateCode",
                "ZZ"))));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM PROPERTY WHERE CUSTOMER_ID = ?", n(cust)));
        assertEquals(audit, f.auditCount("property/create", "SUCCESS"));
    }

    @Test
    public void createNeedsTheEditPermissionAndADeniedAttemptIsAudited() throws Exception {
        int cust = customer();
        long denied = f.auditCount("property/create", "DENIED");
        long rows = f.count("SELECT COUNT(*) FROM PROPERTY");
        assertEquals("E_DENIED", PolicyFixture.code(create("aud1", PolicyFixture.propertyDefaults(cust))));
        assertEquals("E_DENIED", PolicyFixture.code(create("bill1", PolicyFixture.propertyDefaults(cust))));
        assertEquals(denied + 2, f.auditCount("property/create", "DENIED"));
        assertEquals(rows, f.count("SELECT COUNT(*) FROM PROPERTY"));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'property/create' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'aud1' AND DETAIL = 'missing permission CUSTOMER_EDIT'") >= 1);
        assertEquals("OK", PolicyFixture.code(create("uw1", PolicyFixture.propertyDefaults(cust))));
    }

    // ------------------------------------------------------------------ update

    @Test
    public void aPartialUpdateChangesOnlyTheNamedFieldsAndBumpsTheCustomerVersion() throws Exception {
        int cust = customer();
        int id = f.newProperty(cust, null);
        int version = customerVersion(cust);
        long audit = f.auditCount("property/update", "SUCCESS");
        Map<String, Object> p = propertyOf(f.call("agent1", "property", "update", "propertyId", n(id), "city", "Aurora",
                "squareFeet", n(2400)));
        assertEquals("Aurora", p.get("city"));
        assertEquals(2400, PolicyFixture.intOf(p.get("squareFeet")));
        assertEquals("100 Maple Street", p.get("addressLine1"));
        assertEquals("SINGLE_FAMILY", p.get("propertyType"));
        assertEquals(2010, PolicyFixture.intOf(p.get("yearBuilt")));
        PolicyFixture.assertMoney("300000.00", p.get("replacementValue"));
        assertEquals(version + 1, customerVersion(cust));
        assertEquals(audit + 1, f.auditCount("property/update", "SUCCESS"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'property/update' AND "
                + "ENTITY_TYPE = 'PROPERTY' AND ENTITY_ID = ?", String.valueOf(id)));
    }

    @Test
    public void everyRuleOfCreateAlsoHoldsOnUpdate() throws Exception {
        int cust = customer();
        int id = f.newProperty(cust, null);
        int version = customerVersion(cust);
        assertEquals("Not a supported state", fieldsOf(f.call("agent1", "property", "update", "propertyId", n(id),
                "stateCode", "ZZ")).get("stateCode"));
        assertEquals("Not a known territory", fieldsOf(f.call("agent1", "property", "update", "propertyId", n(id),
                "territoryCode", "XX9")).get("territoryCode"));
        assertEquals("Not an allowed value", fieldsOf(f.call("agent1", "property", "update", "propertyId", n(id),
                "roofType", "GLASS")).get("roofType"));
        assertEquals("Must be between 1 and 10", fieldsOf(f.call("agent1", "property", "update", "propertyId", n(id),
                "protectionClass", n(12))).get("protectionClass"));
        // The roof is checked against the stored building year when only the roof is sent (building 2010).
        assertEquals("The roof cannot be older than the building", fieldsOf(f.call("agent1", "property", "update",
                "propertyId", n(id), "roofYear", n(2005))).get("roofYear"));
        // And the other way round: the stored roof is 2018.
        assertEquals("The roof cannot be older than the building", fieldsOf(f.call("agent1", "property", "update",
                "propertyId", n(id), "yearBuilt", n(2019))).get("roofYear"));
        assertEquals("Cannot be in the future", fieldsOf(f.call("agent1", "property", "update", "propertyId", n(id),
                "roofYear", n(2027))).get("roofYear"));
        assertEquals("Required", fieldsOf(f.call("agent1", "property", "update")).get("propertyId"));
        // Every refusal rolled back, including the version bump on the owner.
        assertEquals(version, customerVersion(cust));
        assertEquals("Denver", column("CITY", id));
        assertEquals(2018, PolicyFixture.intOf(column("ROOF_YEAR", id)));
    }

    @Test
    public void anUnknownPropertyIsNotFound() throws Exception {
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("agent1", "property", "update", "propertyId", n(987654),
                "city", "Nowhere")));
    }

    @Test
    public void ratingFieldsCannotChangeWhileAnActiveOrBoundPolicySitsOnTheProperty() throws Exception {
        int policy = f.freshActivePolicy();
        int id = PolicyFixture.intOf(f.scalar("SELECT PROPERTY_ID FROM POLICY WHERE POLICY_ID = ?", n(policy)));
        int cust = PolicyFixture.intOf(f.scalar("SELECT CUSTOMER_ID FROM POLICY WHERE POLICY_ID = ?", n(policy)));
        int version = customerVersion(cust);
        long failures = f.auditCount("property/update", "FAILURE");
        Map<String, Object> refused = f.call("agent1", "property", "update", "propertyId", n(id), "roofYear", n(2020));
        assertEquals(String.valueOf(refused), "E_STATE", PolicyFixture.code(refused));
        assertEquals("This property has an active or bound policy, so rating fields cannot change.",
                PolicyFixture.message(refused));
        assertEquals(2018, PolicyFixture.intOf(column("ROOF_YEAR", id)));
        assertEquals(version, customerVersion(cust));
        assertEquals(failures + 1, f.auditCount("property/update", "FAILURE"));
        // Each rating field is refused.
        Object[][] changes = {{"stateCode", "TX"}, {"yearBuilt", n(2009)}, {"constructionType", "MASONRY"},
            {"roofType", "TILE"}, {"protectionClass", n(5)}, {"protectiveDevices", "ALARM"}, {"territoryCode", "CO2"},
            {"replacementValue", "310000.00"}, {"priorClaims5yr", n(1)}};
        for (int i = 0; i < changes.length; i++) {
            Map<String, Object> r = f.call("agent1", "property", "update", "propertyId", n(id), changes[i][0],
                    changes[i][1]);
            assertEquals(String.valueOf(changes[i][0]), "E_STATE", PolicyFixture.code(r));
        }
        // Sending the stored value again is not a change.
        assertEquals("OK", PolicyFixture.code(f.call("agent1", "property", "update", "propertyId", n(id), "roofYear",
                n(2018), "replacementValue", "300000")));
        // A field the rating does not read may change.
        Map<String, Object> ok = propertyOf(f.call("agent1", "property", "update", "propertyId", n(id), "city", "Lakewood",
                "addressLine1", "7 Elm Court", "squareFeet", n(2100), "stories", n(1), "propertyType", "TOWNHOUSE"));
        assertEquals("Lakewood", ok.get("city"));
        assertEquals("7 Elm Court", ok.get("addressLine1"));
        assertEquals("TOWNHOUSE", ok.get("propertyType"));
    }

    @Test
    public void ratingFieldsCanChangeOnceThePolicyIsNoLongerInForceOrWhileItIsOnlyAQuote() throws Exception {
        // A quote does not freeze the property.
        int customer = f.newCustomer(uniqueLast(), "Robin", 700);
        int prop = f.newProperty(customer, null);
        int quote = f.quote(f.quoteBody(customer, prop));
        assertEquals("QUOTE", f.statusOf(quote));
        assertEquals("OK", PolicyFixture.code(f.call("agent1", "property", "update", "propertyId", n(prop), "roofYear",
                n(2020))));
        assertEquals(2020, PolicyFixture.intOf(column("ROOF_YEAR", prop)));
        // Bound by the fixture, the same change is refused.
        f.bindDirect(quote);
        assertEquals("E_STATE", PolicyFixture.code(f.call("agent1", "property", "update", "propertyId", n(prop),
                "roofYear", n(2021))));
        // Once the policy is cancelled the property is free again.
        Map<String, Object> cancel = f.call("uw1", "policy", "cancel", "policyId", n(quote), "effectiveDate",
                "2026-06-01", "reason", "Insured request");
        assertEquals(String.valueOf(cancel), "OK", PolicyFixture.code(cancel));
        assertEquals("CANCELLED", f.statusOf(quote));
        assertEquals("OK", PolicyFixture.code(f.call("agent1", "property", "update", "propertyId", n(prop), "roofYear",
                n(2021))));
        assertEquals(2021, PolicyFixture.intOf(column("ROOF_YEAR", prop)));
    }

    @Test
    public void updateNeedsTheEditPermissionAndADeniedAttemptIsAudited() throws Exception {
        int cust = customer();
        int id = f.newProperty(cust, null);
        long denied = f.auditCount("property/update", "DENIED");
        assertEquals("E_DENIED", PolicyFixture.code(f.call("aud1", "property", "update", "propertyId", n(id), "city",
                "Denied")));
        assertEquals("E_DENIED", PolicyFixture.code(f.call("bill1", "property", "update", "propertyId", n(id), "city",
                "Denied")));
        assertEquals(denied + 2, f.auditCount("property/update", "DENIED"));
        assertEquals("Denver", column("CITY", id));
    }

    // ------------------------------------------------------------------ list

    @Test
    public void listReturnsTheCustomersPropertiesInIdOrderAndNoOthers() throws Exception {
        int cust = customer();
        int other = customer();
        int a = f.newProperty(cust, null);
        int b = f.newProperty(cust, with(new LinkedHashMap<String, Object>(), "addressLine1", "2 Second Street"));
        f.newProperty(other, null);
        Map<String, Object> d = f.ok("agent1", "property", "list", "customerId", n(cust));
        List<Object> rows = PolicyFixture.list(d.get("rows"));
        assertEquals(2, rows.size());
        assertEquals(2, PolicyFixture.intOf(d.get("count")));
        assertEquals(Boolean.FALSE, d.get("truncated"));
        assertEquals(a, PolicyFixture.intOf(PolicyFixture.map(rows.get(0)).get("propertyId")));
        assertEquals(b, PolicyFixture.intOf(PolicyFixture.map(rows.get(1)).get("propertyId")));
        assertEquals("2 Second Street", PolicyFixture.map(rows.get(1)).get("addressLine1"));
        assertFalse(rows.isEmpty());
        // A customer without properties lists nothing.
        int empty = customer();
        assertEquals(0, PolicyFixture.list(f.ok("agent1", "property", "list", "customerId", n(empty)).get("rows")).size());
    }

    @Test
    public void listNeedsAKnownCustomerAndTheViewPermission() throws Exception {
        assertEquals("E_NOT_FOUND", PolicyFixture.code(f.call("agent1", "property", "list", "customerId", n(987654))));
        assertEquals("Required", fieldsOf(f.call("agent1", "property", "list")).get("customerId"));
        int cust = customer();
        f.newProperty(cust, null);
        // Auditors, billing staff and underwriters can all view.
        assertEquals("OK", PolicyFixture.code(f.call("aud1", "property", "list", "customerId", n(cust))));
        assertEquals("OK", PolicyFixture.code(f.call("bill1", "property", "list", "customerId", n(cust))));
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("property", "list", "{\"customerId\":" + cust + "}", null)));
    }
}
