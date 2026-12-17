package com.pinsure.server.docs;

import java.io.File;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.common.Json;
import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Dispatcher;
import com.pinsure.server.Env;
import com.pinsure.server.Module;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

/**
 * Shared set-up for the doc and corr tests: a fresh Derby database, an environment whose document folder is a
 * new folder under the agent's own build directory, and small helpers that insert the rows a test needs.
 */
final class DocFixtures {
    static final String PW = "Winter2026x";
    static final String ROOT = "build/agents/writerA-docs-web-jobs/testdocs/";

    final TestEnv t;
    final Env env;
    final Dispatcher dispatcher;
    final File dir;
    private int agentId;
    private int serial;

    private DocFixtures(TestEnv t, Env env, Dispatcher dispatcher, File dir) {
        this.t = t;
        this.env = env;
        this.dispatcher = dispatcher;
        this.dir = dir;
    }

    /** {@code configPairs} are extra key/value pairs for the configuration (for example files.maxBytes, 10). */
    static DocFixtures create(String name, String... configPairs) throws Exception {
        TestEnv t = TestEnv.create(name, "auth", "doc", "corr");
        File dir = new File(ROOT + name + "-" + System.nanoTime());
        Config config = t.env.config().with("files.dir", dir.getPath());
        for (int i = 0; i + 1 < configPairs.length; i += 2) {
            config = config.with(configPairs[i], configPairs[i + 1]);
        }
        Env env = new Env(config, t.clock, t.env.db());
        ModuleRegistry registry = new ModuleRegistry();
        Map<String, Module> modules = new HashMap<String, Module>();
        String[] names = {"auth", "doc", "corr"};
        for (int i = 0; i < names.length; i++) {
            modules.put(names[i], registry.modules().get(names[i]));
        }
        t.user("agent1", PW, false, "AGENT");
        t.user("auditor1", PW, false, "AUDITOR");
        t.user("admin1", PW, false, "ADMIN");
        return new DocFixtures(t, env, new Dispatcher(env, modules), dir);
    }

    // ------------------------------------------------------------------ calls

