package com.pinsure.server.auth;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Dates;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Passwords;
import com.pinsure.server.Sql;
import com.pinsure.server.User;
import com.pinsure.server.Users;

/**
 * Sign-in, sign-out, "who am I" and password change.
 *
 * <p>Login verifies the password against the salt, iteration count and hash stored for that user (the salt is
 * created once when the password is set, never per login). Failed attempts are counted in the database; the
 * counter is committed before the error is thrown, because the dispatcher rolls back a failed request. After
 * {@code security.maxFailedAttempts} failures the account is locked for {@code security.lockMinutes}.
 * Wrong user name, wrong password and a disabled account all answer with the same message.
 */
public final class AuthModule implements Module {
    private static final String BAD_LOGIN = "The user name or password is not correct.";
    /** Used to spend the same hashing time when the user name does not exist. */
    private static final String DUMMY_SALT = "00112233445566778899aabbccddeeff";

    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("login", Module.PUBLIC);
        a.put("logout", null);
        a.put("me", null);
        a.put("changePassword", null);
        ACTIONS = Collections.unmodifiableMap(a);
    }

    public String name() {
        return "auth";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("login".equals(action)) {
            return login(ctx, p);
        }
        if ("logout".equals(action)) {
            return logout(ctx);
        }
        if ("me".equals(action)) {
            return me(ctx);
        }
        if ("changePassword".equals(action)) {
            return changePassword(ctx, p);
        }
        throw ApiException.notFound("Operation auth/" + action);
    }

    private Map<String, Object> login(Ctx ctx, Params p) throws SQLException {
        String username = p.str("username", true, 30);
        String password = p.secret("password", true, 200);
        p.check();
        Connection c = ctx.connection();
        Timestamp now = ctx.now();
        int iterations = ctx.env().config().getInt("security.pbkdf2.iterations", 20000);

        Map<String, Object> row = Sql.one(c, "SELECT USER_ID, USERNAME, PASSWORD_HASH, PASSWORD_SALT, HASH_ITERATIONS, "
                + "STATUS_CODE, LOCKED_UNTIL FROM APP_USER WHERE USERNAME = ?", username);
        if (row == null) {
            Passwords.hash(password, DUMMY_SALT, iterations);
            failAudit(ctx, username, null, "unknown user name");
            throw new ApiException(ApiProtocol.E_AUTH, BAD_LOGIN);
        }
        int userId = ((Number) row.get("userId")).intValue();
        String login = (String) row.get("username");
        String status = (String) row.get("statusCode");
        Timestamp lockedUntil = (Timestamp) row.get("lockedUntil");

        if ("DISABLED".equals(status)) {
            Passwords.hash(password, DUMMY_SALT, iterations);
            failAudit(ctx, login, Integer.valueOf(userId), "account disabled");
            throw new ApiException(ApiProtocol.E_AUTH, BAD_LOGIN);
        }
        if ("LOCKED".equals(status)) {
            if (lockedUntil == null || lockedUntil.getTime() > now.getTime()) {
                failAudit(ctx, login, Integer.valueOf(userId), "account locked");
                throw new ApiException(ApiProtocol.E_LOCKED, lockedUntil == null
                        ? "This account is locked. Ask an administrator to unlock it."
                        : "This account is locked until " + Dates.formatTime(lockedUntil)
                                + ". Try again later or ask an administrator to unlock it.");
            }
            // The lock period has passed: the account becomes usable again with a clean counter.
            Sql.update(c, "UPDATE APP_USER SET STATUS_CODE = 'ACTIVE', FAILED_ATTEMPTS = 0, LOCKED_UNTIL = NULL, "
                    + "UPDATED_AT = ? WHERE USER_ID = ?", now, Integer.valueOf(userId));
        }

        boolean good = Passwords.verify(password, (String) row.get("passwordSalt"),
                ((Number) row.get("hashIterations")).intValue(), (String) row.get("passwordHash"));
        if (!good) {
            boolean locked = recordFailure(ctx, userId, login, "auth/login", "wrong password");
            if (locked) {
                throw new ApiException(ApiProtocol.E_LOCKED, "Too many failed attempts. The account is locked for "
                        + ctx.env().config().getInt("security.lockMinutes", 15) + " minutes.");
            }
            throw new ApiException(ApiProtocol.E_AUTH, BAD_LOGIN);
        }

        Sql.update(c, "UPDATE APP_USER SET FAILED_ATTEMPTS = 0, LOCKED_UNTIL = NULL, STATUS_CODE = 'ACTIVE', "
                + "LAST_LOGIN = ?, UPDATED_AT = ? WHERE USER_ID = ?", now, now, Integer.valueOf(userId));
        User user = Users.loadById(c, userId);
        String token = ctx.env().sessions().create(userId, login);
        Audit.write(c, now, login, "auth/login", "USER", String.valueOf(userId), Audit.SUCCESS, "signed in",
                ctx.correlationId());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("token", token);
        out.put("idleMinutes", Integer.valueOf(ctx.env().config().getInt("session.idleMinutes", 20)));
        out.put("user", user.toMap());
        return out;
    }

    private Map<String, Object> logout(Ctx ctx) throws SQLException {
        ctx.env().sessions().destroy(ctx.token());
        ctx.audit("auth/logout", "USER", Integer.valueOf(ctx.user().userId()), "signed out");
        return new LinkedHashMap<String, Object>();
    }

    private Map<String, Object> me(Ctx ctx) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("user", ctx.user().toMap());
        out.put("serverTime", Dates.formatTime(new Date(ctx.env().clock().millis())));
        out.put("idleMinutes", Integer.valueOf(ctx.env().config().getInt("session.idleMinutes", 20)));
        return out;
    }

    private Map<String, Object> changePassword(Ctx ctx, Params p) throws SQLException {
        String oldPw = p.secret("oldPassword", true, 200);
        String newPw = p.secret("newPassword", true, 200);
        p.check();
        Connection c = ctx.connection();
        int userId = ctx.user().userId();
        Map<String, Object> row = Sql.one(c, "SELECT PASSWORD_HASH, PASSWORD_SALT, HASH_ITERATIONS FROM APP_USER "
                + "WHERE USER_ID = ?", Integer.valueOf(userId));
        if (row == null) {
            throw new ApiException(ApiProtocol.E_AUTH, "Please sign in.");
        }
        boolean good = Passwords.verify(oldPw, (String) row.get("passwordSalt"),
                ((Number) row.get("hashIterations")).intValue(), (String) row.get("passwordHash"));
        if (!good) {
            // A stolen session must not be able to guess the old password without limit.
            boolean locked = recordFailure(ctx, userId, ctx.username(), "auth/changePassword",
                    "wrong old password");
            if (locked) {
                ctx.env().sessions().destroyUser(ctx.username());
                throw new ApiException(ApiProtocol.E_LOCKED, "Too many failed attempts. The account is locked for "
                        + ctx.env().config().getInt("security.lockMinutes", 15) + " minutes.");
            }
            Map<String, String> fields = new LinkedHashMap<String, String>();
            fields.put("oldPassword", "Incorrect");
            throw new ApiException(ApiProtocol.E_VALIDATION, "The current password is not correct.", fields);
        }
        int minLen = ctx.env().config().getInt("security.passwordMinLength", 10);
        String problem = Passwords.policyViolation(newPw, minLen);
        if (problem == null && newPw.equals(oldPw)) {
            problem = "The new password must be different from the current one.";
        }
        if (problem != null) {
            Map<String, String> fields = new LinkedHashMap<String, String>();
            fields.put("newPassword", problem);
            throw new ApiException(ApiProtocol.E_VALIDATION, problem, fields);
        }
        Users.setPassword(c, ctx.now(), userId, newPw,
                ctx.env().config().getInt("security.pbkdf2.iterations", 20000), false);
        int ended = ctx.env().sessions().destroyUserExcept(ctx.username(), ctx.token());
        ctx.audit("auth/changePassword", "USER", Integer.valueOf(userId),
                "password changed; other sessions ended: " + ended);
        return new LinkedHashMap<String, Object>();
    }

    /**
     * Adds one failed attempt, locks the account when the limit is reached, writes the audit row and commits so the
     * counter survives the exception the caller throws next. Returns true when the account is now locked.
     */
    private boolean recordFailure(Ctx ctx, int userId, String username, String action, String reason)
            throws SQLException {
        Connection c = ctx.connection();
        Timestamp now = ctx.now();
        Sql.update(c, "UPDATE APP_USER SET FAILED_ATTEMPTS = FAILED_ATTEMPTS + 1, UPDATED_AT = ? WHERE USER_ID = ?",
                now, Integer.valueOf(userId));
        int failed = ((Number) Sql.scalar(c, "SELECT FAILED_ATTEMPTS FROM APP_USER WHERE USER_ID = ?",
                Integer.valueOf(userId))).intValue();
        int max = ctx.env().config().getInt("security.maxFailedAttempts", 5);
        boolean locked = failed >= max;
        if (locked) {
            int minutes = ctx.env().config().getInt("security.lockMinutes", 15);
            Timestamp until = new Timestamp(now.getTime() + minutes * 60000L);
            Sql.update(c, "UPDATE APP_USER SET STATUS_CODE = 'LOCKED', LOCKED_UNTIL = ? WHERE USER_ID = ?",
                    until, Integer.valueOf(userId));
            ctx.env().sessions().destroyUser(username);
        }
        Audit.write(c, now, username, locked ? "auth/lockout" : action, "USER", String.valueOf(userId),
                Audit.FAILURE, reason + " (failed attempts " + failed + ")", ctx.correlationId());
        c.commit();
        return locked;
    }

    /** Audits a refused login that does not count against a known account, then commits it. */
    private void failAudit(Ctx ctx, String username, Integer userId, String reason) throws SQLException {
        Audit.write(ctx.connection(), ctx.now(), username, "auth/login", "USER",
                userId == null ? null : userId.toString(), Audit.FAILURE, reason, ctx.correlationId());
        ctx.commit();
    }
}
