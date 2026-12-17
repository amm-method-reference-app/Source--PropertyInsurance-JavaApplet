package com.pinsure.server.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Json;
import com.pinsure.server.ApiException;
import com.pinsure.server.Config;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Dispatcher;
import com.pinsure.server.Env;
import com.pinsure.server.Module;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

/** The gateway maps every dispatcher outcome to the contract's HTTP status and never throws. */
public class GatewayTest {
    private static final String PW = "Winter2026x";

    private TestEnv t;
    private Gateway gateway;
    private Logger logger;
    private Level savedLevel;
    private boolean savedParents;
    private final List<LogRecord> records = Collections.synchronizedList(new ArrayList<LogRecord>());
    private Handler handler;

    /** A module with one action per outcome the gateway has to map. */
    static final class Probe implements Module {
        private final String name;
        private final Map<String, String> actions = new LinkedHashMap<String, String>();

        Probe(String name) {
            this.name = name;
            actions.put("ok", null);
            actions.put("pub", Module.PUBLIC);
            actions.put("echo", null);
            actions.put("need", "DOC_EDIT");
            actions.put("state", null);
            actions.put("limit", null);
            actions.put("conflict", null);
            actions.put("dup", null);
            actions.put("locked", null);
            actions.put("notfound", null);
            actions.put("validate", null);
            actions.put("boom", null);
            actions.put("fatal", null);
        }

        public String name() {
            return name;
        }

        public Map<String, String> actions() {
            return actions;
        }