    static String body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return Json.stringify(m);
    }

    Map<String, Object> call(String module, String action, String json, String token) {
        Dispatcher.Response r = dispatcher.dispatch(module, action, json, token, null);
        Map<String, Object> envelope = Json.parseObject(r.body);
        envelope.put("httpStatus", Integer.valueOf(r.status));
        return envelope;
    }

    String login(String user) {
        Map<String, Object> e = call("auth", "login", body("username", user, "password", PW), null);
        return (String) TestEnv.dataOf(e).get("token");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Map<String, Object> envelope) {
        return (List<Map<String, Object>>) TestEnv.dataOf(envelope).get("rows");
    }

    // ------------------------------------------------------------------ database

    Object scalar(String sql, Object... args) throws Exception {
        Connection c = env.db().open();
        try {
            return Sql.scalar(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    long count(String sql, Object... args) throws Exception {
        Connection c = env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    void exec(String sql, Object... args) throws Exception {
        Connection c = env.db().open();
        try {
            Sql.update(c, sql, args);
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
    }

    List<Map<String, Object>> query(String sql, Object... args) throws Exception {
        Connection c = env.db().open();
        try {
            return Sql.list(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ fixtures

    int customer(String first, String last) throws Exception {
        Connection c = env.db().open();
        try {
            Timestamp now = t.clock.now();
            int id = Sql.insert(c, "INSERT INTO CUSTOMER (CUSTOMER_NO, FIRST_NAME, LAST_NAME, DATE_OF_BIRTH, "
                    + "ADDRESS_LINE1, CITY, STATE_CODE, POSTAL_CODE, CREDIT_SCORE, RISK_TIER, STATUS_CODE, CREATED_AT, "
                    + "CREATED_BY, UPDATED_AT, UPDATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    "C-" + (++serial), first, last, Dates.parse("1980-01-01"), "1 Test Street",
                    "Testville", "TX", "75001", Integer.valueOf(700), "STANDARD", "ACTIVE", now, "fixture", now,
                    "fixture");
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** A policy (with its own property and the shared test agent) for the customer; returns the POLICY_ID. */
    int policy(int customerId, String status, String totalPremium) throws Exception {
        Connection c = env.db().open();
        try {
            Timestamp now = t.clock.now();
            if (agentId == 0) {
                agentId = Sql.insert(c, "INSERT INTO AGENT (AGENT_CODE, AGENT_NAME, STATE_CODE, COMMISSION_RATE, "
                        + "STATUS_CODE) VALUES (?,?,?,?,?)", "AG-1", "Test Agent", "TX",
                        new BigDecimal("0.1000"), "ACTIVE");
            }
            int propertyId = Sql.insert(c, "INSERT INTO PROPERTY (CUSTOMER_ID, ADDRESS_LINE1, CITY, STATE_CODE, "
                    + "POSTAL_CODE, PROPERTY_TYPE, YEAR_BUILT, SQUARE_FEET, STORIES, CONSTRUCTION_TYPE, ROOF_TYPE, "
                    + "ROOF_YEAR, PROTECTION_CLASS, PROTECTIVE_DEVICES, TERRITORY_CODE, REPLACEMENT_VALUE, CREATED_AT, "
                    + "CREATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", Integer.valueOf(customerId),
                    "1 Test Street", "Testville", "TX", "75001", "SINGLE_FAMILY", Integer.valueOf(1990),
                    Integer.valueOf(1800), Integer.valueOf(1), "FRAME", "ASPHALT", Integer.valueOf(2015),
                    Integer.valueOf(4), "SMOKE", "T1", new BigDecimal("250000.00"), now, "fixture");
            BigDecimal total = new BigDecimal(totalPremium);
            int id = Sql.insert(c, "INSERT INTO POLICY (POLICY_NO, CUSTOMER_ID, PROPERTY_ID, AGENT_ID, POLICY_TYPE, "
                    + "STATUS_CODE, EFFECTIVE_DATE, EXPIRATION_DATE, TERM_MONTHS, DEDUCTIBLE_AMT, PAYMENT_PLAN_CODE, "
                    + "BASE_PREMIUM, TAX_AMT, FEE_AMT, TOTAL_PREMIUM, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", "HO-" + (++serial),
                    Integer.valueOf(customerId), Integer.valueOf(propertyId), Integer.valueOf(agentId), "HO3", status,
                    Dates.parse("2026-06-15"), Dates.parse("2027-06-15"), Integer.valueOf(12),
                    new BigDecimal("1000.00"), "ANNUAL", total, new BigDecimal("0.00"), new BigDecimal("0.00"), total,
                    now, "fixture", now, "fixture");
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    int claim(int policyId) throws Exception {
        Connection c = env.db().open();
        try {
            Timestamp now = t.clock.now();
            int id = Sql.insert(c, "INSERT INTO CLAIM (CLAIM_NO, POLICY_ID, LOSS_DATE, REPORTED_DATE, LOSS_TYPE, "
                    + "LOSS_DESCRIPTION, LOSS_ESTIMATE, STATUS_CODE, COMPLEXITY, DEDUCTIBLE_AMT, CREATED_AT, CREATED_BY, "
                    + "UPDATED_AT, UPDATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", "CL-" + (++serial),
                    Integer.valueOf(policyId), Dates.parse("2026-05-20"), Dates.parse("2026-05-21"), "WATER",
                    "Burst pipe (synthetic)", new BigDecimal("5000.00"), "FNOL", "SIMPLE", new BigDecimal("1000.00"),
                    now, "fixture", now, "fixture");
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    int invoice(int policyId, int installment, String dueDate, String due, String paid, String lateFee, String status)
            throws Exception {
        Connection c = env.db().open();
        try {
            int id = Sql.insert(c, "INSERT INTO INVOICE (INVOICE_NO, POLICY_ID, INSTALLMENT_NO, DUE_DATE, AMOUNT_DUE, "
                    + "AMOUNT_PAID, LATE_FEE_AMT, STATUS_CODE, ISSUED_AT) VALUES (?,?,?,?,?,?,?,?,?)",
                    "INV-" + (++serial), Integer.valueOf(policyId), Integer.valueOf(installment),
                    Dates.parse(dueDate), new BigDecimal(due), new BigDecimal(paid), new BigDecimal(lateFee), status,
                    t.clock.now());
            c.commit();
            return id;
        } finally {
            Db.closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ files

    /** Names in the document folder (empty when the folder was never created). */
    String[] files() {
        String[] names = dir.list();
        return names == null ? new String[0] : names;
    }

    /** Removes this test's document folder (inside the agent's own build directory). */
    void cleanUp() {
        String[] names = dir.list();
        if (names != null) {
            for (int i = 0; i < names.length; i++) {
                new File(dir, names[i]).delete();
            }
        }
        dir.delete();
    }
}
