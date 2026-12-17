package com.pinsure.server.web;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Json;
import com.pinsure.server.ApiException;
import com.pinsure.server.Dispatcher;

/**
 * The HTTP-independent front of the API: takes the parts of a request (module, action, session token, correlation
 * id, body text), calls the {@link Dispatcher} and returns the HTTP status and JSON text. It holds no servlet
 * types, so it is tested without a servlet container. The status codes are the ones in the contract: 200, 400
 * (E_VALIDATION), 401 (E_AUTH, E_EXPIRED), 403 (E_DENIED, E_LOCKED), 404 (E_NOT_FOUND), 409 (other business
 * errors) and 500 (E_INTERNAL). Log lines carry the module, action, status and correlation id only: never the
 * body, the token or an exception message that could contain request data.
 */
public final class Gateway {
    /** Status, body and the correlation id that was used. */
    public static final class Reply {
        public final int status;
        public final String body;
        public final String correlationId;

        Reply(int status, String body, String correlationId) {
            this.status = status;
            this.body = body;
            this.correlationId = correlationId;
        }
    }

    private static final Logger LOG = Logger.getLogger(Gateway.class.getName());
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]{0,29}");
    private static final Pattern CORRELATION = Pattern.compile("[A-Za-z0-9._-]{1,40}");

    private final Dispatcher dispatcher;
    private final AtomicLong counter = new AtomicLong();

    public Gateway(Dispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /**
     * Handles one call. Never throws: any unexpected failure becomes a 500 E_INTERNAL reply that names only the
     * correlation id.
     */
    public Reply handle(String module, String action, String token, String correlationId, String body) {
        String corr = correlationId != null && CORRELATION.matcher(correlationId).matches() ? correlationId
                : generated();
        String label = describe(module, action);
        try {
            if (module == null || action == null || !NAME.matcher(module).matches()
                    || !NAME.matcher(action).matches()) {
                return refuse(404, ApiProtocol.E_NOT_FOUND, "Operation " + label + " was not found.", corr, label);
            }
            // The correlation id passed here is always valid, so the dispatcher keeps it and echoes it in the envelope.
            Dispatcher.Response r = dispatcher.dispatch(module, action, body, token, corr);
            if (r.status >= 500) {
                LOG.warning("api " + label + " status " + r.status + " correlation " + corr);
            } else if (LOG.isLoggable(Level.FINE)) {
                LOG.fine("api " + label + " status " + r.status + " correlation " + corr);
            }
            return new Reply(r.status, r.body, corr);
        } catch (Throwable ex) {
            LOG.log(Level.SEVERE, "api " + label + " failed, correlation " + corr + ": " + ex.getClass().getName());
            return refuse(500, ApiProtocol.E_INTERNAL, "An internal error occurred. Reference " + corr + ".", corr,
                    label);
        }
    }

    /** An error reply built here (for requests that never reach the dispatcher, such as a wrong HTTP method). */
    public Reply error(int status, String code, String message, String correlationId) {
        String corr = correlationId != null && CORRELATION.matcher(correlationId).matches() ? correlationId
                : generated();
        return refuse(status, code, message, corr, null);
    }

    private Reply refuse(int status, String code, String message, String corr, String label) {
        if (label != null && status >= 500) {
            LOG.warning("api " + label + " status " + status + " correlation " + corr);
        }
        ApiException ex = new ApiException(code, message);
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("code", ex.getCode());
        err.put("message", ex.getMessage());
        err.put("fields", ex.getFields());
        Map<String, Object> envelope = new LinkedHashMap<String, Object>();
        envelope.put("ok", Boolean.FALSE);
        envelope.put("error", err);
        envelope.put("correlationId", corr);
        return new Reply(status, Json.stringify(envelope), corr);
    }

    private String generated() {
        return "g" + Long.toString(System.currentTimeMillis(), 36) + "-" + counter.incrementAndGet();
    }

    /** Module and action text that is safe to log (length and characters limited). */
    private static String describe(String module, String action) {
        return clean(module) + "/" + clean(action);
    }

    private static String clean(String s) {
        if (s == null) {
            return "?";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 40; i++) {
            char c = s.charAt(i);
            sb.append(Character.isLetterOrDigit(c) && c < 128 ? c : '_');
        }
        return sb.toString();
    }
}
