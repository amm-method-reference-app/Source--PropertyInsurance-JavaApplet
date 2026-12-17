package com.pinsure.server.claim;

import static org.junit.Assert.assertEquals;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.common.Json;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

/**
 * Shared set-up for the claim, subrogation, reinsurance and claim-job tests. It builds an embedded Derby database
 * with synthetic users (one or two per role), one customer, one property and one ACTIVE policy, and offers small
 * helpers that call the dispatcher and read the database. Policy, customer and property rows are written with direct
 * SQL so these tests do not depend on the policy or billing services.
 *
 * <p>The standard policy PL-T-0001 runs 2026-01-01 to 2027-01-01 with a base premium of 1000.00, a deductible of
 * 1000.00 and these limits: DWELL 300000.00, OTHSTR 30000.00, PERSPROP 150000.00, LOSSUSE 60000.00 and LIAB
 * 100000.00 (total insured value 540000.00). The fixed clock reads 2026-06-01 09:00.</p>
 */
public final class ClaimFixture {
    public static final String PW = "Winter2026x";
    /** A loss date inside the standard policy term, 12 days before the clock. */
    public static final String LOSS_DATE = "2026-05-20";
    public static final String TODAY = "2026-06-01";

    public final TestEnv t;
    public int agentId;
    public int customerId;
    public int propertyId;
    public int policyId;
    private int serial;
    private final Map<String, String> tokens = new HashMap<String, String>();

    private ClaimFixture(TestEnv t) {
        this.t = t;
    }

    /** A code block that runs with a request context and a connection that the fixture commits afterwards. */
    public interface Block {
        void run(Ctx ctx) throws Exception;
    }

