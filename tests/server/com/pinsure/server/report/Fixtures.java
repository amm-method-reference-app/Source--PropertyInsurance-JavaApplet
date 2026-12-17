package com.pinsure.server.report;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.common.Json;
import com.pinsure.server.Db;
import com.pinsure.server.Dispatcher;
import com.pinsure.server.Env;
import com.pinsure.server.Module;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

/**
 * Shared helpers for the service tests (lookup, admin, dash, report, workflow): request bodies, sign-in, direct SQL
 * and small synthetic data records. Every data helper commits on its own connection, so the dispatcher under test
 * sees the rows exactly as it would see production data.
 */
public final class Fixtures {
    /** A password that meets the 10 character policy. */
    public static final String PW = "Winter2026x";

    private Fixtures() {
    }

    /** A JSON body from alternating names and values (String, Integer, Boolean or List values). */
    public static String body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return Json.stringify(m);
    }

    /** Signs the user in with {@link #PW} and returns the session token. */
    public static String token(TestEnv t, String user) {
        return token(t, user, PW);
    }

    public static String token(TestEnv t, String user, String password) {
        Map<String, Object> env = t.call("auth", "login", body("username", user, "password", password), null);
        if (!"OK".equals(TestEnv.codeOf(env))) {
            throw new IllegalStateException("sign-in of " + user + " failed: " + env);
        }
        return (String) TestEnv.dataOf(env).get("token");
    }

    /** Signs the user in and makes one call; returns the whole envelope. */
    public static Map<String, Object> as(TestEnv t, String user, String module, String action, Object... kv) {
        return t.call(module, action, body(kv), token(t, user));
    }

    public static String code(Map<String, Object> envelope) {
        return TestEnv.codeOf(envelope);
    }

    /** The field errors of a failed envelope (field name to message). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> fields(Map<String, Object> envelope) {
        Map<String, Object> err = (Map<String, Object>) envelope.get("error");
        Object f = err.get("fields");
        return f == null ? new LinkedHashMap<String, Object>() : (Map<String, Object>) f;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object o) {
        return (List<Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> rows(Map<String, Object> data) {
        return (List<Map<String, Object>>) data.get("rows");
    }

    // ------------------------------------------------------------------ direct SQL

    public static Object scalar(TestEnv t, String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.scalar(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public static long count(TestEnv t, String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    public static List<Map<String, Object>> query(TestEnv t, String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.list(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** Runs one INSERT, UPDATE or DELETE and commits. */
    public static int exec(TestEnv t, String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            int n = Sql.update(c, sql, args);
            c.commit();
            return n;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** Number of audit rows with this action and outcome. */
    public static long audits(TestEnv t, String action, String outcome) throws Exception {
        return count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = ?", action, outcome);
    }

    // ------------------------------------------------------------------ synthetic records

    private static int insert(TestEnv t, String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            int id = Sql.insert(c, sql, args);
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    public static BigDecimal dec(String s) {
        return new BigDecimal(s);
    }

    /**
     * A second dispatcher over the same database with a smaller {@code search.maxRows}, to prove that searches and
     * lists are bounded by the configured limit. It has its own sessions, so sign in through {@link #token(String)}.
     */
    public static final class Limited {
        private final Dispatcher dispatcher;

        public Limited(TestEnv t, int maxRows, String... moduleNames) {
            this(t, "search.maxRows", String.valueOf(maxRows), moduleNames);
        }

        /** The same database with one configuration key changed. */
        public Limited(TestEnv t, String key, String value, String... moduleNames) {
            Env env = new Env(t.env.config().with(key, value), t.clock, t.env.db());
            ModuleRegistry registry = new ModuleRegistry();
            Map<String, Module> modules = new HashMap<String, Module>();
            for (int i = 0; i < moduleNames.length; i++) {
                modules.put(moduleNames[i], registry.modules().get(moduleNames[i]));
            }
            dispatcher = new Dispatcher(env, modules);
        }

        public Map<String, Object> call(String module, String action, String json, String token) {
            Dispatcher.Response r = dispatcher.dispatch(module, action, json, token, null);
            Map<String, Object> envelope = Json.parseObject(r.body);
            envelope.put("httpStatus", Integer.valueOf(r.status));
            return envelope;
        }

        public String token(String user) {
            Map<String, Object> env = call("auth", "login", body("username", user, "password", PW), null);
            return (String) TestEnv.dataOf(env).get("token");
        }
    }

    public static int agent(TestEnv t, String code, String name, String status) throws Exception {
        return insert(t, "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, STATE_CODE, COMMISSION_RATE, STATUS_CODE) "
                + "VALUES (?,?,?,?,?)", code, name, "CO", dec("0.1000"), status);
    }

    public static int customer(TestEnv t, String no, String first, String last, String status) throws Exception {
        Timestamp now = t.clock.now();
        return insert(t, "INSERT INTO CUSTOMER (CUSTOMER_NO, FIRST_NAME, LAST_NAME, DATE_OF_BIRTH, ADDRESS_LINE1, CITY, "
                + "STATE_CODE, POSTAL_CODE, CREDIT_SCORE, RISK_TIER, STATUS_CODE, CREATED_AT, CREATED_BY, UPDATED_AT, "
                + "UPDATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", no, first, last, Dates.parse("1980-01-01"),
                "1 Test Street", "Denver", "CO", "80202", Integer.valueOf(700), "STANDARD", status, now, "seed", now,
                "seed");
    }

    public static int property(TestEnv t, int customerId) throws Exception {
        return insert(t, "INSERT INTO PROPERTY (CUSTOMER_ID, ADDRESS_LINE1, CITY, STATE_CODE, POSTAL_CODE, PROPERTY_TYPE, "
                + "YEAR_BUILT, SQUARE_FEET, STORIES, CONSTRUCTION_TYPE, ROOF_TYPE, ROOF_YEAR, PROTECTION_CLASS, "
                + "PROTECTIVE_DEVICES, TERRITORY_CODE, REPLACEMENT_VALUE, CREATED_AT, CREATED_BY) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", Integer.valueOf(customerId), "2 Test Street", "Denver",
                "CO", "80202", "SINGLE_FAMILY", Integer.valueOf(1990), Integer.valueOf(1800), Integer.valueOf(1),
                "FRAME", "ASPHALT", Integer.valueOf(2015), Integer.valueOf(4), "SMOKE", "T1", dec("300000.00"),
                t.clock.now(), "seed");
    }

    public static int policy(TestEnv t, String no, int customerId, int propertyId, int agentId, String type, String status,
            String effective, String expiration, String total) throws Exception {
        Timestamp now = t.clock.now();
        return insert(t, "INSERT INTO POLICY (POLICY_NO, CUSTOMER_ID, PROPERTY_ID, AGENT_ID, POLICY_TYPE, STATUS_CODE, "
                + "EFFECTIVE_DATE, EXPIRATION_DATE, TERM_MONTHS, DEDUCTIBLE_AMT, PAYMENT_PLAN_CODE, BASE_PREMIUM, "
                + "TAX_AMT, FEE_AMT, TOTAL_PREMIUM, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", no, Integer.valueOf(customerId),
                Integer.valueOf(propertyId), Integer.valueOf(agentId), type, status, Dates.parse(effective),
                Dates.parse(expiration), Integer.valueOf(12), dec("1000.00"), "ANNUAL", dec(total), dec("0.00"),
                dec("0.00"), dec(total), now, "seed", now, "seed");
    }

    /** A claim; {@code assignedTo} may be null. */
    public static int claim(TestEnv t, String no, int policyId, String lossDate, String reported, String status,
            String assignedTo, String reserve, String paid) throws Exception {
        Timestamp now = t.clock.now();
        String head = "INSERT INTO CLAIM (CLAIM_NO, POLICY_ID, LOSS_DATE, REPORTED_DATE, LOSS_TYPE, LOSS_DESCRIPTION, "
                + "LOSS_ESTIMATE, STATUS_CODE, COMPLEXITY, DEDUCTIBLE_AMT, TOTAL_RESERVE, TOTAL_PAID, CREATED_AT, "
                + "CREATED_BY, UPDATED_AT, UPDATED_BY";
        if (assignedTo == null) {
            return insert(t, head + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", no, Integer.valueOf(policyId),
                    Dates.parse(lossDate), Dates.parse(reported), "WATER", "Synthetic loss", dec("5000.00"), status,
                    "SIMPLE", dec("1000.00"), dec(reserve), dec(paid), now, "seed", now, "seed");
        }
        return insert(t, head + ", ASSIGNED_TO) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", no,
                Integer.valueOf(policyId), Dates.parse(lossDate), Dates.parse(reported), "WATER", "Synthetic loss",
                dec("5000.00"), status, "SIMPLE", dec("1000.00"), dec(reserve), dec(paid), now, "seed", now, "seed",
                assignedTo);
    }

    public static int invoice(TestEnv t, String no, int policyId, int installment, String due, String amountDue,
            String paid, String lateFee, String status) throws Exception {
        return insert(t, "INSERT INTO INVOICE (INVOICE_NO, POLICY_ID, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, AMOUNT_PAID, "
                + "LATE_FEE_AMT, STATUS_CODE, ISSUED_AT) VALUES (?,?,?,?,?,?,?,?,?)", no, Integer.valueOf(policyId),
                Integer.valueOf(installment), Dates.parse(due), dec(amountDue), dec(paid), dec(lateFee), status,
                t.clock.now());
    }

    /** A JOB_RUN row started at the given date and time text (yyyy-MM-dd), finished the same moment. */
    public static int jobRun(TestEnv t, String jobName, String day, String status) throws Exception {
        Timestamp at = Dates.timestamp(Dates.parse(day));
        return insert(t, "INSERT INTO JOB_RUN (JOB_NAME, STARTED_AT, FINISHED_AT, STATUS_CODE, ITEMS_READ, ITEMS_OK, "
                + "ITEMS_FAILED, MESSAGE_TEXT, TRIGGERED_BY) VALUES (?,?,?,?,?,?,?,?,?)", jobName, at, at, status,
                Integer.valueOf(1), Integer.valueOf(1), Integer.valueOf(0), "synthetic", "seed");
    }
}
