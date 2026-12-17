package com.pinsure.server.policy;

import static org.junit.Assert.assertEquals;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Json;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Ledger;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;
import com.pinsure.server.billing.BillingService;

/**
 * Shared test data for the policy, uw, billing, customer and job tests: a fresh Derby database with one agent, one
 * customer and one property, plus users for each role. Everything here is synthetic.
 *
 * <p>The default property is HO3, CO, FRAME, built 2010, roof 2018, class 4, smoke detectors, territory CO1. The
 * worked premium for it on {@link #defaultCoverages()} is in RatingEngineTest.
 */
public final class PolicyFixture {
    public static final String PW = "Winter2026x";

    public final TestEnv t;
    public int agentId;
    public int customerId;
    public int propertyId;

    private PolicyFixture(TestEnv t) {
        this.t = t;
    }

    /** users: agent1 (AGENT), uw1 (UNDERWRITER), bill1 and bill2 (BILLING), aud1 (AUDITOR). */
    public static PolicyFixture create(String name) throws Exception {
        TestEnv t = TestEnv.create(name, "auth", "customer", "property", "policy", "uw", "billing", "comm");
        t.user("agent1", PW, false, "AGENT");
        t.user("uw1", PW, false, "UNDERWRITER");
        t.user("bill1", PW, false, "BILLING");
        t.user("bill2", PW, false, "BILLING");
        t.user("aud1", PW, false, "AUDITOR");
        PolicyFixture f = new PolicyFixture(t);
        f.exec("INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, EMAIL, PHONE, STATE_CODE, COMMISSION_RATE, STATUS_CODE) "
                + "VALUES (?,?,?,?,?,?,?)", "AG1", "Test Agency One", "ag1@example.test", "555-0100", "CO",
                new BigDecimal("0.1000"), "ACTIVE");
        f.agentId = ((Number) f.scalar("SELECT AGENT_ID FROM AGENT WHERE AGENT_CODE = ?", "AG1")).intValue();
        f.customerId = f.newCustomer("Fixture", "Alice", 700);
        f.propertyId = f.newProperty(f.customerId, null);
        return f;
    }

    // ------------------------------------------------------------------ json and api

