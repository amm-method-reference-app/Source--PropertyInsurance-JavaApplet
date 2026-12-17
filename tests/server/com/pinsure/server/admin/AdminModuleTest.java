package com.pinsure.server.admin;

import static com.pinsure.server.report.Fixtures.PW;
import static com.pinsure.server.report.Fixtures.as;
import static com.pinsure.server.report.Fixtures.audits;
import static com.pinsure.server.report.Fixtures.code;
import static com.pinsure.server.report.Fixtures.count;
import static com.pinsure.server.report.Fixtures.exec;
import static com.pinsure.server.report.Fixtures.fields;
import static com.pinsure.server.report.Fixtures.list;
import static com.pinsure.server.report.Fixtures.map;
import static com.pinsure.server.report.Fixtures.rows;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.sql.Timestamp;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Dates;
import com.pinsure.server.TestEnv;
import com.pinsure.server.jobs.JobRunner;
import com.pinsure.server.report.Fixtures;

/**
 * User administration, roles, settings, lookups, log searches, jobs and system information, through the real
 * dispatcher and an embedded Derby database.
 */
public class AdminModuleTest {
    private TestEnv t;

    @Before
    public void setUp() throws Exception {
        t = TestEnv.create("admin", "auth", "admin", "lookup");
        t.user("adam", PW, false, "ADMIN");
        t.user("alice", PW, false, "AGENT");
        t.user("bob", PW, false, "UNDERWRITER");
        t.user("audra", PW, false, "AUDITOR");
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> admin(String action, Object... kv) {
        return as(t, "adam", "admin", action, kv);
    }

    private int uid(String username) throws Exception {
        return ((Number) Fixtures.scalar(t, "SELECT USER_ID FROM APP_USER WHERE USERNAME = ?", username)).intValue();
    }

    private String config(String key) throws Exception {
        return (String) Fixtures.scalar(t, "SELECT CONFIG_VALUE FROM APP_CONFIG WHERE CONFIG_KEY = ?", key);
    }

    private static List<Object> roles(Object... r) {
        return Arrays.asList(r);
    }

    private Map<String, Object> create(String username, String... roleCodes) {
        Object[] r = new Object[roleCodes.length];
        System.arraycopy(roleCodes, 0, r, 0, r.length);
        return admin("userCreate", "username", username, "displayName", "New " + username, "email",
                username + "@example.test", "roles", roles(r));
    }

    private Map<String, Object> saveConfig(String key, String value) {
        return admin("configSave", "configKey", key, "configValue", value);
    }

    private void assertConfigRejected(String key, String value) throws Exception {
        String before = config(key);
        Map<String, Object> env = saveConfig(key, value);
        assertEquals(key + "=" + value, "E_VALIDATION", code(env));
        assertNotNull(key + "=" + value, fields(env).get("configValue"));
        assertEquals(before, config(key));
    }

    private void assertConfigStored(String key, String value, String stored) throws Exception {
        Map<String, Object> env = saveConfig(key, value);
        assertEquals(key + "=" + value, "OK", code(env));
        assertEquals(stored, config(key));
        assertEquals(stored, TestEnv.dataOf(env).get("configValue"));
    }

    private void seedAudit(String user, String action, String entityType, String entityId, String outcome, Timestamp at)
            throws Exception {
        exec(t, "INSERT INTO AUDIT_LOG (EVENT_TIME, USERNAME, ACTION_CODE, ENTITY_TYPE, ENTITY_ID, OUTCOME, DETAIL) "
                + "VALUES (?,?,?,?,?,?,?)", at, user, action, entityType, entityId, outcome, "seeded");
    }

    private static Timestamp at(String day, int hour) {
        return new Timestamp(Dates.parse(day).getTime() + hour * 3600000L);
    }

    // ------------------------------------------------------------------ authorization for every action

    @Test
    public void everyActionIsDeniedToAnAgentWithAnAuditRow() throws Exception {
        String[] actions = { "userList", "userCreate", "userUpdate", "userUnlock", "userResetPassword", "roles",
                "rolePermissionSave", "configList", "configSave", "lookupSave", "auditSearch", "errorSearch", "jobs",
                "jobHistory", "jobRun", "sysInfo" };
        for (int i = 0; i < actions.length; i++) {
            Map<String, Object> env = as(t, "alice", "admin", actions[i]);
            assertEquals(actions[i], "E_DENIED", code(env));
            assertEquals(actions[i], Integer.valueOf(403), env.get("httpStatus"));
            assertEquals(actions[i], 1L, audits(t, "admin/" + actions[i], "DENIED"));
        }
    }

    @Test
    public void auditorMaySearchLogsAndSeeJobsButNotManageUsersOrSettings() throws Exception {
        assertEquals("OK", code(as(t, "audra", "admin", "auditSearch")));
        assertEquals("OK", code(as(t, "audra", "admin", "errorSearch")));
        assertEquals("OK", code(as(t, "audra", "admin", "jobs")));
        assertEquals("OK", code(as(t, "audra", "admin", "jobHistory")));
        assertEquals("E_DENIED", code(as(t, "audra", "admin", "userList")));
        assertEquals("E_DENIED", code(as(t, "audra", "admin", "configSave", "configKey", "NSF_FEE", "configValue", "30")));
        assertEquals("E_DENIED", code(as(t, "audra", "admin", "sysInfo")));
        assertEquals("E_DENIED", code(as(t, "audra", "admin", "jobRun", "jobName", "RENEWAL")));
        assertEquals("25.00", config("NSF_FEE"));
    }

    @Test
    public void signInIsRequired() {
        Map<String, Object> env = t.call("admin", "userList", "{}", null);
        assertEquals("E_AUTH", code(env));
        assertEquals(Integer.valueOf(401), env.get("httpStatus"));
    }

    @Test
    public void unknownActionIsNotFound() {
        // Not in actions(): the dispatcher itself answers.
        assertEquals("E_NOT_FOUND", code(admin("dropEverything")));
    }

    // ------------------------------------------------------------------ users

    @Test
    public void userListShowsRolesAndNeverHashOrSalt() {
        Map<String, Object> env = admin("userList");
        assertEquals("OK", code(env));
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(env));
        assertEquals(4, rows.size());
        assertEquals("adam", rows.get(0).get("username"));
        assertEquals("alice", rows.get(1).get("username"));
        assertEquals("audra", rows.get(2).get("username"));
        assertEquals("bob", rows.get(3).get("username"));
        assertEquals(Arrays.asList((Object) "ADMIN"), rows.get(0).get("roles"));
        assertEquals(Boolean.FALSE, rows.get(0).get("mustChangePassword"));
        for (int i = 0; i < rows.size(); i++) {
            assertFalse(rows.get(i).containsKey("passwordHash"));
            assertFalse(rows.get(i).containsKey("passwordSalt"));
            assertFalse(rows.get(i).containsKey("hashIterations"));
        }
        assertFalse(env.toString().contains("passwordHash"));
    }

