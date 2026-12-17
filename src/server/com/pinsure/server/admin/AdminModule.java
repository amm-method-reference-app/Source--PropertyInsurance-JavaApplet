package com.pinsure.server.admin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Env;
import com.pinsure.server.Job;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Passwords;
import com.pinsure.server.Sql;
import com.pinsure.server.Users;
import com.pinsure.server.jobs.JobRunner;

/**
 * Administration: users and roles, business settings, lookup maintenance, log searches and jobs.
 *
 * <p>Passwords are never returned except as a one-time temporary password in the response of {@code userCreate} and
 * {@code userResetPassword}. That value is never written to the audit log, the error log or any other store; the
 * account is flagged so that the user must choose a new password at the first sign-in. Hashes and salts are never
 * selected.
 *
 * <p>Searches are bounded by the configured {@code search.maxRows} and say so in {@code truncated}. Every change
 * writes an audit row in the same transaction as the change.
 */
public final class AdminModule implements Module {
    private static final Map<String, String> ACTIONS;
    private static final Map<String, Rule> RULES;

    /** The jobs of the contract, in display order; used when a job class is not installed. */
    private static final String[] KNOWN_JOBS = {"RENEWAL", "EXPIRATION", "FRAUD_SCORING", "PAYMENT", "RESERVE_REVIEW",
        "REINSURANCE"};

    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9._-]{3,30}");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");
    private static final Pattern CODE = Pattern.compile("[A-Z0-9_]{1,30}");
    private static final Pattern WHOLE_TEXT = Pattern.compile("-?\\d{1,9}");
    private static final Pattern DECIMAL_TEXT = Pattern.compile("-?\\d{1,12}(\\.\\d{1,10})?");

    private static final String USER_COLUMNS = "USER_ID, USERNAME, DISPLAY_NAME, EMAIL, STATUS_CODE, FAILED_ATTEMPTS, "
            + "LOCKED_UNTIL, MUST_CHANGE_PASSWORD, LAST_LOGIN, CREATED_AT";
    private static final String RUN_COLUMNS = "RUN_ID, JOB_NAME, STARTED_AT, FINISHED_AT, STATUS_CODE, ITEMS_READ, "
            + "ITEMS_OK, ITEMS_FAILED, MESSAGE_TEXT, TRIGGERED_BY";
    private static final String CONFIG_COLUMNS = "CONFIG_KEY, CONFIG_VALUE, DESCRIPTION, UPDATED_AT, UPDATED_BY";

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("userList", "ADMIN_USERS");
        a.put("userCreate", "ADMIN_USERS");
        a.put("userUpdate", "ADMIN_USERS");
        a.put("userUnlock", "ADMIN_USERS");
        a.put("userResetPassword", "ADMIN_USERS");
        a.put("roles", "ADMIN_USERS");
        a.put("rolePermissionSave", "ADMIN_USERS");
        a.put("configList", "ADMIN_CONFIG");
        a.put("configSave", "ADMIN_CONFIG");
        a.put("lookupSave", "ADMIN_CONFIG");
        a.put("auditSearch", "AUDIT_VIEW");
        a.put("errorSearch", "AUDIT_VIEW");
        a.put("jobs", "JOB_VIEW");
        a.put("jobHistory", "JOB_VIEW");
        a.put("jobRun", "JOB_RUN");
        a.put("sysInfo", "ADMIN_CONFIG");
        ACTIONS = Collections.unmodifiableMap(a);

        Map<String, Rule> r = new LinkedHashMap<String, Rule>();
        money(r, "RESERVE_APPROVAL_LIMIT", "100000000.00");
        money(r, "PAYMENT_APPROVAL_LIMIT", "100000000.00");
        money(r, "REFUND_APPROVAL_LIMIT", "100000000.00");
        money(r, "FORM_1099_THRESHOLD", "100000000.00");
        money(r, "REFER_MAX_TIV", "100000000.00");
        money(r, "NSF_FEE", "10000.00");
        money(r, "POLICY_FEE", "10000.00");
        whole(r, "FRAUD_SIU_THRESHOLD", 0, 100);
        whole(r, "RENEWAL_LEAD_DAYS", 1, 365);
        whole(r, "REINSTATE_WINDOW_DAYS", 0, 365);
        whole(r, "INVOICE_GRACE_DAYS", 0, 90);
        whole(r, "NONPAY_NOTICE_DAYS", 0, 365);
        whole(r, "RESERVE_REVIEW_DAYS", 1, 3650);
        whole(r, "REFER_MAX_PROPERTY_AGE", 1, 300);
        whole(r, "REFER_MIN_PROTECTION_CLASS", 1, 10);
        whole(r, "REFER_MAX_ROOF_AGE", 1, 100);
        whole(r, "REFER_MIN_CLAIMS", 1, 50);
        whole(r, "DECLINE_CREDIT_BELOW", 300, 850);
        rate(r, "TAX_RATE", "0", "0.5");
        rate(r, "MIN_ITV_PCT", "0", "1");
        RULES = Collections.unmodifiableMap(r);
    }

    /** How one setting is validated. A setting without a rule is free text of at most 300 characters. */
    private static final class Rule {
        final String type;
        final BigDecimal min;
        final BigDecimal max;

        Rule(String type, BigDecimal min, BigDecimal max) {
            this.type = type;
            this.min = min;
            this.max = max;
        }
    }

    private static void money(Map<String, Rule> m, String key, String max) {
        m.put(key, new Rule("MONEY", Money.ZERO, new BigDecimal(max)));
    }

    private static void whole(Map<String, Rule> m, String key, int min, int max) {
        m.put(key, new Rule("WHOLE", BigDecimal.valueOf(min), BigDecimal.valueOf(max)));
    }

    private static void rate(Map<String, Rule> m, String key, String min, String max) {
        m.put(key, new Rule("RATE", new BigDecimal(min), new BigDecimal(max)));
    }

    public String name() {
        return "admin";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("userList".equals(action)) {
            return userList(ctx, p);
        }
        if ("userCreate".equals(action)) {
            return userCreate(ctx, p);
        }
        if ("userUpdate".equals(action)) {
            return userUpdate(ctx, p);
        }
        if ("userUnlock".equals(action)) {
            return userUnlock(ctx, p);
        }
        if ("userResetPassword".equals(action)) {
            return userResetPassword(ctx, p);
        }
        if ("roles".equals(action)) {
            return roles(ctx);
        }
        if ("rolePermissionSave".equals(action)) {
            return rolePermissionSave(ctx, p);
        }
        if ("configList".equals(action)) {
            return configList(ctx);
        }
        if ("configSave".equals(action)) {
            return configSave(ctx, p);
        }
        if ("lookupSave".equals(action)) {
            return lookupSave(ctx, p);
        }
        if ("auditSearch".equals(action)) {
            return auditSearch(ctx, p);
        }
        if ("errorSearch".equals(action)) {
            return errorSearch(ctx, p);
        }
        if ("jobs".equals(action)) {
            return jobs(ctx);
        }
        if ("jobHistory".equals(action)) {
            return jobHistory(ctx, p);
        }
        if ("jobRun".equals(action)) {
            return jobRun(ctx, p);
        }
        if ("sysInfo".equals(action)) {
            return sysInfo(ctx);
        }
        throw ApiException.notFound("Operation admin/" + action);
    }

    // ------------------------------------------------------------------ users

    private Map<String, Object> userList(Ctx ctx, Params p) throws SQLException {
        int limit = p.limit(ctx.env().config());
        Connection c = ctx.connection();
        List<Map<String, Object>> rows = Sql.listMax(c, "SELECT " + USER_COLUMNS + " FROM APP_USER ORDER BY USERNAME",
                limit + 1);
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = new ArrayList<Map<String, Object>>(rows.subList(0, limit));
        }
        Map<Object, List<Object>> rolesByUser = new LinkedHashMap<Object, List<Object>>();
        List<Map<String, Object>> assigned = Sql.list(c, "SELECT USER_ID, ROLE_CODE FROM USER_ROLE ORDER BY ROLE_CODE");
        for (int i = 0; i < assigned.size(); i++) {
            Object id = Integer.valueOf(((Number) assigned.get(i).get("userId")).intValue());
            if (!rolesByUser.containsKey(id)) {
                rolesByUser.put(id, new ArrayList<Object>());
            }
            rolesByUser.get(id).add(assigned.get(i).get("roleCode"));
        }
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            shape(row);
            Object id = Integer.valueOf(((Number) row.get("userId")).intValue());
            List<Object> r = rolesByUser.get(id);
            row.put("roles", r == null ? new ArrayList<Object>() : r);
        }
        return listOut(rows, truncated, limit);
    }

    private Map<String, Object> userCreate(Ctx ctx, Params p) throws Exception {
        String username = p.str("username", true, 30);
        if (username != null && !USERNAME.matcher(username).matches()) {
            p.error("username", "Use 3 to 30 letters, digits, dot, underscore or hyphen");
        }
        String displayName = p.str("displayName", true, 80);
        String email = p.str("email", false, 100);
        if (email != null && !EMAIL.matcher(email).matches()) {
            p.error("email", "Not a valid e-mail address");
        }
        Connection c = ctx.connection();
        List<String> roles = roleList(c, p, true);
        p.check();
        if (Sql.count(c, "SELECT COUNT(*) FROM APP_USER WHERE UPPER(USERNAME) = ?", username.toUpperCase()) > 0) {
            Map<String, String> fields = new LinkedHashMap<String, String>();
            fields.put("username", "Already in use");
            throw new ApiException(ApiProtocol.E_DUPLICATE, "A user with this name already exists.", fields);
        }
        String temporary = Passwords.generate();
        int iterations = ctx.env().config().getInt("security.pbkdf2.iterations", 20000);
        int id = Users.create(c, ctx.now(), username, displayName, email, roles, temporary, iterations, true);
        ctx.failPoint("admin.userCreate");
        ctx.audit("admin/userCreate", "USER", Integer.valueOf(id), "user " + username + " created with roles " + roles
                + "; password change required at first sign-in");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("user", userRow(c, id));
        out.put("temporaryPassword", temporary);
        return out;
    }

    private Map<String, Object> userUpdate(Ctx ctx, Params p) throws Exception {
        Integer userId = p.integer("userId", true, 1, Integer.MAX_VALUE);
        String displayName = p.str("displayName", false, 80);
        boolean emailGiven = p.raw().containsKey("email");
        String email = p.str("email", false, 100);
        if (email != null && !EMAIL.matcher(email).matches()) {
            p.error("email", "Not a valid e-mail address");
        }
        String status = p.oneOf("statusCode", false, "ACTIVE", "LOCKED", "DISABLED");
        Connection c = ctx.connection();
        boolean rolesGiven = p.raw().get("roles") instanceof List;
        List<String> roles = rolesGiven ? roleList(c, p, true) : null;
        p.check();
        if (displayName == null && !emailGiven && status == null && !rolesGiven) {
            throw ApiException.validation("Give at least one of displayName, email, roles or statusCode to change.");
        }
        Map<String, Object> current = Sql.one(c, "SELECT USER_ID, USERNAME, STATUS_CODE FROM APP_USER WHERE USER_ID = ?",
                userId);
        if (current == null) {
            throw ApiException.notFound("User");
        }
        String username = (String) current.get("username");
        String oldStatus = (String) current.get("statusCode");
        List<Object> oldRoles = rolesOf(c, userId.intValue());

        String newStatus = status == null ? oldStatus : status;
        boolean newHasAdmin = rolesGiven ? roles.contains("ADMIN") : oldRoles.contains("ADMIN");
        boolean wasAdmin = "ACTIVE".equals(oldStatus) && oldRoles.contains("ADMIN");
        boolean willBeAdmin = "ACTIVE".equals(newStatus) && newHasAdmin;
        if (wasAdmin && !willBeAdmin && activeAdminsExcept(c, userId.intValue()) == 0) {
            throw ApiException.state("The last active administrator cannot be disabled, locked or lose the ADMIN role.");
        }

        List<String> changes = new ArrayList<String>();
        List<Object> args = new ArrayList<Object>();
        StringBuilder set = new StringBuilder("UPDATED_AT = ?");
        args.add(ctx.now());
        if (displayName != null) {
            set.append(", DISPLAY_NAME = ?");
            args.add(displayName);
            changes.add("displayName");
        }
        if (emailGiven) {
            if (email == null) {
                set.append(", EMAIL = NULL");
            } else {
                set.append(", EMAIL = ?");
                args.add(email);
            }
            changes.add("email");
        }
        if (status != null && !status.equals(oldStatus)) {
            set.append(", STATUS_CODE = ?");
            args.add(status);
            if ("ACTIVE".equals(status)) {
                set.append(", FAILED_ATTEMPTS = 0, LOCKED_UNTIL = NULL");
            } else if ("LOCKED".equals(status)) {
                set.append(", LOCKED_UNTIL = NULL");
            }
            changes.add("status " + oldStatus + " to " + status);
        }
        args.add(userId);
        Sql.update(c, "UPDATE APP_USER SET " + set + " WHERE USER_ID = ?", args.toArray());
        if (rolesGiven && !sameSet(oldRoles, roles)) {
            Sql.update(c, "DELETE FROM USER_ROLE WHERE USER_ID = ?", userId);
            for (int i = 0; i < roles.size(); i++) {
                Sql.update(c, "INSERT INTO USER_ROLE (USER_ID, ROLE_CODE) VALUES (?,?)", userId, roles.get(i));
            }
            changes.add("roles " + oldRoles + " to " + roles);
        }
        ctx.failPoint("admin.userUpdate");
        ctx.audit("admin/userUpdate", "USER", userId, "user " + username + ": " + changes);
        if (status != null && !"ACTIVE".equals(status)) {
            endSessions(ctx, username);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("user", userRow(c, userId.intValue()));
        return out;
    }

    private Map<String, Object> userUnlock(Ctx ctx, Params p) throws Exception {
        Integer userId = p.integer("userId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> current = Sql.one(c, "SELECT USERNAME, STATUS_CODE FROM APP_USER WHERE USER_ID = ?", userId);
        if (current == null) {
            throw ApiException.notFound("User");
        }
        if ("DISABLED".equals(current.get("statusCode"))) {
            throw ApiException.state("A disabled account cannot be unlocked. Set its status to ACTIVE with userUpdate.");
        }
        Sql.update(c, "UPDATE APP_USER SET STATUS_CODE = 'ACTIVE', FAILED_ATTEMPTS = 0, LOCKED_UNTIL = NULL, "
                + "UPDATED_AT = ? WHERE USER_ID = ?", ctx.now(), userId);
        ctx.audit("admin/userUnlock", "USER", userId, "user " + current.get("username") + " unlocked (was "
                + current.get("statusCode") + ")");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("user", userRow(c, userId.intValue()));
        return out;
    }

    private Map<String, Object> userResetPassword(Ctx ctx, Params p) throws Exception {
        Integer userId = p.integer("userId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> current = Sql.one(c, "SELECT USERNAME FROM APP_USER WHERE USER_ID = ?", userId);
        if (current == null) {
            throw ApiException.notFound("User");
        }
        String username = (String) current.get("username");
        String temporary = Passwords.generate();
        int iterations = ctx.env().config().getInt("security.pbkdf2.iterations", 20000);
        Users.setPassword(c, ctx.now(), userId.intValue(), temporary, iterations, true);
        ctx.failPoint("admin.userResetPassword");
        ctx.audit("admin/userResetPassword", "USER", userId, "temporary password issued for " + username
                + "; change required at next sign-in");
        endSessions(ctx, username);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("user", userRow(c, userId.intValue()));
        out.put("temporaryPassword", temporary);
        return out;
    }

    /** Ends the sessions of a user; the administrator's own current session is kept. */
    private static void endSessions(Ctx ctx, String username) {
        if (username.equals(ctx.username())) {
            ctx.env().sessions().destroyUserExcept(username, ctx.token());
        } else {
            ctx.env().sessions().destroyUser(username);
        }
    }

    private static long activeAdminsExcept(Connection c, int userId) throws SQLException {
        return Sql.count(c, "SELECT COUNT(*) FROM APP_USER U JOIN USER_ROLE R ON R.USER_ID = U.USER_ID "
                + "WHERE R.ROLE_CODE = 'ADMIN' AND U.STATUS_CODE = 'ACTIVE' AND U.USER_ID <> ?", Integer.valueOf(userId));
    }

    /** The "roles" list of a request: at least one entry, every entry an existing role, duplicates dropped. */
    private static List<String> roleList(Connection c, Params p, boolean required) throws SQLException {
        List<Object> given = p.list("roles");
        List<String> roles = new ArrayList<String>();
        if (given.isEmpty()) {
            if (required) {
                p.error("roles", "Give at least one role");
            }
            return roles;
        }
        Set<String> seen = new LinkedHashSet<String>();
        for (int i = 0; i < given.size(); i++) {
            Object o = given.get(i);
            if (!(o instanceof String) || ((String) o).trim().length() == 0) {
                p.error("roles", "Role codes must be text");
                return roles;
            }
            String code = ((String) o).trim();
            if (Sql.count(c, "SELECT COUNT(*) FROM APP_ROLE WHERE ROLE_CODE = ?", code) == 0) {
                p.error("roles", "Unknown role " + code);
                return roles;
            }
            seen.add(code);
        }
        roles.addAll(seen);
        return roles;
    }

    private static boolean sameSet(List<Object> a, List<String> b) {
        return new LinkedHashSet<Object>(a).equals(new LinkedHashSet<Object>(b));
    }

    private static List<Object> rolesOf(Connection c, int userId) throws SQLException {
        List<Map<String, Object>> rows = Sql.list(c, "SELECT ROLE_CODE FROM USER_ROLE WHERE USER_ID = ? ORDER BY ROLE_CODE",
                Integer.valueOf(userId));
        List<Object> roles = new ArrayList<Object>();
        for (int i = 0; i < rows.size(); i++) {
            roles.add(rows.get(i).get("roleCode"));
        }
        return roles;
    }

    /** One user without hash or salt, with the role codes. */
    private static Map<String, Object> userRow(Connection c, int userId) throws SQLException {
        Map<String, Object> row = Sql.one(c, "SELECT " + USER_COLUMNS + " FROM APP_USER WHERE USER_ID = ?",
                Integer.valueOf(userId));
        if (row == null) {
            return null;
        }
        shape(row);
        row.put("roles", rolesOf(c, userId));
        return row;
    }

    private static void shape(Map<String, Object> row) {
        Object m = row.get("mustChangePassword");
        row.put("mustChangePassword", Boolean.valueOf(m instanceof Number && ((Number) m).intValue() != 0));
    }

    // ------------------------------------------------------------------ roles

    private Map<String, Object> roles(Ctx ctx) throws SQLException {
        Connection c = ctx.connection();
        List<Map<String, Object>> roles = Sql.list(c, "SELECT ROLE_CODE, ROLE_NAME, DESCRIPTION FROM APP_ROLE "
                + "ORDER BY ROLE_CODE");
        List<Map<String, Object>> grants = Sql.list(c, "SELECT ROLE_CODE, PERM_CODE FROM ROLE_PERMISSION "
                + "ORDER BY ROLE_CODE, PERM_CODE");
        for (int i = 0; i < roles.size(); i++) {
            Map<String, Object> role = roles.get(i);
            List<Object> perms = new ArrayList<Object>();
            for (int g = 0; g < grants.size(); g++) {
                if (role.get("roleCode").equals(grants.get(g).get("roleCode"))) {
                    perms.add(grants.get(g).get("permCode"));
                }
            }
            role.put("permissions", perms);
        }
        List<Object> all = new ArrayList<Object>();
        List<Map<String, Object>> perms = Sql.list(c, "SELECT PERM_CODE FROM APP_PERMISSION ORDER BY PERM_CODE");
        for (int i = 0; i < perms.size(); i++) {
            all.add(perms.get(i).get("permCode"));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("roles", roles);
        out.put("permissions", all);
        return out;
    }

    private Map<String, Object> rolePermissionSave(Ctx ctx, Params p) throws Exception {
        String roleCode = p.str("roleCode", true, 30);
        boolean given = p.raw().get("permissions") instanceof List;
        if (!given) {
            p.error("permissions", "Required");
        }
        Connection c = ctx.connection();
        Set<String> wanted = new LinkedHashSet<String>();
        if (given) {
            List<Object> list = p.list("permissions");
            for (int i = 0; i < list.size(); i++) {
                Object o = list.get(i);
                if (!(o instanceof String) || ((String) o).trim().length() == 0) {
                    p.error("permissions", "Permission codes must be text");
                    break;
                }
                String code = ((String) o).trim();
                if (Sql.count(c, "SELECT COUNT(*) FROM APP_PERMISSION WHERE PERM_CODE = ?", code) == 0) {
                    p.error("permissions", "Unknown permission " + code);
                    break;
                }
                wanted.add(code);
            }
        }
        p.check();
        Map<String, Object> role = Sql.one(c, "SELECT ROLE_CODE, ROLE_NAME, DESCRIPTION FROM APP_ROLE WHERE ROLE_CODE = ?",
                roleCode);
        if (role == null) {
            throw ApiException.notFound("Role");
        }
        if ("ADMIN".equals(roleCode) && !wanted.contains("ADMIN_USERS")) {
            throw ApiException.state("The ADMIN role must keep ADMIN_USERS, otherwise nobody could manage users.");
        }
        Set<String> before = new LinkedHashSet<String>();
        List<Map<String, Object>> old = Sql.list(c, "SELECT PERM_CODE FROM ROLE_PERMISSION WHERE ROLE_CODE = ? "
                + "ORDER BY PERM_CODE", roleCode);
        for (int i = 0; i < old.size(); i++) {
            before.add((String) old.get(i).get("permCode"));
        }
        Sql.update(c, "DELETE FROM ROLE_PERMISSION WHERE ROLE_CODE = ?", roleCode);
        for (String code : wanted) {
            Sql.update(c, "INSERT INTO ROLE_PERMISSION (ROLE_CODE, PERM_CODE) VALUES (?,?)", roleCode, code);
        }
        ctx.failPoint("admin.rolePermissionSave");
        Set<String> added = new LinkedHashSet<String>(wanted);
        added.removeAll(before);
        Set<String> removed = new LinkedHashSet<String>(before);
        removed.removeAll(wanted);
        ctx.audit("admin/rolePermissionSave", "ROLE", roleCode, "added " + added + ", removed " + removed);
        role.put("permissions", new ArrayList<Object>(wanted));
        return role;
    }

    // ------------------------------------------------------------------ settings and lookups

    private Map<String, Object> configList(Ctx ctx) throws SQLException {
        List<Map<String, Object>> rows = Sql.list(ctx.connection(), "SELECT " + CONFIG_COLUMNS
                + " FROM APP_CONFIG ORDER BY CONFIG_KEY");
        for (int i = 0; i < rows.size(); i++) {
            Rule rule = RULES.get(rows.get(i).get("configKey"));
            rows.get(i).put("valueType", rule == null ? "TEXT" : rule.type);
        }
        return listOut(rows, false, rows.size());
    }

    private Map<String, Object> configSave(Ctx ctx, Params p) throws Exception {
        String key = p.str("configKey", true, 60);
        String value = p.str("configValue", true, 300);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> row = Sql.one(c, "SELECT " + CONFIG_COLUMNS + " FROM APP_CONFIG WHERE CONFIG_KEY = ?", key);
        if (row == null) {
            throw ApiException.notFound("Setting " + key);
        }
        String stored = normalise(RULES.get(key), value, p);
        p.check();
        String old = (String) row.get("configValue");
        Sql.update(c, "UPDATE APP_CONFIG SET CONFIG_VALUE = ?, UPDATED_AT = ?, UPDATED_BY = ? WHERE CONFIG_KEY = ?",
                stored, ctx.now(), ctx.username(), key);
        ctx.failPoint("admin.configSave");
        ctx.audit("admin/configSave", "CONFIG", key, "value changed from " + old + " to " + stored);
        Map<String, Object> out = Sql.one(c, "SELECT " + CONFIG_COLUMNS + " FROM APP_CONFIG WHERE CONFIG_KEY = ?", key);
        Rule rule = RULES.get(key);
        out.put("valueType", rule == null ? "TEXT" : rule.type);
        return out;
    }

    /** Checks the value against the setting's type and range and returns the text to store; null after an error. */
    private static String normalise(Rule rule, String value, Params p) {
        if (rule == null) {
            return value;
        }
        if ("WHOLE".equals(rule.type)) {
            if (!WHOLE_TEXT.matcher(value).matches()) {
                p.error("configValue", "Whole number expected");
                return null;
            }
            BigDecimal n = new BigDecimal(value);
            if (n.compareTo(rule.min) < 0 || n.compareTo(rule.max) > 0) {
                p.error("configValue", "Must be between " + rule.min.toPlainString() + " and "
                        + rule.max.toPlainString());
                return null;
            }
            return String.valueOf(n.intValue());
        }
        boolean money = "MONEY".equals(rule.type);
        int scale = money ? 2 : 4;
        if (!DECIMAL_TEXT.matcher(value).matches()) {
            p.error("configValue", money ? "Amount with at most 2 decimals expected"
                    : "Rate with at most 4 decimals expected");
            return null;
        }
        BigDecimal d = new BigDecimal(value);
        if (d.signum() != 0 && d.stripTrailingZeros().scale() > scale) {
            p.error("configValue", money ? "Amount with at most 2 decimals expected"
                    : "Rate with at most 4 decimals expected");
            return null;
        }
        d = d.setScale(scale, RoundingMode.HALF_UP);
        if (d.compareTo(rule.min) < 0) {
            p.error("configValue", "Must be at least " + rule.min.setScale(scale).toPlainString());
            return null;
        }
        if (d.compareTo(rule.max) > 0) {
            p.error("configValue", "Must be at most " + rule.max.setScale(scale).toPlainString());
            return null;
        }
        return d.toPlainString();
    }

    private Map<String, Object> lookupSave(Ctx ctx, Params p) throws Exception {
        String category = p.str("category", true, 30);
        if (category != null && !CODE.matcher(category).matches()) {
            p.error("category", "Use capital letters, digits and underscore");
        }
        String code = p.str("lookupCode", true, 30);
        if (code != null && !CODE.matcher(code).matches()) {
            p.error("lookupCode", "Use capital letters, digits and underscore");
        }
        String label = p.str("label", true, 100);
        Integer sortOrder = p.integer("sortOrder", false, 0, 9999);
        Integer active = null;
        if (p.raw().get("activeFlag") instanceof Boolean) {
            active = Integer.valueOf(((Boolean) p.raw().get("activeFlag")).booleanValue() ? 1 : 0);
        } else {
            active = p.integer("activeFlag", false, 0, 1);
        }
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> existing = Sql.one(c, "SELECT LABEL, SORT_ORDER, ACTIVE_FLAG FROM LOOKUP_VALUE "
                + "WHERE CATEGORY = ? AND LOOKUP_CODE = ?", category, code);
        String detail;
        if (existing == null) {
            Sql.update(c, "INSERT INTO LOOKUP_VALUE (CATEGORY, LOOKUP_CODE, LABEL, SORT_ORDER, ACTIVE_FLAG) "
                    + "VALUES (?,?,?,?,?)", category, code, label, sortOrder == null ? Integer.valueOf(0) : sortOrder,
                    active == null ? Integer.valueOf(1) : active);
            detail = "created " + category + "/" + code + " '" + label + "'";
        } else {
            Sql.update(c, "UPDATE LOOKUP_VALUE SET LABEL = ?, SORT_ORDER = ?, ACTIVE_FLAG = ? "
                    + "WHERE CATEGORY = ? AND LOOKUP_CODE = ?", label,
                    sortOrder == null ? existing.get("sortOrder") : sortOrder,
                    active == null ? existing.get("activeFlag") : active, category, code);
            detail = "updated " + category + "/" + code + " '" + label + "'";
        }
        ctx.failPoint("admin.lookupSave");
        ctx.audit("admin/lookupSave", "LOOKUP", category + "/" + code, detail);
        return Sql.one(c, "SELECT CATEGORY, LOOKUP_CODE, LABEL, SORT_ORDER, ACTIVE_FLAG FROM LOOKUP_VALUE "
                + "WHERE CATEGORY = ? AND LOOKUP_CODE = ?", category, code);
    }

    // ------------------------------------------------------------------ log searches

    private Map<String, Object> auditSearch(Ctx ctx, Params p) throws SQLException {
        int limit = p.limit(ctx.env().config());
        String username = p.str("username", false, 30);
        String actionCode = p.str("actionCode", false, 60);
        String entityType = p.str("entityType", false, 30);
        String entityId = p.str("entityId", false, 40);
        String outcome = p.oneOf("outcome", false, "SUCCESS", "DENIED", "FAILURE");
        java.sql.Date from = p.date("fromDate", false);
        java.sql.Date to = p.date("toDate", false);
        if (from != null && to != null && to.before(from)) {
            p.error("toDate", "Must not be before fromDate");
        }
        p.check();
        StringBuilder sql = new StringBuilder("SELECT AUDIT_ID, EVENT_TIME, USERNAME, ACTION_CODE, ENTITY_TYPE, "
                + "ENTITY_ID, OUTCOME, DETAIL, CORRELATION_ID FROM AUDIT_LOG WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        prefix(sql, args, "USERNAME", username);
        prefix(sql, args, "ACTION_CODE", actionCode);
        prefix(sql, args, "ENTITY_TYPE", entityType);
        if (entityId != null) {
            sql.append(" AND ENTITY_ID = ?");
            args.add(entityId);
        }
        if (outcome != null) {
            sql.append(" AND OUTCOME = ?");
            args.add(outcome);
        }
        timeRange(sql, args, "EVENT_TIME", from, to);
        sql.append(" ORDER BY EVENT_TIME DESC, AUDIT_ID DESC");
        return search(ctx, sql.toString(), args, limit);
    }

    private Map<String, Object> errorSearch(Ctx ctx, Params p) throws SQLException {
        int limit = p.limit(ctx.env().config());
        String source = p.str("source", false, 60);
        java.sql.Date from = p.date("fromDate", false);
        java.sql.Date to = p.date("toDate", false);
        if (from != null && to != null && to.before(from)) {
            p.error("toDate", "Must not be before fromDate");
        }
        p.check();
        StringBuilder sql = new StringBuilder("SELECT ERROR_ID, EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, USERNAME, "
                + "CORRELATION_ID FROM ERROR_LOG WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (source != null) {
            sql.append(" AND UPPER(SOURCE_NAME) LIKE ? ESCAPE '\\'");
            args.add(Sql.likeContains(source));
        }
        timeRange(sql, args, "EVENT_TIME", from, to);
        sql.append(" ORDER BY EVENT_TIME DESC, ERROR_ID DESC");
        return search(ctx, sql.toString(), args, limit);
    }

    private static Map<String, Object> search(Ctx ctx, String sql, List<Object> args, int limit) throws SQLException {
        List<Map<String, Object>> rows = Sql.listMax(ctx.connection(), sql, limit + 1, args.toArray());
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = new ArrayList<Map<String, Object>>(rows.subList(0, limit));
        }
        return listOut(rows, truncated, limit);
    }

    /** Case-insensitive "starts with" on a text column. */
    private static void prefix(StringBuilder sql, List<Object> args, String column, String value) {
        if (value != null) {
            sql.append(" AND UPPER(").append(column).append(") LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(value));
        }
    }

    /** Both dates are included: the end is the start of the following day. */
    private static void timeRange(StringBuilder sql, List<Object> args, String column, java.sql.Date from,
            java.sql.Date to) {
        if (from != null) {
            sql.append(" AND ").append(column).append(" >= ?");
            args.add(Dates.timestamp(from));
        }
        if (to != null) {
            sql.append(" AND ").append(column).append(" < ?");
            args.add(Dates.timestamp(Dates.addDays(to, 1)));
        }
    }

    // ------------------------------------------------------------------ jobs and system

    private Map<String, Object> jobs(Ctx ctx) throws SQLException {
        Map<String, Job> loaded = new LinkedHashMap<String, Job>();
        List<Job> found = JobRunner.loadJobs(new ArrayList<String>());
        for (int i = 0; i < found.size(); i++) {
            loaded.put(found.get(i).name(), found.get(i));
        }
        List<String> names = new ArrayList<String>(Arrays.asList(KNOWN_JOBS));
        for (String n : loaded.keySet()) {
            if (!names.contains(n)) {
                names.add(n);
            }
        }
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            Job job = loaded.get(name);
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("name", name);
            row.put("description", job == null ? "Not installed on this server" : job.description());
            row.put("schedule", ctx.env().config().get("job." + name + ".schedule", "not scheduled"));
            List<Map<String, Object>> last = Sql.listMax(ctx.connection(), "SELECT STARTED_AT, STATUS_CODE FROM JOB_RUN "
                    + "WHERE JOB_NAME = ? ORDER BY STARTED_AT DESC, RUN_ID DESC", 1, name);
            row.put("lastRun", last.isEmpty() ? "" : Dates.formatTime((java.util.Date) last.get(0).get("startedAt"))
                    + " " + last.get(0).get("statusCode"));
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("jobs", rows);
        out.put("count", Integer.valueOf(rows.size()));
        return out;
    }

    private Map<String, Object> jobHistory(Ctx ctx, Params p) throws SQLException {
        int limit = p.limit(ctx.env().config());
        String jobName = p.str("jobName", false, 40);
        p.check();
        StringBuilder sql = new StringBuilder("SELECT " + RUN_COLUMNS + " FROM JOB_RUN WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (jobName != null) {
            sql.append(" AND JOB_NAME = ?");
            args.add(jobName);
        }
        sql.append(" ORDER BY STARTED_AT DESC, RUN_ID DESC");
        return search(ctx, sql.toString(), args, limit);
    }

    /**
     * Runs the job now, on the calling thread, through the same {@link JobRunner} the scheduler uses (each item in
     * its own transaction as the system user "batch"). The run is recorded in JOB_RUN by the runner; a failed or
     * partial run is a result, not an error. Nothing is written on the caller's connection before the run, so the
     * runner's own transactions are never blocked by it.
     */
    private Map<String, Object> jobRun(Ctx ctx, Params p) throws Exception {
        String jobName = p.str("jobName", true, 40);
        p.check();
        JobRunner.Result result = JobRunner.run(ctx.env(), jobName, ctx.username());
        Map<String, Object> run = Sql.one(ctx.connection(), "SELECT " + RUN_COLUMNS + " FROM JOB_RUN WHERE RUN_ID = ?",
                Integer.valueOf(result.runId));
        ctx.audit("admin/jobRun", "JOB_RUN", Integer.valueOf(result.runId), jobName + " " + result.statusCode
                + " read=" + result.itemsRead + " ok=" + result.itemsOk + " failed=" + result.itemsFailed);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("run", run);
        return out;
    }

    private Map<String, Object> sysInfo(Ctx ctx) throws SQLException {
        Env env = ctx.env();
        DatabaseMetaData meta = ctx.connection().getMetaData();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("javaVersion", System.getProperty("java.version"));
        out.put("serverInfo", "Property Insurance server " + Env.VERSION + " on " + System.getProperty("os.name") + " "
                + System.getProperty("os.version"));
        out.put("startedAt", Dates.formatTime(new java.util.Date(env.startedAt())));
        out.put("dbUrlHost", hostOf(env.db().url()));
        out.put("database", meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion());
        out.put("version", Env.VERSION);
        out.put("serverTime", Dates.formatTime(ctx.now()));
        out.put("schedulerEnabled", Boolean.valueOf(env.config().getBool("scheduler.enabled", true)));
        out.put("activeSessions", Integer.valueOf(env.sessions().count()));
        out.put("maxRows", Integer.valueOf(env.config().maxRows()));
        return out;
    }

    /**
     * The host and port of a network database URL. An embedded URL has no host and shows as "embedded"; the file
     * path, user name and password of the URL are never part of the result.
     */
    static String hostOf(String url) {
        if (url == null) {
            return "unknown";
        }
        int i = url.indexOf("://");
        if (i < 0) {
            return "embedded";
        }
        String rest = url.substring(i + 3);
        int end = rest.length();
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            end = slash;
        }
        int semi = rest.indexOf(';');
        if (semi >= 0 && semi < end) {
            end = semi;
        }
        String host = rest.substring(0, end);
        int at = host.lastIndexOf('@');
        return at >= 0 ? host.substring(at + 1) : host;
    }

    // ------------------------------------------------------------------ shared

    private static Map<String, Object> listOut(List<Map<String, Object>> rows, boolean truncated, int limit) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", rows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("limit", Integer.valueOf(limit));
        return out;
    }
}