        public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if ("ok".equals(action)) {
                out.put("hello", "world");
                return out;
            }
            if ("pub".equals(action)) {
                String text = p.str("text", false, 200);
                p.check();
                out.put("text", text == null ? "" : text);
                out.put("length", Integer.valueOf(text == null ? 0 : text.length()));
                return out;
            }
            if ("echo".equals(action)) {
                String text = p.str("text", false, 100);
                p.check();
                out.put("length", Integer.valueOf(text == null ? 0 : text.length()));
                return out;
            }
            if ("need".equals(action)) {
                return out;
            }
            if ("state".equals(action)) {
                throw ApiException.state("Not in the right state.");
            }
            if ("limit".equals(action)) {
                throw ApiException.limit("Over the limit.");
            }
            if ("conflict".equals(action)) {
                throw ApiException.conflict("Changed by someone else.");
            }
            if ("dup".equals(action)) {
                throw new SQLException("duplicate key", "23505");
            }
            if ("locked".equals(action)) {
                throw new ApiException("E_LOCKED", "The account is locked.");
            }
            if ("notfound".equals(action)) {
                throw ApiException.notFound("Thing");
            }
            if ("validate".equals(action)) {
                p.str("name", true, 10);
                p.check();
                return out;
            }
            if ("boom".equals(action)) {
                throw new IllegalStateException("leaky-detail-xyz");
            }
            if ("fatal".equals(action)) {
                throw new Error("fatal-detail-xyz");
            }
            throw new IllegalArgumentException(action);
        }
    }

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("gateway", "auth");
        t.user("agent1", PW, false, "AGENT");
        t.user("auditor1", PW, false, "AUDITOR");
        Map<String, Module> modules = new HashMap<String, Module>();
        modules.put("auth", new ModuleRegistry().modules().get("auth"));
        modules.put("probe", new Probe("probe"));
        modules.put(repeat('p', 30), new Probe(repeat('p', 30)));
        modules.put(repeat('q', 31), new Probe(repeat('q', 31)));
        gateway = new Gateway(new Dispatcher(t.env, modules));

        logger = Logger.getLogger(Gateway.class.getName());
        savedLevel = logger.getLevel();
        savedParents = logger.getUseParentHandlers();
        logger.setLevel(Level.FINE);
        logger.setUseParentHandlers(false);
        handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
    }

    @After
    public void tearDown() {
        logger.removeHandler(handler);
        logger.setLevel(savedLevel);
        logger.setUseParentHandlers(savedParents);
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static Map<String, Object> parse(Gateway.Reply r) {
        return Json.parseObject(r.body);
    }

    @SuppressWarnings("unchecked")
    private static String code(Gateway.Reply r) {
        Map<String, Object> e = parse(r);
        if (Boolean.TRUE.equals(e.get("ok"))) {
            return "OK";
        }
        return (String) ((Map<String, Object>) e.get("error")).get("code");
    }

    @SuppressWarnings("unchecked")
    private static String message(Gateway.Reply r) {
        return (String) ((Map<String, Object>) parse(r).get("error")).get("message");
    }

    @SuppressWarnings("unchecked")
    private String login(String user) {
        Gateway.Reply r = gateway.handle("auth", "login", null, null,
                "{\"username\":\"" + user + "\",\"password\":\"" + PW + "\"}");
        assertEquals(r.body, 200, r.status);
        return (String) ((Map<String, Object>) parse(r).get("data")).get("token");
    }

    private long count(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.count(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    // ------------------------------------------------------------------ success and envelope

    @Test
    public void aSuccessfulCallIsStatus200WithTheDataEnvelope() {
        String token = login("agent1");
        Gateway.Reply r = gateway.handle("probe", "ok", token, "corr-ok", "{}");
        assertEquals(200, r.status);
        Map<String, Object> e = parse(r);
        assertEquals(Boolean.TRUE, e.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) e.get("data");
        assertEquals("world", data.get("hello"));
        assertEquals("corr-ok", e.get("correlationId"));
    }

    @Test
    public void aBlankOrMissingBodyIsAnEmptyObject() {
        String token = login("agent1");
        assertEquals(200, gateway.handle("probe", "ok", token, null, null).status);
        assertEquals(200, gateway.handle("probe", "ok", token, null, "").status);
        assertEquals(200, gateway.handle("probe", "ok", token, null, "   ").status);
    }

    @Test
    public void aPublicActionNeedsNoToken() {
        Gateway.Reply r = gateway.handle("auth", "login", null, null,
                "{\"username\":\"agent1\",\"password\":\"" + PW + "\"}");
        assertEquals(200, r.status);
    }

    // ------------------------------------------------------------------ status mapping

    @Test
    public void malformedJsonIs400Validation() {
        String token = login("agent1");
        String[] bad = {"{", "not json", "[1,2]", "{\"a\":}", "{\"a\":1} trailing", "{\u0000}", "}{", "null", "\"text\""};
        for (int i = 0; i < bad.length; i++) {
            Gateway.Reply r = gateway.handle("probe", "ok", token, null, bad[i]);
            assertEquals(bad[i], 400, r.status);
            assertEquals(bad[i], "E_VALIDATION", code(r));
        }
    }

    @Test
    public void aBodyOfOnlyControlCharactersIsTreatedAsBlankByTheDispatcher() {
        // Dispatcher.parseBody trims the text first, and trim() removes control characters: this is the
        // framework's rule for "no body", so the call runs with an empty object.
        String token = login("agent1");
        assertEquals(200, gateway.handle("probe", "ok", token, null, "\u0000").status);
        assertEquals(200, gateway.handle("probe", "ok", token, null, "\r\n\t").status);
    }

    @Test
    public void aFieldErrorIs400WithTheFieldNamed() {
        String token = login("agent1");
        Gateway.Reply r = gateway.handle("probe", "validate", token, null, "{}");
        assertEquals(400, r.status);
        assertEquals("E_VALIDATION", code(r));
        assertTrue(r.body, r.body.indexOf("\"name\"") >= 0);
        r = gateway.handle("probe", "validate", token, null, "{\"name\":\"far too long for the limit\"}");
        assertEquals(400, r.status);
    }

    @Test
    public void noTokenAnUnknownTokenAndAnExpiredTokenAre401() {
        Gateway.Reply none = gateway.handle("probe", "ok", null, null, "{}");
        assertEquals(401, none.status);
        assertEquals("E_AUTH", code(none));
        Gateway.Reply empty = gateway.handle("probe", "ok", "", null, "{}");
        assertEquals(401, empty.status);
        Gateway.Reply unknown = gateway.handle("probe", "ok", "no-such-token", null, "{}");
        assertEquals(401, unknown.status);
        assertEquals("E_AUTH", code(unknown));

        String token = login("agent1");
        assertEquals(200, gateway.handle("probe", "ok", token, null, "{}").status);
        t.clock.advanceMinutes(21);
        Gateway.Reply expired = gateway.handle("probe", "ok", token, null, "{}");
        assertEquals(401, expired.status);
        assertEquals("E_EXPIRED", code(expired));
    }

    @Test
    public void aMissingPermissionIs403AndIsAudited() throws Exception {
        String token = login("auditor1");
        Gateway.Reply r = gateway.handle("probe", "need", token, "corr-denied", "{}");
        assertEquals(403, r.status);
        assertEquals("E_DENIED", code(r));
        assertEquals(1L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' "
                + "AND CORRELATION_ID = ?", "probe/need", "corr-denied"));
        // the same user is fine where no permission is needed, and a user with the permission passes
        assertEquals(200, gateway.handle("probe", "ok", token, null, "{}").status);
        assertEquals(200, gateway.handle("probe", "need", login("agent1"), null, "{}").status);
    }

    @Test
    public void aLockedAccountErrorIs403() {
        String token = login("agent1");
        Gateway.Reply r = gateway.handle("probe", "locked", token, null, "{}");
        assertEquals(403, r.status);
        assertEquals("E_LOCKED", code(r));
    }

    @Test
    public void unknownModulesAndActionsAre404() {
        String token = login("agent1");
        Gateway.Reply module = gateway.handle("nomodule", "ok", token, null, "{}");
        assertEquals(404, module.status);
        assertEquals("E_NOT_FOUND", code(module));
        Gateway.Reply action = gateway.handle("probe", "noaction", token, null, "{}");
        assertEquals(404, action.status);
        assertEquals("E_NOT_FOUND", code(action));
        Gateway.Reply thing = gateway.handle("probe", "notfound", token, null, "{}");
        assertEquals(404, thing.status);
        assertEquals("Thing was not found.", message(thing));
    }

    @Test
    public void namesThatAreNotPlainWordsAre404WithoutReachingTheDispatcher() throws Exception {
        String token = login("agent1");
        long before = count("SELECT COUNT(*) FROM AUDIT_LOG");
        String[][] bad = {{null, "ok"}, {"probe", null}, {null, null}, {"", "ok"}, {"probe", ""}, {"a/b", "ok"},
            {"probe", "o/k"}, {"pro be", "ok"}, {"9probe", "ok"}, {"probe", "ok "}, {"..", "ok"}, {"probe", ".."},
            {"pro%2fbe", "ok"}, {"<script>", "ok"}, {"probe", "ok;drop"}, {"probé", "ok"},
            {repeat('q', 31), "ok"}, {"probe", repeat('a', 31)}, {"probe", "ok\n"}, {"pro\nbe", "ok"}};
        for (int i = 0; i < bad.length; i++) {
            Gateway.Reply r = gateway.handle(bad[i][0], bad[i][1], token, null, "{}");
            String label = bad[i][0] + "/" + bad[i][1];
            assertEquals(label, 404, r.status);
            assertEquals(label, "E_NOT_FOUND", code(r));
        }
        assertEquals(before, count("SELECT COUNT(*) FROM AUDIT_LOG"));
    }

    @Test
    public void aNameOfExactlyThirtyCharactersIsAccepted() {
        String token = login("agent1");
        assertEquals(200, gateway.handle(repeat('p', 30), "ok", token, null, "{}").status);
        assertEquals(404, gateway.handle(repeat('q', 31), "ok", token, null, "{}").status);
    }

    @Test
    public void theNotFoundMessageNeverRepeatsHostileCharacters() {
        Gateway.Reply r = gateway.handle("<img src=x onerror=alert(1)>", "a\r\nb", null, null, "{}");
        assertEquals(404, r.status);
        String m = message(r);
        assertTrue(m, m.indexOf('<') < 0 && m.indexOf('>') < 0 && m.indexOf('\n') < 0 && m.indexOf('\r') < 0);
        assertTrue(m, m.startsWith("Operation ") && m.endsWith(" was not found."));
        Gateway.Reply nulls = gateway.handle(null, null, null, null, "{}");
        assertEquals(404, nulls.status);
        assertEquals("Operation ?/? was not found.", message(nulls));
        Gateway.Reply longName = gateway.handle(repeat('x', 500), "ok", null, null, "{}");
        assertTrue(message(longName), message(longName).length() < 100);
    }

    @Test
    public void businessRefusalsAre409() {
        String token = login("agent1");
        String[][] cases = {{"state", "E_STATE"}, {"limit", "E_LIMIT"}, {"conflict", "E_CONFLICT"},
            {"dup", "E_DUPLICATE"}};
        for (int i = 0; i < cases.length; i++) {
            Gateway.Reply r = gateway.handle("probe", cases[i][0], token, null, "{}");
            assertEquals(cases[i][0], 409, r.status);
            assertEquals(cases[i][0], cases[i][1], code(r));
        }
    }

    @Test
    public void anUnexpectedExceptionIs500WithOnlyTheReference() throws Exception {
        String token = login("agent1");
        Gateway.Reply r = gateway.handle("probe", "boom", token, "corr-boom", "{}");
        assertEquals(500, r.status);
        assertEquals("E_INTERNAL", code(r));
        assertEquals("An internal error occurred. Reference corr-boom.", message(r));
        assertFalse(r.body, r.body.indexOf("leaky-detail-xyz") >= 0);
        assertFalse(r.body, r.body.indexOf("IllegalStateException") >= 0);
        assertEquals(1L, count("SELECT COUNT(*) FROM ERROR_LOG WHERE CORRELATION_ID = ?", "corr-boom"));
        assertEquals(1L, count("SELECT COUNT(*) FROM AUDIT_LOG WHERE CORRELATION_ID = ? AND OUTCOME = 'FAILURE'",
                "corr-boom"));
    }

    @Test
    public void anErrorThrownByAModuleIsStill500AndTheGatewayDoesNotThrow() {
        String token = login("agent1");
        Gateway.Reply r = gateway.handle("probe", "fatal", token, "corr-fatal", "{}");
        assertEquals(500, r.status);
        assertEquals("E_INTERNAL", code(r));
        assertEquals("An internal error occurred. Reference corr-fatal.", message(r));
        assertFalse(r.body, r.body.indexOf("fatal-detail-xyz") >= 0);
        assertEquals("corr-fatal", r.correlationId);
        // and it keeps working afterwards
        assertEquals(200, gateway.handle("probe", "ok", token, null, "{}").status);
    }

    @Test
    public void aGatewayWithoutADispatcherAnswers500InsteadOfThrowing() {
        Gateway broken = new Gateway(null);
        Gateway.Reply r = broken.handle("probe", "ok", "tok", "corr-null", "{}");
        assertEquals(500, r.status);
        assertEquals("E_INTERNAL", code(r));
        assertEquals("corr-null", r.correlationId);
    }

    @Test
    public void anUnreachableDatabaseIs500WithoutDatabaseDetails() {
        Config bad = t.env.config().with("db.url", "jdbc:derby:build/agents/writerA-docs-web-jobs/no-such-db-here");
        Env broken = new Env(bad, t.clock, new Db(bad));
        Map<String, Module> modules = new HashMap<String, Module>();
        modules.put("probe", new Probe("probe"));
        Gateway g = new Gateway(new Dispatcher(broken, modules));
        Gateway.Reply r = g.handle("probe", "ok", "tok", "corr-db", "{}");
        assertEquals(500, r.status);
        assertEquals("E_INTERNAL", code(r));
        assertFalse(r.body, r.body.indexOf("no-such-db-here") >= 0);
        assertFalse(r.body, r.body.indexOf("jdbc") >= 0);
    }

    // ------------------------------------------------------------------ correlation id

    @Test
    public void aValidCorrelationIdIsKeptInTheReplyAndTheEnvelope() {
        String[] ids = {"abc", "A1.b_2-c", "x", repeat('a', 40)};
        for (int i = 0; i < ids.length; i++) {
            Gateway.Reply r = gateway.handle("auth", "login", null, ids[i], "{\"username\":\"x\",\"password\":\"y\"}");
            assertEquals(ids[i], r.correlationId);
            assertEquals(ids[i], parse(r).get("correlationId"));
        }
    }

    @Test
    public void anInvalidCorrelationIdIsReplacedByAGeneratedOne() {
        String[] ids = {null, "", "has space", repeat('a', 41), "a/b", "<script>", "x\ny", "café", "a;b"};
        Set<String> seen = new HashSet<String>();
        for (int i = 0; i < ids.length; i++) {
            Gateway.Reply r = gateway.handle("probe", "noaction", null, ids[i], "{}");
            String label = String.valueOf(ids[i]);
            assertNotNull(label, r.correlationId);
            assertTrue(r.correlationId, r.correlationId.matches("g[a-z0-9]+-[0-9]+"));
            assertTrue(r.correlationId, r.correlationId.length() <= 40);
            assertEquals(r.correlationId, parse(r).get("correlationId"));
            assertTrue("unique " + r.correlationId, seen.add(r.correlationId));
        }
    }

    @Test
    public void theReferenceInAnInternalErrorIsTheCorrelationIdOfThatCall() {
        String token = login("agent1");
        Gateway.Reply r = gateway.handle("probe", "boom", token, null, "{}");
        assertEquals(500, r.status);
        assertTrue(message(r), message(r).indexOf("Reference " + r.correlationId + ".") >= 0);
    }

    // ------------------------------------------------------------------ error()

    @Test
    public void errorBuildsTheStandardEnvelope() {
        Gateway.Reply r = gateway.error(405, "E_VALIDATION", "Use POST for API calls.", "corr-405");
        assertEquals(405, r.status);
        assertEquals("corr-405", r.correlationId);
        Map<String, Object> e = parse(r);
        assertEquals(Boolean.FALSE, e.get("ok"));
        assertEquals("corr-405", e.get("correlationId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> err = (Map<String, Object>) e.get("error");
        assertEquals("E_VALIDATION", err.get("code"));
        assertEquals("Use POST for API calls.", err.get("message"));
        assertNotNull(err.get("fields"));
        Gateway.Reply generated = gateway.error(400, "E_VALIDATION", "x", "bad id with spaces");
        assertTrue(generated.correlationId, generated.correlationId.startsWith("g"));
    }

    // ------------------------------------------------------------------ logging

    @Test
    public void logLinesCarryNoBodyTokenPasswordOrExceptionText() {
        String token = login("agent1");
        String secretBody = "{\"text\":\"SECRET-BODY-VALUE\"}";
        gateway.handle("probe", "echo", token, "corr-1", secretBody);
        gateway.handle("probe", "boom", token, "corr-2", secretBody);
        gateway.handle("probe", "fatal", token, "corr-3", secretBody);
        gateway.handle("probe", "ok", "TOKEN-SECRET-777", "corr-4", secretBody);
        gateway.handle("auth", "login", null, "corr-5",
                "{\"username\":\"agent1\",\"password\":\"PASSWORD-SECRET-9\"}");
        gateway.handle("pro\nbe", "ok", token, "corr-6", secretBody);
        assertFalse(records.isEmpty());
        String[] forbidden = {token, "SECRET-BODY-VALUE", "PASSWORD-SECRET-9", "TOKEN-SECRET-777", "leaky-detail-xyz",
            "fatal-detail-xyz", PW};
        synchronized (records) {
            for (int i = 0; i < records.size(); i++) {
                LogRecord rec = records.get(i);
                String text = rec.getMessage();
                assertNotNull(text);
                for (int k = 0; k < forbidden.length; k++) {
                    assertFalse(text + " contains " + forbidden[k], text.indexOf(forbidden[k]) >= 0);
                }
                assertTrue(text, text.indexOf('\n') < 0 && text.indexOf('\r') < 0);
                assertNull("no stack trace is logged: " + text, rec.getThrown());
            }
        }
    }

    @Test
    public void onlyServerErrorsAreLoggedAboveFineLevel() {
        String token = login("agent1");
        gateway.handle("probe", "echo", token, "corr-a", "{}");
        gateway.handle("probe", "state", token, "corr-b", "{}");
        gateway.handle("probe", "noaction", token, "corr-c", "{}");
        gateway.handle("probe", "boom", token, "corr-d", "{}");
        synchronized (records) {
            boolean sawServerError = false;
            for (int i = 0; i < records.size(); i++) {
                LogRecord rec = records.get(i);
                String text = rec.getMessage();
                if (text.indexOf("corr-d") >= 0) {
                    assertEquals(text, Level.WARNING, rec.getLevel());
                    assertTrue(text, text.indexOf("status 500") >= 0);
                    sawServerError = true;
                } else if (text.indexOf("corr-a") >= 0 || text.indexOf("corr-b") >= 0) {
                    assertEquals(text, Level.FINE, rec.getLevel());
                }
                assertTrue(text, text.indexOf("corr-c") < 0 || rec.getLevel().intValue() <= Level.FINE.intValue());
            }
            assertTrue("a 500 is logged", sawServerError);
        }
    }

    @Test
    public void theFatalErrorLogLineNamesTheClassNotTheMessage() {
        String token = login("agent1");
        gateway.handle("probe", "fatal", token, "corr-f", "{}");
        boolean severe = false;
        synchronized (records) {
            for (int i = 0; i < records.size(); i++) {
                LogRecord rec = records.get(i);
                if (rec.getLevel() == Level.SEVERE) {
                    severe = true;
                    assertTrue(rec.getMessage(), rec.getMessage().indexOf("java.lang.Error") >= 0);
                    assertTrue(rec.getMessage(), rec.getMessage().indexOf("corr-f") >= 0);
                }
            }
        }
        assertTrue(severe);
    }
}