    @Test
    public void userListIsBoundedByTheConfiguredLimit() {
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "admin");
        Map<String, Object> env = small.call("admin", "userList", "{}", small.token("adam"));
        assertEquals("OK", code(env));
        assertEquals(2, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(env).get("truncated"));
        assertEquals(2, ((Number) TestEnv.dataOf(env).get("limit")).intValue());
    }

    @Test
    public void userCreateIssuesAOneTimePasswordAndForcesAChange() throws Exception {
        Map<String, Object> env = create("newbie", "AGENT");
        assertEquals("OK", code(env));
        Map<String, Object> data = TestEnv.dataOf(env);
        String temporary = (String) data.get("temporaryPassword");
        assertNotNull(temporary);
        assertTrue(temporary.length() >= 10);
        Map<String, Object> user = map(data.get("user"));
        assertEquals("newbie", user.get("username"));
        assertEquals("New newbie", user.get("displayName"));
        assertEquals("newbie@example.test", user.get("email"));
        assertEquals("ACTIVE", user.get("statusCode"));
        assertEquals(Boolean.TRUE, user.get("mustChangePassword"));
        assertEquals(Arrays.asList((Object) "AGENT"), user.get("roles"));
        assertFalse(user.containsKey("passwordHash"));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM USER_ROLE R JOIN APP_USER U ON U.USER_ID = R.USER_ID "
                + "WHERE U.USERNAME = 'newbie' AND R.ROLE_CODE = 'AGENT'"));
        assertEquals(1L, audits(t, "admin/userCreate", "SUCCESS"));
        assertEquals("adam", Fixtures.scalar(t, "SELECT USERNAME FROM AUDIT_LOG WHERE ACTION_CODE = 'admin/userCreate'"));
    }

    @Test
    public void theTemporaryPasswordIsNeverAuditedOrLogged() throws Exception {
        String temporary = (String) TestEnv.dataOf(create("quiet", "AGENT")).get("temporaryPassword");
        String reset = (String) TestEnv.dataOf(admin("userResetPassword", "userId", Integer.valueOf(uid("alice"))))
                .get("temporaryPassword");
        // a failed attempt writes ERROR_LOG too
        t.env.injectFailure("admin.userCreate");
        create("loud", "AGENT");
        t.env.clearFailures();
        String[] secrets = { temporary, reset };
        for (int i = 0; i < secrets.length; i++) {
            assertEquals(0L, count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE DETAIL LIKE ?", "%" + secrets[i] + "%"));
            assertEquals(0L, count(t, "SELECT COUNT(*) FROM ERROR_LOG WHERE MESSAGE_TEXT LIKE ? OR STACK_TEXT LIKE ?",
                    "%" + secrets[i] + "%", "%" + secrets[i] + "%"));
            assertEquals(0L, count(t, "SELECT COUNT(*) FROM APP_USER WHERE PASSWORD_HASH = ?", secrets[i]));
        }
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM AUDIT_LOG WHERE DETAIL LIKE '%assword%' AND DETAIL LIKE '%=%'"));
    }

    @Test
    public void aNewUserMustChangeThePasswordBeforeDoingAnythingElse() throws Exception {
        String temporary = (String) TestEnv.dataOf(create("newbie", "AGENT")).get("temporaryPassword");
        String token = Fixtures.token(t, "newbie", temporary);
        assertEquals("E_DENIED", code(t.call("lookup", "states", "{}", token)));
        assertEquals("OK", code(t.call("auth", "me", "{}", token)));
        Map<String, Object> change = t.call("auth", "changePassword",
                Fixtures.body("oldPassword", temporary, "newPassword", "Autumn2026yy"), token);
        assertEquals("OK", code(change));
        assertEquals("OK", code(t.call("lookup", "states", "{}", token)));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM APP_USER WHERE USERNAME = 'newbie' AND MUST_CHANGE_PASSWORD = 1"));
    }

    @Test
    public void temporaryPasswordsDiffer() {
        String a = (String) TestEnv.dataOf(create("first1", "AGENT")).get("temporaryPassword");
        String b = (String) TestEnv.dataOf(create("second2", "AGENT")).get("temporaryPassword");
        assertFalse(a.equals(b));
    }

    @Test
    public void userCreateNamesEveryMissingField() throws Exception {
        Map<String, Object> env = admin("userCreate");
        assertEquals("E_VALIDATION", code(env));
        assertEquals(Integer.valueOf(400), env.get("httpStatus"));
        assertNotNull(fields(env).get("username"));
        assertNotNull(fields(env).get("displayName"));
        assertNotNull(fields(env).get("roles"));
        assertEquals(4L, count(t, "SELECT COUNT(*) FROM APP_USER"));
        assertEquals(0L, audits(t, "admin/userCreate", "SUCCESS"));
    }

    @Test
    public void usernameLengthAndCharacterBoundaries() throws Exception {
        assertEquals("E_VALIDATION", code(create("ab", "AGENT")));
        assertEquals("OK", code(create("abc", "AGENT")));
        StringBuilder thirty = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            thirty.append('u');
        }
        assertEquals("OK", code(create(thirty.toString(), "AGENT")));
        Map<String, Object> env = create(thirty + "u", "AGENT");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("username"));
        env = create("bad name", "AGENT");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("username"));
        assertEquals("E_VALIDATION", code(create("x'; DROP TABLE APP_USER; --", "AGENT")));
        assertEquals("OK", code(create("first.last-1_x", "AGENT")));
    }

    @Test
    public void emailAndRoleAreChecked() throws Exception {
        Map<String, Object> env = admin("userCreate", "username", "mailer", "displayName", "Mailer", "email", "not-an-email",
                "roles", roles("AGENT"));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("email"));
        env = admin("userCreate", "username", "mailer", "displayName", "Mailer", "roles", roles("PIRATE"));
        assertEquals("E_VALIDATION", code(env));
        assertTrue(String.valueOf(fields(env).get("roles")).contains("PIRATE"));
        env = admin("userCreate", "username", "mailer", "displayName", "Mailer", "roles", roles());
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("roles"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM APP_USER WHERE USERNAME = 'mailer'"));
        // an e-mail address is optional
        env = admin("userCreate", "username", "mailer", "displayName", "Mailer", "roles", roles("AGENT"));
        assertEquals("OK", code(env));
        assertNull(map(TestEnv.dataOf(env).get("user")).get("email"));
    }

    @Test
    public void duplicateUsernameIsRefusedEvenWithDifferentCase() throws Exception {
        Map<String, Object> env = create("ALICE", "AGENT");
        assertEquals("E_DUPLICATE", code(env));
        assertEquals(Integer.valueOf(409), env.get("httpStatus"));
        assertNotNull(fields(env).get("username"));
        assertEquals(4L, count(t, "SELECT COUNT(*) FROM APP_USER"));
        assertEquals(1L, audits(t, "admin/userCreate", "FAILURE"));
    }

    @Test
    public void userCreateRollsBackCompletelyWhenAFailureIsInjected() throws Exception {
        t.env.injectFailure("admin.userCreate");
        Map<String, Object> env = create("ghost", "AGENT", "AUDITOR");
        assertEquals("E_INTERNAL", code(env));
        assertEquals(Integer.valueOf(500), env.get("httpStatus"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM APP_USER WHERE USERNAME = 'ghost'"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM USER_ROLE R LEFT JOIN APP_USER U ON U.USER_ID = R.USER_ID "
                + "WHERE U.USER_ID IS NULL"));
        assertEquals(4L, count(t, "SELECT COUNT(DISTINCT USER_ID) FROM USER_ROLE"));
        assertEquals(0L, audits(t, "admin/userCreate", "SUCCESS"));
        assertEquals(1L, audits(t, "admin/userCreate", "FAILURE"));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'admin/userCreate'"));
        t.env.clearFailures();
        assertEquals("OK", code(create("ghost", "AGENT")));
    }

    @Test
    public void userUpdateChangesDetailsAndRoles() throws Exception {
        int id = uid("bob");
        Map<String, Object> env = admin("userUpdate", "userId", Integer.valueOf(id), "displayName", "Robert B",
                "email", "robert@example.test", "roles", roles("ADJUSTER", "BILLING"));
        assertEquals("OK", code(env));
        Map<String, Object> user = map(TestEnv.dataOf(env).get("user"));
        assertEquals("Robert B", user.get("displayName"));
        assertEquals("robert@example.test", user.get("email"));
        assertEquals(Arrays.asList((Object) "ADJUSTER", "BILLING"), user.get("roles"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM USER_ROLE WHERE USER_ID = ? AND ROLE_CODE = 'UNDERWRITER'",
                Integer.valueOf(id)));
        assertEquals(1L, audits(t, "admin/userUpdate", "SUCCESS"));
    }

    @Test
    public void userUpdateCanClearTheEmail() throws Exception {
        int id = uid("bob");
        admin("userUpdate", "userId", Integer.valueOf(id), "email", "bob@example.test");
        Map<String, Object> env = admin("userUpdate", "userId", Integer.valueOf(id), "email", "");
        assertEquals("OK", code(env));
        assertNull(map(TestEnv.dataOf(env).get("user")).get("email"));
    }

    @Test
    public void userUpdateValidatesAndFindsTheUser() throws Exception {
        int id = uid("bob");
        Map<String, Object> env = admin("userUpdate", "userId", Integer.valueOf(id));
        assertEquals("E_VALIDATION", code(env));
        env = admin("userUpdate", "userId", Integer.valueOf(id), "statusCode", "RETIRED");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("statusCode"));
        env = admin("userUpdate", "displayName", "No id");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("userId"));
        env = admin("userUpdate", "userId", Integer.valueOf(id), "email", "broken");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("email"));
        env = admin("userUpdate", "userId", Integer.valueOf(id), "roles", roles("PIRATE"));
        assertEquals("E_VALIDATION", code(env));
        assertEquals("E_NOT_FOUND", code(admin("userUpdate", "userId", Integer.valueOf(99999), "displayName", "x")));
        assertEquals("bob (test)", Fixtures.scalar(t, "SELECT DISPLAY_NAME FROM APP_USER WHERE USER_ID = ?",
                Integer.valueOf(id)));
    }

    @Test
    public void theLastActiveAdministratorCannotBeDisabledLockedOrDemoted() throws Exception {
        int adam = uid("adam");
        Map<String, Object> env = admin("userUpdate", "userId", Integer.valueOf(adam), "statusCode", "DISABLED");
        assertEquals("E_STATE", code(env));
        assertEquals(Integer.valueOf(409), env.get("httpStatus"));
        assertEquals("E_STATE", code(admin("userUpdate", "userId", Integer.valueOf(adam), "statusCode", "LOCKED")));
        assertEquals("E_STATE", code(admin("userUpdate", "userId", Integer.valueOf(adam), "roles", roles("AGENT"))));
        assertEquals("ACTIVE", Fixtures.scalar(t, "SELECT STATUS_CODE FROM APP_USER WHERE USER_ID = ?",
                Integer.valueOf(adam)));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM USER_ROLE WHERE USER_ID = ? AND ROLE_CODE = 'ADMIN'",
                Integer.valueOf(adam)));
        assertEquals(3L, audits(t, "admin/userUpdate", "FAILURE"));
    }

    @Test
    public void anAdministratorMayBeDisabledWhenAnotherOneRemains() throws Exception {
        t.user("adele", PW, false, "ADMIN");
        Map<String, Object> env = admin("userUpdate", "userId", Integer.valueOf(uid("adele")), "statusCode", "DISABLED");
        assertEquals("OK", code(env));
        assertEquals("DISABLED", map(TestEnv.dataOf(env).get("user")).get("statusCode"));
        // now adam is the last one again
        assertEquals("E_STATE", code(admin("userUpdate", "userId", Integer.valueOf(uid("adam")), "statusCode", "DISABLED")));
    }

    @Test
    public void disablingAUserEndsTheirSessions() throws Exception {
        String bobToken = Fixtures.token(t, "bob");
        assertEquals("OK", code(t.call("auth", "me", "{}", bobToken)));
        int id = uid("bob");
        assertEquals("OK", code(admin("userUpdate", "userId", Integer.valueOf(id), "statusCode", "DISABLED")));
        assertEquals("E_AUTH", code(t.call("auth", "me", "{}", bobToken)));
        // reactivating does not bring the old session back
        assertEquals("OK", code(admin("userUpdate", "userId", Integer.valueOf(id), "statusCode", "ACTIVE")));
        assertEquals("E_AUTH", code(t.call("auth", "me", "{}", bobToken)));
        assertEquals("OK", code(t.call("auth", "me", "{}", Fixtures.token(t, "bob"))));
    }

    @Test
    public void reactivatingClearsTheFailedAttemptCounter() throws Exception {
        int id = uid("bob");
        exec(t, "UPDATE APP_USER SET STATUS_CODE = 'LOCKED', FAILED_ATTEMPTS = 5, LOCKED_UNTIL = ? WHERE USER_ID = ?",
                at("2026-07-01", 0), Integer.valueOf(id));
        assertEquals("OK", code(admin("userUpdate", "userId", Integer.valueOf(id), "statusCode", "ACTIVE")));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM APP_USER WHERE USER_ID = ? AND FAILED_ATTEMPTS = 0 "
                + "AND LOCKED_UNTIL IS NULL AND STATUS_CODE = 'ACTIVE'", Integer.valueOf(id)));
    }

    @Test
    public void userUpdateRollsBackWhenAFailureIsInjected() throws Exception {
        int id = uid("bob");
        t.env.injectFailure("admin.userUpdate");
        Map<String, Object> env = admin("userUpdate", "userId", Integer.valueOf(id), "displayName", "Changed",
                "roles", roles("BILLING"), "statusCode", "DISABLED");
        assertEquals("E_INTERNAL", code(env));
        assertEquals("bob (test)", Fixtures.scalar(t, "SELECT DISPLAY_NAME FROM APP_USER WHERE USER_ID = ?",
                Integer.valueOf(id)));
        assertEquals("ACTIVE", Fixtures.scalar(t, "SELECT STATUS_CODE FROM APP_USER WHERE USER_ID = ?", Integer.valueOf(id)));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM USER_ROLE WHERE USER_ID = ? AND ROLE_CODE = 'UNDERWRITER'",
                Integer.valueOf(id)));
        assertEquals(0L, audits(t, "admin/userUpdate", "SUCCESS"));
        assertEquals(1L, audits(t, "admin/userUpdate", "FAILURE"));
    }

    @Test
    public void userUnlockRestoresALockedAccount() throws Exception {
        int id = uid("bob");
        exec(t, "UPDATE APP_USER SET STATUS_CODE = 'LOCKED', FAILED_ATTEMPTS = 5, LOCKED_UNTIL = ? WHERE USER_ID = ?",
                at("2026-07-01", 0), Integer.valueOf(id));
        Map<String, Object> env = admin("userUnlock", "userId", Integer.valueOf(id));
        assertEquals("OK", code(env));
        Map<String, Object> user = map(TestEnv.dataOf(env).get("user"));
        assertEquals("ACTIVE", user.get("statusCode"));
        assertEquals(0, ((Number) user.get("failedAttempts")).intValue());
        assertNull(user.get("lockedUntil"));
        assertEquals("OK", code(t.call("auth", "login", Fixtures.body("username", "bob", "password", PW), null)));
        assertEquals(1L, audits(t, "admin/userUnlock", "SUCCESS"));
    }

    @Test
    public void userUnlockRefusesADisabledAccountAndUnknownIds() throws Exception {
        int id = uid("bob");
        exec(t, "UPDATE APP_USER SET STATUS_CODE = 'DISABLED' WHERE USER_ID = ?", Integer.valueOf(id));
        assertEquals("E_STATE", code(admin("userUnlock", "userId", Integer.valueOf(id))));
        assertEquals("DISABLED", Fixtures.scalar(t, "SELECT STATUS_CODE FROM APP_USER WHERE USER_ID = ?", Integer.valueOf(id)));
        assertEquals("E_NOT_FOUND", code(admin("userUnlock", "userId", Integer.valueOf(99999))));
        Map<String, Object> env = admin("userUnlock");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("userId"));
        assertEquals(0L, audits(t, "admin/userUnlock", "SUCCESS"));
    }

    @Test
    public void resetPasswordIssuesANewTemporaryPasswordAndEndsSessions() throws Exception {
        String old = Fixtures.token(t, "alice");
        int id = uid("alice");
        Map<String, Object> env = admin("userResetPassword", "userId", Integer.valueOf(id));
        assertEquals("OK", code(env));
        String temporary = (String) TestEnv.dataOf(env).get("temporaryPassword");
        assertNotNull(temporary);
        assertEquals(Boolean.TRUE, map(TestEnv.dataOf(env).get("user")).get("mustChangePassword"));
        assertEquals("E_AUTH", code(t.call("auth", "me", "{}", old)));
        assertEquals("E_AUTH", code(t.call("auth", "login", Fixtures.body("username", "alice", "password", PW), null)));
        String token = Fixtures.token(t, "alice", temporary);
        assertEquals("E_DENIED", code(t.call("lookup", "states", "{}", token)));
        assertEquals(1L, audits(t, "admin/userResetPassword", "SUCCESS"));
    }

    @Test
    public void resetPasswordRollsBackWhenAFailureIsInjected() throws Exception {
        int id = uid("alice");
        t.env.injectFailure("admin.userResetPassword");
        assertEquals("E_INTERNAL", code(admin("userResetPassword", "userId", Integer.valueOf(id))));
        assertEquals("OK", code(t.call("auth", "login", Fixtures.body("username", "alice", "password", PW), null)));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM APP_USER WHERE USER_ID = ? AND MUST_CHANGE_PASSWORD = 1",
                Integer.valueOf(id)));
        assertEquals(0L, audits(t, "admin/userResetPassword", "SUCCESS"));
        assertEquals(1L, audits(t, "admin/userResetPassword", "FAILURE"));
    }

    @Test
    public void resetPasswordOfAnUnknownUserIsNotFound() {
        assertEquals("E_NOT_FOUND", code(admin("userResetPassword", "userId", Integer.valueOf(99999))));
        assertEquals("E_VALIDATION", code(admin("userResetPassword", "userId", "abc")));
    }

    // ------------------------------------------------------------------ roles

    @Test
    public void rolesListsEveryRoleWithItsPermissions() {
        Map<String, Object> data = TestEnv.dataOf(admin("roles"));
        List<Object> roles = list(data.get("roles"));
        boolean admin = false;
        for (int i = 0; i < roles.size(); i++) {
            Map<String, Object> r = map(roles.get(i));
            if ("ADMIN".equals(r.get("roleCode"))) {
                admin = true;
                assertTrue(list(r.get("permissions")).contains("ADMIN_USERS"));
            }
            assertNotNull(r.get("roleName"));
        }
        assertTrue(admin);
        assertTrue(list(data.get("permissions")).contains("TASK_USE"));
    }

    @Test
    public void rolePermissionSaveReplacesTheGrantsAndAudits() throws Exception {
        Map<String, Object> env = admin("rolePermissionSave", "roleCode", "AGENT", "permissions",
                roles("DASHBOARD", "TASK_USE"));
        assertEquals("OK", code(env));
        assertEquals(2L, count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AGENT'"));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AGENT' "
                + "AND PERM_CODE = 'REPORT_RUN'"));
        assertEquals(2, list(map(TestEnv.dataOf(env)).get("permissions")).size());
        assertEquals(1L, audits(t, "admin/rolePermissionSave", "SUCCESS"));
        String detail = (String) Fixtures.scalar(t, "SELECT DETAIL FROM AUDIT_LOG "
                + "WHERE ACTION_CODE = 'admin/rolePermissionSave' AND OUTCOME = 'SUCCESS'");
        assertTrue(detail, detail.contains("REPORT_RUN"));
        // the change is live: an agent now loses the report permission
        assertEquals("E_DENIED", code(as(t, "alice", "admin", "userList")));
    }

    @Test
    public void rolePermissionSaveValidates() throws Exception {
        long before = count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION");
        Map<String, Object> env = admin("rolePermissionSave", "roleCode", "AGENT", "permissions", roles("FLY_PLANES"));
        assertEquals("E_VALIDATION", code(env));
        assertTrue(String.valueOf(fields(env).get("permissions")).contains("FLY_PLANES"));
        env = admin("rolePermissionSave", "roleCode", "AGENT");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("permissions"));
        env = admin("rolePermissionSave", "permissions", roles("TASK_USE"));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("roleCode"));
        assertEquals("E_NOT_FOUND", code(admin("rolePermissionSave", "roleCode", "PIRATE", "permissions", roles("TASK_USE"))));
        assertEquals(before, count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION"));
    }

    @Test
    public void theAdminRoleCannotLoseAdminUsers() throws Exception {
        Map<String, Object> env = admin("rolePermissionSave", "roleCode", "ADMIN", "permissions", roles("DASHBOARD"));
        assertEquals("E_STATE", code(env));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION WHERE ROLE_CODE = 'ADMIN' "
                + "AND PERM_CODE = 'ADMIN_USERS'"));
        assertEquals("OK", code(admin("userList")));
    }

    @Test
    public void rolePermissionSaveRollsBackWhenAFailureIsInjected() throws Exception {
        long before = count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AGENT'");
        t.env.injectFailure("admin.rolePermissionSave");
        assertEquals("E_INTERNAL", code(admin("rolePermissionSave", "roleCode", "AGENT", "permissions", roles("TASK_USE"))));
        assertEquals(before, count(t, "SELECT COUNT(*) FROM ROLE_PERMISSION WHERE ROLE_CODE = 'AGENT'"));
        assertEquals(0L, audits(t, "admin/rolePermissionSave", "SUCCESS"));
        assertEquals(1L, audits(t, "admin/rolePermissionSave", "FAILURE"));
    }

    // ------------------------------------------------------------------ settings

    @Test
    public void configListShowsEverySettingWithItsType() throws Exception {
        Map<String, Object> data = TestEnv.dataOf(admin("configList"));
        List<Map<String, Object>> rows = rows(data);
        assertEquals(count(t, "SELECT COUNT(*) FROM APP_CONFIG"), rows.size());
        assertEquals(Boolean.FALSE, data.get("truncated"));
        boolean money = false;
        boolean whole = false;
        boolean rate = false;
        for (int i = 0; i < rows.size(); i++) {
            String key = (String) rows.get(i).get("configKey");
            if ("FORM_1099_THRESHOLD".equals(key)) {
                money = "MONEY".equals(rows.get(i).get("valueType"));
                assertEquals("600.00", rows.get(i).get("configValue"));
            } else if ("FRAUD_SIU_THRESHOLD".equals(key)) {
                whole = "WHOLE".equals(rows.get(i).get("valueType"));
            } else if ("TAX_RATE".equals(key)) {
                rate = "RATE".equals(rows.get(i).get("valueType"));
            }
        }
        assertTrue(money);
        assertTrue(whole);
        assertTrue(rate);
    }

    @Test
    public void configSaveStoresNormalisedMoneyAndAudits() throws Exception {
        Map<String, Object> env = saveConfig("REFUND_APPROVAL_LIMIT", "7500");
        assertEquals("OK", code(env));
        assertEquals("7500.00", config("REFUND_APPROVAL_LIMIT"));
        Map<String, Object> data = TestEnv.dataOf(env);
        assertEquals("MONEY", data.get("valueType"));
        assertEquals("adam", data.get("updatedBy"));
        assertEquals("adam", Fixtures.scalar(t, "SELECT UPDATED_BY FROM APP_CONFIG WHERE CONFIG_KEY = 'REFUND_APPROVAL_LIMIT'"));
        assertEquals(1L, audits(t, "admin/configSave", "SUCCESS"));
        String detail = (String) Fixtures.scalar(t, "SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'admin/configSave'");
        assertTrue(detail, detail.contains("5000.00") && detail.contains("7500.00"));
        assertEquals("REFUND_APPROVAL_LIMIT", Fixtures.scalar(t, "SELECT ENTITY_ID FROM AUDIT_LOG "
                + "WHERE ACTION_CODE = 'admin/configSave'"));
    }

    @Test
    public void moneySettingsAcceptTwoDecimalsAndNothingFinerOrNegative() throws Exception {
        assertConfigStored("REFUND_APPROVAL_LIMIT", "1234.5", "1234.50");
        assertConfigStored("REFUND_APPROVAL_LIMIT", "0", "0.00");
        assertConfigStored("REFUND_APPROVAL_LIMIT", "100000000.00", "100000000.00");
        assertConfigRejected("REFUND_APPROVAL_LIMIT", "100000000.01");
        assertConfigRejected("REFUND_APPROVAL_LIMIT", "10.005");
        assertConfigRejected("REFUND_APPROVAL_LIMIT", "-0.01");
        assertConfigRejected("REFUND_APPROVAL_LIMIT", "12,50");
        assertConfigRejected("REFUND_APPROVAL_LIMIT", "ten");
        assertConfigRejected("REFUND_APPROVAL_LIMIT", "1e3");
        assertConfigStored("NSF_FEE", "10000", "10000.00");
        assertConfigRejected("NSF_FEE", "10000.01");
    }

    @Test
    public void wholeNumberSettingsHaveTheirOwnRanges() throws Exception {
        assertConfigStored("FRAUD_SIU_THRESHOLD", "0", "0");
        assertConfigStored("FRAUD_SIU_THRESHOLD", "100", "100");
        assertConfigRejected("FRAUD_SIU_THRESHOLD", "101");
        assertConfigRejected("FRAUD_SIU_THRESHOLD", "-1");
        assertConfigRejected("FRAUD_SIU_THRESHOLD", "70.5");
        assertConfigRejected("FRAUD_SIU_THRESHOLD", "seventy");
        assertConfigRejected("RENEWAL_LEAD_DAYS", "0");
        assertConfigStored("RENEWAL_LEAD_DAYS", "1", "1");
        assertConfigStored("RENEWAL_LEAD_DAYS", "365", "365");
        assertConfigRejected("RENEWAL_LEAD_DAYS", "366");
        assertConfigRejected("DECLINE_CREDIT_BELOW", "299");
        assertConfigStored("DECLINE_CREDIT_BELOW", "300", "300");
        assertConfigStored("DECLINE_CREDIT_BELOW", "850", "850");
        assertConfigRejected("DECLINE_CREDIT_BELOW", "851");
        assertConfigRejected("REFER_MIN_PROTECTION_CLASS", "0");
        assertConfigStored("REFER_MIN_PROTECTION_CLASS", "10", "10");
        assertConfigRejected("REFER_MIN_PROTECTION_CLASS", "11");
        assertConfigRejected("INVOICE_GRACE_DAYS", "91");
        assertConfigStored("INVOICE_GRACE_DAYS", "0", "0");
    }

    @Test
    public void rateSettingsKeepFourDecimals() throws Exception {
        assertConfigStored("TAX_RATE", "0.05", "0.0500");
        assertConfigStored("TAX_RATE", "0", "0.0000");
        assertConfigStored("TAX_RATE", "0.5", "0.5000");
        assertConfigRejected("TAX_RATE", "0.5001");
        assertConfigRejected("TAX_RATE", "0.12345");
        assertConfigRejected("TAX_RATE", "-0.01");
        assertConfigStored("MIN_ITV_PCT", "1", "1.0000");
        assertConfigRejected("MIN_ITV_PCT", "1.0001");
        assertConfigRejected("MIN_ITV_PCT", "eighty");
    }

    @Test
    public void configSaveRejectsMissingFieldsAndUnknownKeys() throws Exception {
        Map<String, Object> env = admin("configSave");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("configKey"));
        assertNotNull(fields(env).get("configValue"));
        env = admin("configSave", "configKey", "NSF_FEE", "configValue", "   ");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("configValue"));
        env = saveConfig("NO_SUCH_SETTING", "1");
        assertEquals("E_NOT_FOUND", code(env));
        assertEquals(Integer.valueOf(404), env.get("httpStatus"));
        assertEquals("25.00", config("NSF_FEE"));
        assertEquals(0L, audits(t, "admin/configSave", "SUCCESS"));
    }

    @Test
    public void aRejectedValueWritesNoSuccessAuditRow() throws Exception {
        assertConfigRejected("TAX_RATE", "9");
        assertEquals(0L, audits(t, "admin/configSave", "SUCCESS"));
    }

    @Test
    public void configSaveRollsBackWhenAFailureIsInjected() throws Exception {
        t.env.injectFailure("admin.configSave");
        assertEquals("E_INTERNAL", code(saveConfig("NSF_FEE", "30")));
        assertEquals("25.00", config("NSF_FEE"));
        assertEquals(0L, audits(t, "admin/configSave", "SUCCESS"));
        assertEquals(1L, audits(t, "admin/configSave", "FAILURE"));
    }

    // ------------------------------------------------------------------ lookups

    @Test
    public void lookupSaveCreatesThenUpdatesAndTheListSeesIt() throws Exception {
        Map<String, Object> env = admin("lookupSave", "category", "LOSS_TYPE", "lookupCode", "SINKHOLE", "label",
                "Sinkhole", "sortOrder", Integer.valueOf(9));
        assertEquals("OK", code(env));
        assertEquals("Sinkhole", TestEnv.dataOf(env).get("label"));
        assertEquals(1, ((Number) TestEnv.dataOf(env).get("activeFlag")).intValue());
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "list", "category", "LOSS_TYPE")));
        assertEquals("SINKHOLE", rows.get(rows.size() - 1).get("lookupCode"));

        env = admin("lookupSave", "category", "LOSS_TYPE", "lookupCode", "SINKHOLE", "label", "Sink hole",
                "activeFlag", Boolean.FALSE);
        assertEquals("OK", code(env));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'LOSS_TYPE' "
                + "AND LOOKUP_CODE = 'SINKHOLE'"));
        assertEquals("Sink hole", Fixtures.scalar(t, "SELECT LABEL FROM LOOKUP_VALUE WHERE LOOKUP_CODE = 'SINKHOLE'"));
        assertEquals(9, ((Number) Fixtures.scalar(t, "SELECT SORT_ORDER FROM LOOKUP_VALUE WHERE LOOKUP_CODE = 'SINKHOLE'"))
                .intValue());
        assertEquals(0, ((Number) Fixtures.scalar(t, "SELECT ACTIVE_FLAG FROM LOOKUP_VALUE WHERE LOOKUP_CODE = 'SINKHOLE'"))
                .intValue());
        rows = rows(TestEnv.dataOf(as(t, "alice", "lookup", "list", "category", "LOSS_TYPE")));
        assertEquals(8, rows.size());
        assertEquals(2L, audits(t, "admin/lookupSave", "SUCCESS"));
        assertEquals("LOSS_TYPE/SINKHOLE", Fixtures.scalar(t, "SELECT ENTITY_ID FROM AUDIT_LOG "
                + "WHERE ACTION_CODE = 'admin/lookupSave' ORDER BY AUDIT_ID DESC FETCH FIRST ROW ONLY"));
    }

    @Test
    public void lookupSaveValidates() throws Exception {
        Map<String, Object> env = admin("lookupSave");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("category"));
        assertNotNull(fields(env).get("lookupCode"));
        assertNotNull(fields(env).get("label"));
        env = admin("lookupSave", "category", "lower", "lookupCode", "has space", "label", "x");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("category"));
        assertNotNull(fields(env).get("lookupCode"));
        env = admin("lookupSave", "category", "X", "lookupCode", "Y", "label", "x", "sortOrder", Integer.valueOf(10000));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("sortOrder"));
        env = admin("lookupSave", "category", "X", "lookupCode", "Y", "label", "x", "activeFlag", Integer.valueOf(2));
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("activeFlag"));
        assertEquals("OK", code(admin("lookupSave", "category", "X", "lookupCode", "Y", "label", "x", "sortOrder",
                Integer.valueOf(9999), "activeFlag", Integer.valueOf(1))));
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'X'"));
    }

    @Test
    public void lookupSaveRollsBackWhenAFailureIsInjected() throws Exception {
        t.env.injectFailure("admin.lookupSave");
        assertEquals("E_INTERNAL", code(admin("lookupSave", "category", "LOSS_TYPE", "lookupCode", "SINKHOLE", "label", "x")));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE LOOKUP_CODE = 'SINKHOLE'"));
        assertEquals(0L, audits(t, "admin/lookupSave", "SUCCESS"));
        assertEquals(1L, audits(t, "admin/lookupSave", "FAILURE"));
    }

    // ------------------------------------------------------------------ audit and error searches

    @Test
    public void auditSearchFiltersAndOrdersNewestFirst() throws Exception {
        seedAudit("seedA", "policy/bind", "POLICY", "7", "SUCCESS", at("2026-05-01", 9));
        seedAudit("seedA", "policy/cancel", "POLICY", "8", "DENIED", at("2026-05-02", 9));
        seedAudit("seedB", "claim/open", "CLAIM", "7", "SUCCESS", at("2026-05-03", 9));
        seedAudit("seedB", "claim/close", "CLAIM", "9", "FAILURE", at("2026-05-04", 9));

        List<Map<String, Object>> rows = rows(TestEnv.dataOf(admin("auditSearch", "username", "seedA")));
        assertEquals(2, rows.size());
        assertEquals("policy/cancel", rows.get(0).get("actionCode"));
        assertEquals("policy/bind", rows.get(1).get("actionCode"));

        assertEquals(2, rows(TestEnv.dataOf(admin("auditSearch", "username", "SEEDB"))).size());
        assertEquals(4, rows(TestEnv.dataOf(admin("auditSearch", "username", "seed"))).size());
        assertEquals(2, rows(TestEnv.dataOf(admin("auditSearch", "actionCode", "CLAIM/"))).size());
        assertEquals(2, rows(TestEnv.dataOf(admin("auditSearch", "entityType", "claim"))).size());
        assertEquals(2, rows(TestEnv.dataOf(admin("auditSearch", "entityId", "7", "username", "seed"))).size());
        assertEquals(1, rows(TestEnv.dataOf(admin("auditSearch", "outcome", "DENIED", "username", "seed"))).size());
        assertEquals(1, rows(TestEnv.dataOf(admin("auditSearch", "outcome", "FAILURE", "username", "seed"))).size());
    }

    @Test
    public void auditSearchDateRangeIncludesBothEnds() throws Exception {
        seedAudit("seedA", "a/one", "X", "1", "SUCCESS", at("2026-05-10", 0));
        seedAudit("seedA", "a/two", "X", "2", "SUCCESS", at("2026-05-10", 23));
        seedAudit("seedA", "a/three", "X", "3", "SUCCESS", at("2026-05-11", 0));
        seedAudit("seedA", "a/zero", "X", "4", "SUCCESS", at("2026-05-09", 23));
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(admin("auditSearch", "username", "seedA", "fromDate",
                "2026-05-10", "toDate", "2026-05-10")));
        assertEquals(2, rows.size());
        assertEquals("a/two", rows.get(0).get("actionCode"));
        assertEquals("a/one", rows.get(1).get("actionCode"));
        assertEquals(1, rows(TestEnv.dataOf(admin("auditSearch", "username", "seedA", "fromDate", "2026-05-11"))).size());
        assertEquals(1, rows(TestEnv.dataOf(admin("auditSearch", "username", "seedA", "toDate", "2026-05-09"))).size());
    }

    @Test
    public void auditSearchRejectsBadFilters() {
        Map<String, Object> env = admin("auditSearch", "outcome", "MAYBE");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("outcome"));
        env = admin("auditSearch", "fromDate", "2026-05-10", "toDate", "2026-05-09");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("toDate"));
        env = admin("auditSearch", "fromDate", "10 May");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("fromDate"));
    }

    @Test
    public void auditSearchTreatsWildcardsAsPlainText() throws Exception {
        seedAudit("seedA", "policy/bind", "POLICY", "7", "SUCCESS", at("2026-05-01", 9));
        assertEquals(0, rows(TestEnv.dataOf(admin("auditSearch", "actionCode", "%"))).size());
        assertEquals(0, rows(TestEnv.dataOf(admin("auditSearch", "actionCode", "po_icy"))).size());
        assertEquals(0, rows(TestEnv.dataOf(admin("auditSearch", "username", "x' OR '1'='1"))).size());
    }

    @Test
    public void auditSearchWithNoMatchIsAnEmptyResult() {
        Map<String, Object> env = admin("auditSearch", "username", "nobody-at-all");
        assertEquals("OK", code(env));
        assertEquals(0, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.FALSE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void auditSearchIsBoundedByTheConfiguredLimit() throws Exception {
        for (int i = 0; i < 5; i++) {
            seedAudit("seedA", "bulk/row" + i, "X", String.valueOf(i), "SUCCESS", at("2026-05-01", i));
        }
        Fixtures.Limited small = new Fixtures.Limited(t, 3, "auth", "admin");
        Map<String, Object> env = small.call("admin", "auditSearch", Fixtures.body("username", "seedA"),
                small.token("adam"));
        assertEquals("OK", code(env));
        assertEquals(3, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(env).get("truncated"));
        assertEquals("bulk/row4", rows(TestEnv.dataOf(env)).get(0).get("actionCode"));
        // exactly at the limit is not truncated
        env = small.call("admin", "auditSearch", Fixtures.body("username", "seedA", "actionCode", "bulk/row0"),
                small.token("adam"));
        assertEquals(Boolean.FALSE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void errorSearchFiltersBySourceAndDate() throws Exception {
        exec(t, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, USERNAME, CORRELATION_ID) VALUES (?,?,?,?,?)",
                at("2026-05-01", 9), "claim/open", "first", "seedA", "c1");
        exec(t, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, USERNAME, CORRELATION_ID) VALUES (?,?,?,?,?)",
                at("2026-05-05", 9), "job RENEWAL", "second", "batch", "c2");
        exec(t, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, USERNAME, CORRELATION_ID) VALUES (?,?,?,?,?)",
                at("2026-05-09", 9), "claim/close", "third", "seedA", "c3");
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(admin("errorSearch")));
        assertEquals(3, rows.size());
        assertEquals("third", rows.get(0).get("messageText"));
        assertEquals(2, rows(TestEnv.dataOf(admin("errorSearch", "source", "CLAIM"))).size());
        assertEquals(1, rows(TestEnv.dataOf(admin("errorSearch", "source", "renewal"))).size());
        assertEquals(1, rows(TestEnv.dataOf(admin("errorSearch", "fromDate", "2026-05-05", "toDate", "2026-05-05"))).size());
        assertEquals(0, rows(TestEnv.dataOf(admin("errorSearch", "source", "%"))).size());
        assertEquals("E_VALIDATION", code(admin("errorSearch", "fromDate", "2026-05-05", "toDate", "2026-05-01")));
    }

    @Test
    public void errorSearchIsBoundedByTheConfiguredLimit() throws Exception {
        for (int i = 0; i < 4; i++) {
            exec(t, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT) VALUES (?,?,?)", at("2026-05-01", i),
                    "bulk", "m" + i);
        }
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "admin");
        Map<String, Object> env = small.call("admin", "errorSearch", "{}", small.token("adam"));
        assertEquals(2, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(env).get("truncated"));
    }

    // ------------------------------------------------------------------ jobs

    @Test
    public void jobsListsTheContractJobs() throws Exception {
        Fixtures.jobRun(t, "RENEWAL", "2026-05-01", "SUCCESS");
        Fixtures.jobRun(t, "RENEWAL", "2026-05-02", "FAILED");
        Map<String, Object> data = TestEnv.dataOf(admin("jobs"));
        List<Object> jobs = list(data.get("jobs"));
        String[] names = { "RENEWAL", "EXPIRATION", "FRAUD_SCORING", "PAYMENT", "RESERVE_REVIEW", "REINSURANCE" };
        for (int i = 0; i < names.length; i++) {
            Map<String, Object> job = null;
            for (int j = 0; j < jobs.size(); j++) {
                if (names[i].equals(map(jobs.get(j)).get("name"))) {
                    job = map(jobs.get(j));
                }
            }
            assertNotNull(names[i], job);
            assertNotNull(names[i], job.get("description"));
            assertNotNull(names[i], job.get("schedule"));
            if ("RENEWAL".equals(names[i])) {
                assertEquals("2026-05-02 00:00:00 FAILED", job.get("lastRun"));
            } else {
                assertEquals("", job.get("lastRun"));
            }
        }
        assertEquals(jobs.size(), ((Number) data.get("count")).intValue());
    }

    @Test
    public void jobHistoryFiltersOrdersAndIsBounded() throws Exception {
        Fixtures.jobRun(t, "RENEWAL", "2026-05-01", "SUCCESS");
        Fixtures.jobRun(t, "PAYMENT", "2026-05-02", "SUCCESS");
        Fixtures.jobRun(t, "RENEWAL", "2026-05-03", "PARTIAL");
        List<Map<String, Object>> rows = rows(TestEnv.dataOf(admin("jobHistory")));
        assertEquals(3, rows.size());
        assertEquals("PARTIAL", rows.get(0).get("statusCode"));
        rows = rows(TestEnv.dataOf(admin("jobHistory", "jobName", "RENEWAL")));
        assertEquals(2, rows.size());
        assertEquals(0, rows(TestEnv.dataOf(admin("jobHistory", "jobName", "NO_SUCH_JOB"))).size());
        Fixtures.Limited small = new Fixtures.Limited(t, 2, "auth", "admin");
        Map<String, Object> env = small.call("admin", "jobHistory", "{}", small.token("adam"));
        assertEquals(2, rows(TestEnv.dataOf(env)).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(env).get("truncated"));
    }

    @Test
    public void jobRunRefusesUnknownAndMalformedNames() throws Exception {
        Map<String, Object> env = admin("jobRun", "jobName", "NO_SUCH_JOB");
        assertEquals("E_NOT_FOUND", code(env));
        assertEquals(Integer.valueOf(404), env.get("httpStatus"));
        env = admin("jobRun");
        assertEquals("E_VALIDATION", code(env));
        assertNotNull(fields(env).get("jobName"));
        assertEquals("E_VALIDATION", code(admin("jobRun", "jobName", "renewal")));
        assertEquals("E_VALIDATION", code(admin("jobRun", "jobName", "RENEWAL'; DROP TABLE JOB_RUN; --")));
        assertEquals(0L, count(t, "SELECT COUNT(*) FROM JOB_RUN"));
        assertEquals(0L, audits(t, "admin/jobRun", "SUCCESS"));
    }

    @Test
    public void jobRunRecordsTheRunAndAuditsIt() throws Exception {
        assertNotNull("the RENEWAL job class must be on the class path", JobRunner.find("RENEWAL"));
        Map<String, Object> env = admin("jobRun", "jobName", "RENEWAL");
        assertEquals("OK", code(env));
        Map<String, Object> run = map(TestEnv.dataOf(env).get("run"));
        assertEquals("RENEWAL", run.get("jobName"));
        assertEquals("adam", run.get("triggeredBy"));
        assertEquals(String.valueOf(run.get("messageText")), "SUCCESS", run.get("statusCode")); // the test data has no policy due
        assertEquals(1L, count(t, "SELECT COUNT(*) FROM JOB_RUN WHERE JOB_NAME = 'RENEWAL' AND TRIGGERED_BY = 'adam'"));
        assertEquals(1L, audits(t, "admin/jobRun", "SUCCESS"));
    }

    // ------------------------------------------------------------------ system information

    @Test
    public void sysInfoDescribesTheServerWithoutSecrets() {
        Map<String, Object> env = admin("sysInfo");
        assertEquals("OK", code(env));
        Map<String, Object> data = TestEnv.dataOf(env);
        assertNotNull(data.get("javaVersion"));
        assertNotNull(data.get("serverInfo"));
        assertNotNull(data.get("startedAt"));
        assertEquals("embedded", data.get("dbUrlHost"));
        assertTrue(String.valueOf(data.get("database")).toLowerCase().contains("derby"));
        assertEquals("2026-06-01 09:00:00", data.get("serverTime"));
        assertEquals(Boolean.TRUE, data.get("schedulerEnabled"));
        assertTrue(((Number) data.get("activeSessions")).intValue() >= 1);
        assertEquals(200, ((Number) data.get("maxRows")).intValue());
        assertFalse(data.toString().contains("testdb"));
        assertFalse(data.toString().toLowerCase().contains("password"));
    }

    @Test
    public void hostOfShowsOnlyTheHostAndPort() {
        assertEquals("embedded", AdminModule.hostOf("jdbc:derby:build/testdb/x/db;create=true"));
        assertEquals("dbhost:1527", AdminModule.hostOf("jdbc:derby://dbhost:1527/pins;create=true"));
        assertEquals("dbhost:1527", AdminModule.hostOf("jdbc:derby://user:secret@dbhost:1527/pins"));
        assertEquals("dbhost:1527", AdminModule.hostOf("jdbc:derby://dbhost:1527;user=a;password=secret"));
        assertEquals("unknown", AdminModule.hostOf(null));
        assertFalse(AdminModule.hostOf("jdbc:derby://user:secret@dbhost:1527/pins").contains("secret"));
    }
}