    public static ClaimFixture create(String name) throws Exception {
        TestEnv t = TestEnv.create(name, "auth", "claim", "subro", "reins");
        t.user("adj1", PW, false, "ADJUSTER");
        t.user("adj2", PW, false, "ADJUSTER");
        t.user("mgr1", PW, false, "CLAIMS_MGR");
        t.user("mgr2", PW, false, "CLAIMS_MGR");
        t.user("uw1", PW, false, "UNDERWRITER");
        t.user("agent1", PW, false, "AGENT");
        t.user("aud1", PW, false, "AUDITOR");
        ClaimFixture f = new ClaimFixture(t);
        Timestamp now = t.clock.now();
        Connection c = t.env.db().open();
        try {
            f.agentId = Sql.insert(c, "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, STATE_CODE, COMMISSION_RATE, "
                    + "STATUS_CODE) VALUES (?,?,?,?,?)", "AG-T-01", "Synthetic Agency", "IL", new BigDecimal("0.1000"),
                    "ACTIVE");
            f.customerId = Sql.insert(c, "INSERT INTO CUSTOMER (CUSTOMER_NO, FIRST_NAME, LAST_NAME, DATE_OF_BIRTH, "
                    + "ADDRESS_LINE1, CITY, STATE_CODE, POSTAL_CODE, CREDIT_SCORE, RISK_TIER, STATUS_CODE, "
                    + "ROW_VERSION, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", "CU-T-0001", "Casey", "Testperson",
                    Dates.parse("1980-01-01"), "1 Test Way", "Springfield", "IL", "62701", Integer.valueOf(720),
                    "STANDARD", "ACTIVE", Integer.valueOf(1), now, "test", now, "test");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        f.propertyId = f.addProperty(0);
        f.policyId = f.addPolicy("PL-T-0001", "ACTIVE", "2026-01-01", "2027-01-01", "1000.00");
        return f;
    }

    // ------------------------------------------------------------------ fixture rows

    public int addProperty(int priorClaims) throws Exception {
        serial++;
        Connection c = t.env.db().open();
        try {
            int id = Sql.insert(c, "INSERT INTO PROPERTY (CUSTOMER_ID, ADDRESS_LINE1, CITY, STATE_CODE, POSTAL_CODE, "
                    + "PROPERTY_TYPE, YEAR_BUILT, SQUARE_FEET, STORIES, CONSTRUCTION_TYPE, ROOF_TYPE, ROOF_YEAR, "
                    + "PROTECTION_CLASS, PROTECTIVE_DEVICES, TERRITORY_CODE, REPLACEMENT_VALUE, PRIOR_CLAIMS_5YR, "
                    + "CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    Integer.valueOf(customerId), serial + " Test Way", "Springfield", "IL", "62701", "SINGLE_FAMILY",
                    Integer.valueOf(1995), Integer.valueOf(1800), Integer.valueOf(2), "FRAME", "ASPHALT",
                    Integer.valueOf(2015), Integer.valueOf(4), "SMOKE", "T1", new BigDecimal("320000.00"),
                    Integer.valueOf(priorClaims), t.clock.now(), "test");
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** A policy on the default property with the standard coverages; dates as yyyy-MM-dd. */
    public int addPolicy(String policyNo, String status, String effective, String expiration, String basePremium)
            throws Exception {
        return addPolicyOn(propertyId, policyNo, status, effective, expiration, basePremium, null);
    }

    public int addPolicyOn(int onProperty, String policyNo, String status, String effective, String expiration,
            String basePremium, Integer priorPolicyId) throws Exception {
        Timestamp now = t.clock.now();
        BigDecimal base = new BigDecimal(basePremium);
        Connection c = t.env.db().open();
        try {
            int id = Sql.insert(c, "INSERT INTO POLICY (POLICY_NO, CUSTOMER_ID, PROPERTY_ID, AGENT_ID, POLICY_TYPE, "
                    + "STATUS_CODE, EFFECTIVE_DATE, EXPIRATION_DATE, TERM_MONTHS, DEDUCTIBLE_AMT, PAYMENT_PLAN_CODE, "
                    + "BASE_PREMIUM, TAX_AMT, FEE_AMT, TOTAL_PREMIUM, PRIOR_POLICY_ID, ROW_VERSION, CREATED_AT, "
                    + "CREATED_BY, UPDATED_AT, UPDATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    policyNo, Integer.valueOf(customerId), Integer.valueOf(onProperty), Integer.valueOf(agentId),
                    "HO3", status, Dates.parse(effective), Dates.parse(expiration), Integer.valueOf(12),
                    new BigDecimal("1000.00"), "ANNUAL", base, new BigDecimal("20.00"), new BigDecimal("10.00"),
                    base.add(new BigDecimal("30.00")), priorPolicyId, Integer.valueOf(1), now, "test", now, "test");
            coverage(c, id, "DWELL", "300000.00");
            coverage(c, id, "OTHSTR", "30000.00");
            coverage(c, id, "PERSPROP", "150000.00");
            coverage(c, id, "LOSSUSE", "60000.00");
            coverage(c, id, "LIAB", "100000.00");
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    private static void coverage(Connection c, int policy, String code, String limit) throws Exception {
        Sql.update(c, "INSERT INTO POLICY_COVERAGE (POLICY_ID, COVERAGE_CODE, LIMIT_AMT, PREMIUM_AMT) VALUES (?,?,?,?)",
                Integer.valueOf(policy), code, new BigDecimal(limit), new BigDecimal("0.00"));
    }

    public void setCoverageLimit(int policy, String code, String limit) throws Exception {
        assertEquals(1, exec("UPDATE POLICY_COVERAGE SET LIMIT_AMT = ? WHERE POLICY_ID = ? AND COVERAGE_CODE = ?",
                new BigDecimal(limit), Integer.valueOf(policy), code));
    }

    public int addInvoice(int policy, String dueDate, String status) throws Exception {
        serial++;
        return insert("INSERT INTO INVOICE (INVOICE_NO, POLICY_ID, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, "
                + "LATE_FEE_AMT, STATUS_CODE, ISSUED_AT) VALUES (?,?,?,?,?,?,?,?,?)", "INV-T-" + serial,
                Integer.valueOf(policy), Integer.valueOf(serial), Dates.parse(dueDate), new BigDecimal("500.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), status, t.clock.now());
    }

    public int addEndorsement(int policy, String effective, String code, String oldLimit, String newLimit)
            throws Exception {
        serial++;
        return insert("INSERT INTO ENDORSEMENT (POLICY_ID, ENDORSEMENT_NO, EFFECTIVE_DATE, COVERAGE_CODE, OLD_LIMIT, "
                + "NEW_LIMIT, PREMIUM_CHANGE, DESCRIPTION, CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?)",
                Integer.valueOf(policy), Integer.valueOf(serial), Dates.parse(effective), code,
                new BigDecimal(oldLimit), new BigDecimal(newLimit), new BigDecimal("10.00"), "limit change",
                t.clock.now(), "test");
    }

    /** Makes every seeded treaty EXPIRED so a test can add exactly the treaties it wants. */
    public void expireSeededTreaties() throws Exception {
        exec("UPDATE TREATY SET STATUS_CODE = 'EXPIRED'");
    }

    public int addTreaty(String treatyNo, String type, String pct, String retention, String limit) throws Exception {
        return addTreaty(treatyNo, type, pct, retention, limit, "2020-01-01", "2035-12-31", "ACTIVE");
    }

    public int addTreaty(String treatyNo, String type, String pct, String retention, String limit, String effective,
            String expiration, String status) throws Exception {
        return insert("INSERT INTO TREATY (TREATY_NO, TREATY_NAME, TREATY_TYPE, REINSURER_NAME, EFFECTIVE_DATE, "
                + "EXPIRATION_DATE, CESSION_PCT, RETENTION_AMT, TREATY_LIMIT, STATUS_CODE) VALUES (?,?,?,?,?,?,?,?,?,?)",
                treatyNo, "Treaty " + treatyNo, type, "Sample Re (synthetic)", Dates.parse(effective),
                Dates.parse(expiration), new BigDecimal(pct), new BigDecimal(retention), new BigDecimal(limit),
                status);
    }

    // ------------------------------------------------------------------ API calls

    public static String body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return Json.stringify(m);
    }

    public String token(String user) {
        String token = tokens.get(user);
        if (token == null) {
            Map<String, Object> e = t.call("auth", "login", body("username", user, "password", PW), null);
            assertEquals("login of " + user, "OK", TestEnv.codeOf(e));
            token = (String) TestEnv.dataOf(e).get("token");
            tokens.put(user, token);
        }
        return token;
    }

    /** Forgets the cached sessions (use after moving the clock far ahead). */
    public void forgetTokens() {
        tokens.clear();
    }

    /** One API call as the named user; {@code user} null sends no token. */
    public Map<String, Object> call(String user, String module, String action, Object... kv) {
        return t.call(module, action, body(kv), user == null ? null : token(user));
    }

    public static Map<String, Object> ok(Map<String, Object> envelope) {
        assertEquals("expected success but got " + envelope.get("error"), "OK", TestEnv.codeOf(envelope));
        return TestEnv.dataOf(envelope);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> list(Object o) {
        return (List<Map<String, Object>>) o;
    }

    /** The field-error map of a failed envelope (empty map when there is none). */
    public static Map<String, Object> fields(Map<String, Object> envelope) {
        Map<String, Object> error = map(envelope.get("error"));
        Object f = error.get("fields");
        return f == null ? new LinkedHashMap<String, Object>() : map(f);
    }

    public static String message(Map<String, Object> envelope) {
        return String.valueOf(map(envelope.get("error")).get("message"));
    }

    public static int httpStatus(Map<String, Object> envelope) {
        return ((Number) envelope.get("httpStatus")).intValue();
    }

    public static int id(Object o) {
        return ((Number) o).intValue();
    }

    // ------------------------------------------------------------------ claim shortcuts

    /** Reports a claim on the standard policy as {@code user}; the police report flag is set. */
    public Map<String, Object> fnolCall(String user, String lossDate, String lossType, String estimate) {
        return call(user, "claim", "fnol", "policyId", Integer.valueOf(policyId), "lossDate", lossDate, "lossType",
                lossType, "lossDescription", "Synthetic test loss", "lossEstimate", estimate, "policeReportFlag",
                Boolean.TRUE);
    }

    /** A new claim (status FNOL) with the given estimate; returns the claim id. */
    public int fnol(String estimate) {
        return id(map(ok(fnolCall("adj1", LOSS_DATE, "WATER", estimate)).get("claim")).get("claimId"));
    }

    /** A new claim assigned to adj1 by mgr1 (status ASSIGNED, row version 2); returns the claim id. */
    public int assigned(String estimate) throws Exception {
        int claimId = fnol(estimate);
        ok(call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId), "assignedTo", "adj1", "rowVersion",
                Integer.valueOf(rowVersion(claimId))));
        return claimId;
    }

    /** An ASSIGNED claim whose reserve of {@code reserve} is approved (a manager decides when it is above the limit). */
    public int reserved(String estimate, String reserve) throws Exception {
        int claimId = assigned(estimate);
        approvedReserve(claimId, reserve);
        return claimId;
    }

    public void approvedReserve(int claimId, String amount) {
        Map<String, Object> data = ok(call("adj1", "claim", "reserve", "claimId", Integer.valueOf(claimId), "amount",
                amount, "reason", "Test reserve"));
        Map<String, Object> reserve = map(data.get("reserve"));
        if ("PENDING".equals(reserve.get("statusCode"))) {
            ok(call("mgr1", "claim", "reserveDecide", "reserveId", reserve.get("reserveId"), "approve", Boolean.TRUE));
        }
    }

    public Map<String, Object> payCall(String user, int claimId, String amount, String payeeType, String paymentType) {
        return call(user, "claim", "payment", "claimId", Integer.valueOf(claimId), "payeeName", "Test Payee",
                "payeeType", payeeType, "paymentType", paymentType, "amount", amount);
    }

    /** An INSURED indemnity payment requested by adj1; returns the payment id (success is asserted). */
    public int pay(int claimId, String amount) {
        return id(map(ok(payCall("adj1", claimId, amount, "INSURED", "INDEMNITY")).get("payment")).get("paymentId"));
    }

    /** A payment above the approval limit, requested by adj1 and approved by mgr1; returns the payment id. */
    public int payApproved(int claimId, String amount) {
        Map<String, Object> data = ok(payCall("adj1", claimId, amount, "INSURED", "INDEMNITY"));
        Map<String, Object> payment = map(data.get("payment"));
        if ("PENDING".equals(payment.get("statusCode"))) {
            ok(call("mgr1", "claim", "paymentDecide", "paymentId", payment.get("paymentId"), "approve", Boolean.TRUE));
        }
        return id(payment.get("paymentId"));
    }

    public int rowVersion(int claimId) throws Exception {
        return id(scalar("SELECT ROW_VERSION FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    public String claimNo(int claimId) throws Exception {
        return (String) scalar("SELECT CLAIM_NO FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
    }

    public String claimStatus(int claimId) throws Exception {
        return (String) scalar("SELECT STATUS_CODE FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
    }

    /** Total reserve, paid or recovered of a claim as plain text (for example "10000.00"). */
    public String claimMoney(int claimId, String column) throws Exception {
        return money(scalar("SELECT " + column + " FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    public static String money(Object o) {
        return o == null ? null : ((BigDecimal) o).toPlainString();
    }

    // ------------------------------------------------------------------ database

    public Object scalar(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.scalar(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public long count(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public List<Map<String, Object>> rows(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.list(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public Map<String, Object> row(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.one(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** Runs an INSERT, UPDATE or DELETE and commits. */
    public int exec(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            int n = Sql.update(c, sql, args);
            c.commit();
            return n;
        } finally {
            Db.closeQuietly(c);
        }
    }

    public int insert(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            int id = Sql.insert(c, sql, args);
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    public void setConfig(String key, String value) throws Exception {
        assertEquals("config key " + key, 1, exec("UPDATE APP_CONFIG SET CONFIG_VALUE = ? WHERE CONFIG_KEY = ?", value,
                key));
    }

    public long auditCount(String action, String outcome) throws Exception {
        return count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = ?", action, outcome);
    }

    public long auditCount(String action, String outcome, String entityType, Object entityId) throws Exception {
        return count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = ? AND ENTITY_TYPE = ? "
                + "AND ENTITY_ID = ?", action, outcome, entityType, String.valueOf(entityId));
    }

    // ------------------------------------------------------------------ service-level helpers

    /** Runs the block with a context for the stored user (or the system principal) and commits; rolls back on error. */
    public void runAs(String user, Block block) throws Exception {
        Connection c = t.env.db().open();
        try {
            block.run(t.ctx(c, user));
            c.commit();
        } catch (Exception ex) {
            c.rollback();
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /**
     * Runs a job the way the job runner does: one select in its own transaction, then each item in its own
     * transaction (commit on success, rollback on failure). Returns {read, ok, failed}.
     */
    public int[] runJob(Job job) throws Exception {
        Connection c = t.env.db().open();
        List<Object> items;
        try {
            items = job.select(t.ctx(c, "batch"));
            c.commit();
        } catch (Exception ex) {
            c.rollback();
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
        int ok = 0;
        int failed = 0;
        for (int i = 0; i < items.size(); i++) {
            Connection ic = t.env.db().open();
            try {
                job.process(t.ctx(ic, "batch"), items.get(i));
                ic.commit();
                ok++;
            } catch (Exception ex) {
                ic.rollback();
                failed++;
            } finally {
                Db.closeQuietly(ic);
            }
        }
        return new int[] {items.size(), ok, failed};
    }

    public List<Object> select(Job job) throws Exception {
        Connection c = t.env.db().open();
        try {
            List<Object> items = job.select(t.ctx(c, "batch"));
            c.commit();
            return items;
        } finally {
            Db.closeQuietly(c);
        }
    }
}