    public static String body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return Json.stringify(m);
    }

    public static String code(Map<String, Object> envelope) {
        return TestEnv.codeOf(envelope);
    }

    public static Map<String, Object> data(Map<String, Object> envelope) {
        return TestEnv.dataOf(envelope);
    }

    public String login(String user) {
        Map<String, Object> env = t.call("auth", "login", body("username", user, "password", PW), null);
        assertEquals("login of " + user + ": " + env, "OK", code(env));
        return (String) data(env).get("token");
    }

    /** Logs in as the user and runs the call. A fresh login each time keeps tokens valid across clock changes. */
    public Map<String, Object> call(String user, String module, String action, Object... kv) {
        return t.call(module, action, body(kv), login(user));
    }

    public Map<String, Object> callMap(String user, String module, String action, Map<String, Object> request) {
        return t.call(module, action, Json.stringify(request), login(user));
    }

    /** Runs the call, asserts success and returns the data map. */
    public Map<String, Object> ok(String user, String module, String action, Object... kv) {
        Map<String, Object> env = call(user, module, action, kv);
        assertEquals(module + "/" + action + " as " + user + ": " + env, "OK", code(env));
        return data(env);
    }

    public Map<String, Object> okMap(String user, String module, String action, Map<String, Object> request) {
        Map<String, Object> env = callMap(user, module, action, request);
        assertEquals(module + "/" + action + " as " + user + ": " + env, "OK", code(env));
        return data(env);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object o) {
        return (List<Object>) o;
    }

    // ------------------------------------------------------------------ database

    public Connection open() throws Exception {
        return t.env.db().open();
    }

    public Object scalar(String sql, Object... args) throws Exception {
        Connection c = open();
        try {
            return Sql.scalar(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public long count(String sql, Object... args) throws Exception {
        Connection c = open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public List<Map<String, Object>> rows(String sql, Object... args) throws Exception {
        Connection c = open();
        try {
            return Sql.list(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public Map<String, Object> row(String sql, Object... args) throws Exception {
        Connection c = open();
        try {
            return Sql.one(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public void exec(String sql, Object... args) throws Exception {
        Connection c = open();
        try {
            Sql.update(c, sql, args);
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
    }

    public long auditCount(String action, String outcome) throws Exception {
        return count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = ?", action, outcome);
    }

    public BigDecimal ledger(int policyId, String entryType) throws Exception {
        Connection c = open();
        try {
            return Ledger.sumForPolicy(c, policyId, entryType);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public int rowVersion(int policyId) throws Exception {
        return ((Number) scalar("SELECT ROW_VERSION FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId))).intValue();
    }

    public String statusOf(int policyId) throws Exception {
        return (String) scalar("SELECT STATUS_CODE FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
    }

    public Ctx ctx(Connection c, String user) throws Exception {
        return t.ctx(c, user);
    }

    /** Moves the fixed clock to 09:00 on the given calendar day (month 1 to 12). */
    public void setDate(int year, int month, int day) {
        t.clock.set(new GregorianCalendar(year, month - 1, day, 9, 0, 0).getTimeInMillis());
    }

    // ------------------------------------------------------------------ assertions

    /** Money on the wire is a string and in the database a BigDecimal; both must read as the same two-decimal text. */
    public static void assertMoney(String expected, Object actual) {
        String text = actual instanceof BigDecimal ? ((BigDecimal) actual).toPlainString() : String.valueOf(actual);
        assertEquals(expected, text);
    }

    // ------------------------------------------------------------------ customers, properties, quotes

    public int newCustomer(String last, String first, int credit) {
        Map<String, Object> d = ok("agent1", "customer", "create", "firstName", first, "lastName", last, "dateOfBirth",
                "1980-04-12", "addressLine1", "12 Test Lane", "city", "Denver", "stateCode", "CO", "postalCode", "80202",
                "creditScore", Integer.valueOf(credit));
        return ((Number) map(d.get("customer")).get("customerId")).intValue();
    }

    public static Map<String, Object> propertyDefaults(int customerId) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("customerId", Integer.valueOf(customerId));
        m.put("addressLine1", "100 Maple Street");
        m.put("city", "Denver");
        m.put("stateCode", "CO");
        m.put("postalCode", "80202");
        m.put("propertyType", "SINGLE_FAMILY");
        m.put("yearBuilt", Integer.valueOf(2010));
        m.put("squareFeet", Integer.valueOf(2000));
        m.put("stories", Integer.valueOf(2));
        m.put("constructionType", "FRAME");
        m.put("roofType", "ASPHALT");
        m.put("roofYear", Integer.valueOf(2018));
        m.put("protectionClass", Integer.valueOf(4));
        m.put("protectiveDevices", "SMOKE");
        m.put("territoryCode", "CO1");
        m.put("replacementValue", "300000.00");
        m.put("priorClaims5yr", Integer.valueOf(0));
        return m;
    }

    /** Creates a property through property/create; overrides replace the defaults. */
    public int newProperty(int customerId, Map<String, Object> overrides) {
        Map<String, Object> m = propertyDefaults(customerId);
        if (overrides != null) {
            m.putAll(overrides);
        }
        Map<String, Object> d = okMap("agent1", "property", "create", m);
        return ((Number) map(d.get("property")).get("propertyId")).intValue();
    }

    /** DWELL 300000, OTHSTR 30000, PERSPROP 150000, LOSSUSE 60000, LIAB 300000, MEDPAY 5000. */
    public static List<Object> defaultCoverages() {
        return coverages("DWELL", "300000.00", "OTHSTR", "30000.00", "PERSPROP", "150000.00", "LOSSUSE", "60000.00",
                "LIAB", "300000.00", "MEDPAY", "5000.00");
    }

    public static List<Object> coverages(String... codeAndLimit) {
        List<Object> out = new ArrayList<Object>();
        for (int i = 0; i < codeAndLimit.length; i += 2) {
            Map<String, Object> c = new LinkedHashMap<String, Object>();
            c.put("coverageCode", codeAndLimit[i]);
            c.put("limitAmt", codeAndLimit[i + 1]);
            out.add(c);
        }
        return out;
    }

    /** A complete quote request for the fixture customer and property: HO3, 12 months from 2026-06-01, ANNUAL. */
    public Map<String, Object> quoteBody() {
        return quoteBody(customerId, propertyId);
    }

    public Map<String, Object> quoteBody(int forCustomer, int forProperty) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("customerId", Integer.valueOf(forCustomer));
        m.put("propertyId", Integer.valueOf(forProperty));
        m.put("agentId", Integer.valueOf(agentId));
        m.put("policyType", "HO3");
        m.put("termMonths", Integer.valueOf(12));
        m.put("effectiveDate", "2026-06-01");
        m.put("deductible", Integer.valueOf(1000));
        m.put("paymentPlanCode", "ANNUAL");
        m.put("coverages", defaultCoverages());
        return m;
    }

    /** Creates a quote through policy/quote and returns the policy id. */
    public int quote(Map<String, Object> request) {
        Map<String, Object> d = okMap("agent1", "policy", "quote", request);
        return ((Number) map(d.get("policy")).get("policyId")).intValue();
    }

    public int quote() {
        return quote(quoteBody());
    }

    /**
     * Binds a QUOTE without the API: status ACTIVE (BOUND when the effective date is after today), invoices,
     * new-business commission and the PREMIUM_BILLED ledger entry, as the bind action does, but without the
     * reinsurance cession. Used where a test needs an in-force policy and is not about the bind action.
     */
    public void bindDirect(int policyId) throws Exception {
        Connection c = open();
        try {
            Ctx ctx = t.ctx(c, "fixture");
            Map<String, Object> pol = PolicyService.lock(ctx, policyId);
            String target = ((java.sql.Date) pol.get("effectiveDate")).after(ctx.today()) ? "BOUND" : "ACTIVE";
            Sql.update(c, "UPDATE POLICY SET BOUND_AT = ?, BOUND_BY = ? WHERE POLICY_ID = ?", ctx.now(), "fixture",
                    Integer.valueOf(policyId));
            PolicyService.moveTo(ctx, policyId, target, "BIND", "fixture bind");
            BillingService.generateInvoices(ctx, policyId);
            BillingService.recordCommission(ctx, policyId, "NEW");
            Ledger.post(c, ctx.now(), Ledger.PREMIUM_BILLED, Integer.valueOf(policyId), null,
                    (BigDecimal) pol.get("totalPremium"), (String) pol.get("policyNo"), "fixture");
            c.commit();
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** A default quote, bound directly (ANNUAL plan unless the override changes it). */
    public int activePolicy(Map<String, Object> overrides) throws Exception {
        Map<String, Object> m = quoteBody();
        if (overrides != null) {
            m.putAll(overrides);
        }
        int id = quote(m);
        bindDirect(id);
        return id;
    }

    public int activePolicy() throws Exception {
        return activePolicy(null);
    }

    // ------------------------------------------------------------------ fresh customers, audit and response helpers

    private int seq;

    /** Base-26 letters for a counter, so generated customer names stay alphabetic and unique. */
    private static String letters(int n) {
        StringBuilder sb = new StringBuilder();
        int v = n;
        do {
            sb.append((char) ('a' + v % 26));
            v /= 26;
        } while (v > 0);
        return sb.toString();
    }

    /**
     * A quote request for a brand-new customer with a brand-new property, so the multi-policy discount and the
     * premium of other tests never leak into this one. The credit score and the property fields can be changed.
     */
    public synchronized Map<String, Object> freshQuoteBody(int credit, Map<String, Object> propertyOverrides) {
        seq++;
        int cust = newCustomer("Fresh" + letters(seq), "Pat", credit);
        int prop = newProperty(cust, propertyOverrides);
        return quoteBody(cust, prop);
    }

    public Map<String, Object> freshQuoteBody() {
        return freshQuoteBody(700, null);
    }

    /** A new customer's default quote, bound directly: ACTIVE, one invoice on the ANNUAL plan. */
    public int freshActivePolicy() throws Exception {
        int id = quote(freshQuoteBody());
        bindDirect(id);
        return id;
    }

    /** Audit rows of one action and outcome on one policy (the entity id is the policy id). */
    public long auditFor(String action, String outcome, int policyId) throws Exception {
        return count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = ? AND ENTITY_ID = ?", action,
                outcome, String.valueOf(policyId));
    }

    public static String message(Map<String, Object> envelope) {
        return String.valueOf(map(envelope.get("error")).get("message"));
    }

    public static int intOf(Object o) {
        return ((Number) o).intValue();
    }

    /** The policy map of a response that carries one. */
    public static Map<String, Object> policyOf(Map<String, Object> data) {
        return map(data.get("policy"));
    }

    /**
     * A new customer's quote on the given plan and term, with the total premium forced to the given amount (null keeps
     * the rated one) and bound directly: ACTIVE, invoices written, new-business commission and ledger entry posted.
     */
    public int billedPolicy(String planCode, String total, int termMonths) throws Exception {
        Map<String, Object> m = freshQuoteBody();
        m.put("paymentPlanCode", planCode);
        m.put("termMonths", Integer.valueOf(termMonths));
        int id = quote(m);
        if (total != null) {
            exec("UPDATE POLICY SET TOTAL_PREMIUM = ? WHERE POLICY_ID = ?", new BigDecimal(total), Integer.valueOf(id));
        }
        bindDirect(id);
        return id;
    }

    public static Integer n(int v) {
        return Integer.valueOf(v);
    }

    public static String repeat(char ch, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(ch);
        }
        return sb.toString();
    }

    /** Asserts an E_VALIDATION envelope and returns its field map (field name to message). */
    public static Map<String, Object> fieldsOf(Map<String, Object> envelope) {
        assertEquals(String.valueOf(envelope), "E_VALIDATION", code(envelope));
        Object fields = map(envelope.get("error")).get("fields");
        org.junit.Assert.assertNotNull("a validation error names its fields: " + envelope, fields);
        return map(fields);
    }

    /** Adds an ACTIVE agent (no login) and returns its id. */
    public int addAgent(String code) throws Exception {
        exec("INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, EMAIL, PHONE, STATE_CODE, COMMISSION_RATE, STATUS_CODE) "
                + "VALUES (?,?,?,?,?,?,?)", code, "Agency " + code, code.toLowerCase() + "@example.test", "555-0111", "CO",
                new BigDecimal("0.1000"), "ACTIVE");
        return ((Number) scalar("SELECT AGENT_ID FROM AGENT WHERE AGENT_CODE = ?", code)).intValue();
    }

    /** The policy number of a policy id. */
    public String policyNo(int policyId) throws Exception {
        return (String) scalar("SELECT POLICY_NO FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
    }

    /** Invoice rows of a policy in installment order (database column names in lowerCamelCase). */
    public List<Map<String, Object>> invoices(int policyId) throws Exception {
        return rows("SELECT * FROM INVOICE WHERE POLICY_ID = ? ORDER BY INSTALLMENT_NO", Integer.valueOf(policyId));
    }

    /** A payment by check dated 2026-06-01, recorded through the API as bill1; returns the response data. */
    public Map<String, Object> pay(int policyId, String amount) {
        return ok("bill1", "billing", "pay", "policyId", Integer.valueOf(policyId), "amount", amount, "methodCode",
                "CHECK", "paymentDate", "2026-06-01");
    }

    /** Binds through the API as the agent, using the current row version. */
    public Map<String, Object> bindApi(int policyId) throws Exception {
        return ok("agent1", "policy", "bind", "policyId", Integer.valueOf(policyId), "rowVersion",
                Integer.valueOf(rowVersion(policyId)));
    }
}
