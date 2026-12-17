package com.pinsure.server;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Json;

/**
 * The single entry point of the API (the servlet only translates HTTP). For each call it: finds the module and
 * action, parses the body, resolves the session, loads the user and roles from the database, checks the
 * permission, runs the action in one transaction and renders the response envelope. Permission is checked here,
 * before module code runs, so no module can forget it.
 */
public final class Dispatcher {
    /** HTTP status plus the JSON text to send. */
    public static final class Response {
        public final int status;
        public final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static final Set<String> ALLOWED_WHEN_PASSWORD_EXPIRED = new HashSet<String>();

    static {
        ALLOWED_WHEN_PASSWORD_EXPIRED.add("auth/changePassword");
        ALLOWED_WHEN_PASSWORD_EXPIRED.add("auth/logout");
        ALLOWED_WHEN_PASSWORD_EXPIRED.add("auth/me");
    }

    private final Env env;
    private final Map<String, Module> modules;
    private final AtomicLong counter = new AtomicLong();

    public Dispatcher(Env env, Map<String, Module> modules) {
        this.env = env;
        this.modules = modules;
    }

    public Env env() {
        return env;
    }

    public Response dispatch(String moduleName, String action, String body, String token, String correlationId) {
        String corr = cleanCorrelation(correlationId);
        String label = moduleName + "/" + action;
        Connection c = null;
        User user = null;
        try {
            Module m = modules.get(moduleName);
            if (m == null || !m.actions().containsKey(action)) {
                throw ApiException.notFound("Operation " + label);
            }
            String perm = m.actions().get(action);
            Map<String, Object> request = parseBody(body);
            c = env.db().open();
            if (Module.PUBLIC.equals(perm)) {
                user = User.anonymous();
            } else {
                Sessions.Session s = env.sessions().resolve(token);
                user = Users.load(c, s.username());
                if (user == null || !"ACTIVE".equals(user.status())) {
                    env.sessions().destroy(token);
                    throw new ApiException(ApiProtocol.E_AUTH, "Please sign in.");
                }
                if (user.mustChangePassword() && !ALLOWED_WHEN_PASSWORD_EXPIRED.contains(label)) {
                    throw ApiException.denied("You must change your password before continuing.");
                }
                if (perm != null && !user.has(perm)) {
                    Audit.write(c, env.clock().now(), user.username(), label, null, null, Audit.DENIED,
                            "missing permission " + perm, corr);
                    c.commit();
                    throw ApiException.denied("You are not allowed to do this (" + perm + ").");
                }
            }
            Ctx ctx = new Ctx(env, c, user, corr, token);
            Map<String, Object> data = m.handle(ctx, action, new Params(request));
            c.commit();
            return ok(data, corr);
        } catch (ApiException ex) {
            Db.rollbackQuietly(c);
            if (isBusinessRefusal(ex.getCode())) {
                record(user, label, corr, Audit.FAILURE, ex.getCode() + ": " + ex.getMessage(), null);
            }
            return error(ex, corr);
        } catch (SQLException ex) {
            Db.rollbackQuietly(c);
            ApiException mapped = fromSql(ex, corr);
            if (ApiProtocol.E_INTERNAL.equals(mapped.getCode())) {
                record(user, label, corr, Audit.FAILURE, mapped.getMessage(), ex);
            } else if (isBusinessRefusal(mapped.getCode())) {
                record(user, label, corr, Audit.FAILURE, mapped.getCode() + ": " + mapped.getMessage(), null);
            }
            return error(mapped, corr);
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
            record(user, label, corr, Audit.FAILURE, "internal error", ex);
            return error(new ApiException(ApiProtocol.E_INTERNAL,
                    "An internal error occurred. Reference " + corr + "."), corr);
        } finally {
            Db.closeQuietly(c);
        }
    }

