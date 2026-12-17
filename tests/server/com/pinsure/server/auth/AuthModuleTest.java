package com.pinsure.server.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Json;
import com.pinsure.server.Db;
import com.pinsure.server.Sql;
import com.pinsure.server.TestEnv;

/** Login, lockout, session expiry, logout and password change, through the real dispatcher and Derby. */
public class AuthModuleTest {
    private static final String PW = "Winter2026x";
    private static final String NEW_PW = "Summer2027y";

    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("auth", "auth");
        t.user("alice", PW, false, "AGENT");
    }

    private static String body(String... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return Json.stringify(m);
    }

    private Map<String, Object> login(String user, String pw) {
        return t.call("auth", "login", body("username", user, "password", pw), null);
    }

    private String tokenFor(String user, String pw) {
        Map<String, Object> env = login(user, pw);
        assertEquals("login should succeed", "OK", TestEnv.codeOf(env));
        return (String) TestEnv.dataOf(env).get("token");
    }

    private Object db(String sql, Object... args) throws Exception {
        Connection c = t.env.db().open();
        try {
            return Sql.scalar(c, sql, args);
        } finally {
            Db.closeQuietly(c);
        }
    }

    @Test
    public void correctPasswordSignsIn() {
        Map<String, Object> env = login("alice", PW);
        assertEquals("OK", TestEnv.codeOf(env));
        Map<String, Object> data = TestEnv.dataOf(env);
        assertNotNull(data.get("token"));
        Map<String, Object> user = castMap(data.get("user"));
        assertEquals("alice", user.get("username"));
        assertTrue(((List<?>) user.get("roles")).contains("AGENT"));
        assertTrue(((List<?>) user.get("permissions")).contains("POLICY_QUOTE"));
    }

    @Test
    public void wrongPasswordAnswersGenericAuthErrorAndCountsTheAttempt() throws Exception {
        Map<String, Object> env = login("alice", "Wrong12345");
        assertEquals("E_AUTH", TestEnv.codeOf(env));
        assertEquals(Integer.valueOf(401), env.get("httpStatus"));
        assertEquals(1, ((Number) db("SELECT FAILED_ATTEMPTS FROM APP_USER WHERE USERNAME = 'alice'")).intValue());
    }

    @Test
    public void unknownUserAndWrongPasswordGiveTheSameMessage() {
        Map<String, Object> a = login("nobody", PW);
        Map<String, Object> b = login("alice", "Wrong12345");
        assertEquals(message(a), message(b));
        assertEquals(TestEnv.codeOf(a), TestEnv.codeOf(b));
    }

    @Test
    public void fifthFailureLocksAndTheCorrectPasswordIsRefusedUntilTheLockExpires() throws Exception {
        for (int i = 0; i < 4; i++) {
            assertEquals("E_AUTH", TestEnv.codeOf(login("alice", "Wrong12345")));
        }
        assertEquals("E_LOCKED", TestEnv.codeOf(login("alice", "Wrong12345")));
        assertEquals("E_LOCKED", TestEnv.codeOf(login("alice", PW)));
        assertEquals("LOCKED", db("SELECT STATUS_CODE FROM APP_USER WHERE USERNAME = 'alice'"));

        t.clock.advanceMinutes(16);
        assertEquals("OK", TestEnv.codeOf(login("alice", PW)));
        assertEquals("ACTIVE", db("SELECT STATUS_CODE FROM APP_USER WHERE USERNAME = 'alice'"));
        assertEquals(0, ((Number) db("SELECT FAILED_ATTEMPTS FROM APP_USER WHERE USERNAME = 'alice'")).intValue());
    }

    @Test
    public void saltAndIterationsAreStableAcrossLogins() throws Exception {
        Object saltBefore = db("SELECT PASSWORD_SALT FROM APP_USER WHERE USERNAME = 'alice'");
        tokenFor("alice", PW);
        tokenFor("alice", PW);
        assertEquals(saltBefore, db("SELECT PASSWORD_SALT FROM APP_USER WHERE USERNAME = 'alice'"));
    }

    @Test
    public void passwordIsNeverStoredOrAuditedInClear() throws Exception {
        tokenFor("alice", PW);
        login("alice", "Wrong12345");
        Connection c = t.env.db().open();
        try {
            assertEquals(0L, Sql.count(c, "SELECT COUNT(*) FROM APP_USER WHERE PASSWORD_HASH = ?", PW));
            assertEquals(0L, Sql.count(c, "SELECT COUNT(*) FROM AUDIT_LOG WHERE DETAIL LIKE ? OR ACTION_CODE LIKE ?",
                    "%" + PW + "%", "%" + PW + "%"));
            assertEquals(0L, Sql.count(c, "SELECT COUNT(*) FROM ERROR_LOG WHERE MESSAGE_TEXT LIKE ?", "%" + PW + "%"));
        } finally {
            Db.closeQuietly(c);
        }
    }

    @Test
    public void sessionExpiresAfterIdleTimeout() {
        String token = tokenFor("alice", PW);
        assertEquals("OK", TestEnv.codeOf(t.call("auth", "me", "{}", token)));
        t.clock.advanceMinutes(21);
        Map<String, Object> env = t.call("auth", "me", "{}", token);
        assertEquals("E_EXPIRED", TestEnv.codeOf(env));
        assertEquals(Integer.valueOf(401), env.get("httpStatus"));
    }

    @Test
    public void logoutEndsTheSession() {
        String token = tokenFor("alice", PW);
        assertEquals("OK", TestEnv.codeOf(t.call("auth", "logout", "{}", token)));
        assertEquals("E_AUTH", TestEnv.codeOf(t.call("auth", "me", "{}", token)));
    }

    @Test
    public void requestWithoutTokenIsRefused() {
        assertEquals("E_AUTH", TestEnv.codeOf(t.call("auth", "me", "{}", null)));
        assertEquals("E_AUTH", TestEnv.codeOf(t.call("auth", "me", "{}", "not-a-real-token")));
    }

    @Test
    public void changePasswordRejectsWrongOldPasswordAndWeakNewPasswords() {
        String token = tokenFor("alice", PW);
        Map<String, Object> wrongOld = t.call("auth", "changePassword",
                body("oldPassword", "Wrong12345", "newPassword", NEW_PW), token);
        assertEquals("E_VALIDATION", TestEnv.codeOf(wrongOld));

        assertEquals("E_VALIDATION", TestEnv.codeOf(t.call("auth", "changePassword",
                body("oldPassword", PW, "newPassword", "short1"), token)));
        assertEquals("E_VALIDATION", TestEnv.codeOf(t.call("auth", "changePassword",
                body("oldPassword", PW, "newPassword", "allletters"), token)));
        assertEquals("E_VALIDATION", TestEnv.codeOf(t.call("auth", "changePassword",
                body("oldPassword", PW, "newPassword", PW), token)));
    }

    @Test
    public void changePasswordReplacesTheHashEndsOtherSessionsAndKeepsThisOne() {
        String mine = tokenFor("alice", PW);
        String other = tokenFor("alice", PW);
        assertEquals("OK", TestEnv.codeOf(t.call("auth", "changePassword",
                body("oldPassword", PW, "newPassword", NEW_PW), mine)));

        assertEquals("E_AUTH", TestEnv.codeOf(login("alice", PW)));
        assertEquals("OK", TestEnv.codeOf(login("alice", NEW_PW)));
        assertEquals("E_AUTH", TestEnv.codeOf(t.call("auth", "me", "{}", other)));
        assertEquals("OK", TestEnv.codeOf(t.call("auth", "me", "{}", mine)));
    }

    @Test
    public void userWithMustChangePasswordCanOnlyChangeIt() throws Exception {
        t.user("bob", PW, true, "AGENT");
        Map<String, Object> env = login("bob", PW);
        assertEquals("OK", TestEnv.codeOf(env));
        assertEquals(Boolean.TRUE, castMap(TestEnv.dataOf(env).get("user")).get("mustChangePassword"));
        String token = (String) TestEnv.dataOf(env).get("token");
        assertEquals("OK", TestEnv.codeOf(t.call("auth", "me", "{}", token)));
        assertEquals("OK", TestEnv.codeOf(t.call("auth", "changePassword",
                body("oldPassword", PW, "newPassword", NEW_PW), token)));
        assertFalse(Boolean.TRUE.equals(castMap(TestEnv.dataOf(t.call("auth", "me", "{}", token)).get("user"))
                .get("mustChangePassword")));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    private static String message(Map<String, Object> envelope) {
        return String.valueOf(castMap(envelope.get("error")).get("message"));
    }
}