    private static boolean isBusinessRefusal(String code) {
        return ApiProtocol.E_STATE.equals(code) || ApiProtocol.E_LIMIT.equals(code)
                || ApiProtocol.E_CONFLICT.equals(code) || ApiProtocol.E_DUPLICATE.equals(code)
                || ApiProtocol.E_MORATORIUM.equals(code);
    }

    private static Map<String, Object> parseBody(String body) {
        if (body == null || body.trim().length() == 0) {
            return new LinkedHashMap<String, Object>();
        }
        try {
            return Json.parseObject(body);
        } catch (RuntimeException ex) {
            throw ApiException.validation("The request body is not valid JSON.");
        }
    }

    private String cleanCorrelation(String given) {
        if (given != null && given.length() > 0 && given.length() <= 40 && given.matches("[A-Za-z0-9._-]+")) {
            return given;
        }
        return "c" + Long.toString(env.clock().millis(), 36) + "-" + counter.incrementAndGet();
    }

    private static ApiException fromSql(SQLException ex, String corr) {
        String state = ex.getSQLState() == null ? "" : ex.getSQLState();
        if ("23505".equals(state)) {
            return new ApiException(ApiProtocol.E_DUPLICATE, "A record with the same unique value already exists.");
        }
        if ("23513".equals(state)) {
            return new ApiException(ApiProtocol.E_VALIDATION, "A value is outside the range the database allows.");
        }
        if ("23502".equals(state)) {
            return new ApiException(ApiProtocol.E_VALIDATION, "A required value is missing.");
        }
        if ("22001".equals(state)) {
            return new ApiException(ApiProtocol.E_VALIDATION, "A value is too long.");
        }
        if ("23503".equals(state)) {
            return new ApiException(ApiProtocol.E_STATE,
                    "The record is still referenced by other records, or refers to one that does not exist.");
        }
        if ("40001".equals(state) || "40XL1".equals(state)) {
            return new ApiException(ApiProtocol.E_CONFLICT,
                    "The record is being changed by someone else. Please try again.");
        }
        if (state.startsWith("08")) {
            return new ApiException(ApiProtocol.E_INTERNAL, Db.describe(ex));
        }
        return new ApiException(ApiProtocol.E_INTERNAL, Db.describe(ex) + " Reference " + corr + ".");
    }

    /** Writes the audit and error rows in their own transaction so they survive the rollback of the request. */
    private void record(User user, String label, String corr, String outcome, String detail, Throwable error) {
        Connection c = null;
        try {
            c = env.db().open();
            String name = user == null ? null : user.username();
            Audit.write(c, env.clock().now(), name, label, null, null, outcome, detail, corr);
            if (error != null) {
                StringWriter sw = new StringWriter();
                error.printStackTrace(new PrintWriter(sw));
                Sql.update(c, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, STACK_TEXT, USERNAME, "
                        + "CORRELATION_ID) VALUES (?,?,?,?,?,?)", env.clock().now(), Audit.trunc(label, 60),
                        Audit.trunc(String.valueOf(error), 500), Audit.trunc(sw.toString(), 4000),
                        Audit.trunc(name, 30), corr);
            }
            c.commit();
        } catch (Exception ex) {
            System.err.println("[pinsure] could not record failure " + corr + ": " + ex);
        } finally {
            Db.closeQuietly(c);
        }
    }

    private static Response ok(Map<String, Object> data, String corr) {
        Map<String, Object> env = new LinkedHashMap<String, Object>();
        env.put("ok", Boolean.TRUE);
        env.put("data", data == null ? new LinkedHashMap<String, Object>() : data);
        env.put("correlationId", corr);
        return new Response(200, Json.stringify(env));
    }

    private static Response error(ApiException ex, String corr) {
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("code", ex.getCode());
        err.put("message", ex.getMessage());
        err.put("fields", ex.getFields());
        Map<String, Object> env = new LinkedHashMap<String, Object>();
        env.put("ok", Boolean.FALSE);
        env.put("error", err);
        env.put("correlationId", corr);
        return new Response(ex.httpStatus(), Json.stringify(env));
    }
}
