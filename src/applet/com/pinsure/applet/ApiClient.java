package com.pinsure.applet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.swing.JComponent;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Json;

/**
 * The only class that talks to the server. {@link #call} is blocking and must not run on the Event Dispatch
 * Thread; {@link #submit} runs it in a SwingWorker and delivers the result on the EDT.
 * Every request is a POST to {base}/{module}/{action} with a JSON body and the session token header.
 */
public final class ApiClient {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int TIMEOUT_MILLIS = 15000;
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final AtomicInteger COUNTER = new AtomicInteger();

    private final String baseUrl;
    private final Session session;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile ClientListener listener;

    public ApiClient(String baseUrl, Session session) {
        this.baseUrl = baseUrl;
        this.session = session;
    }

    public void setListener(ClientListener l) {
        this.listener = l;
    }

    public Session session() {
        return session;
    }

    /**
     * Same origin API base for an applet code base: scheme, host and port of the code base plus the API path.
     * Only http and https are accepted; the host always comes from the code base, never from user input.
     */
    public static String baseUrlFor(URL codeBase) {
        if (codeBase == null) {
            throw new IllegalArgumentException("No code base");
        }
        String protocol = codeBase.getProtocol();
        if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
            throw new IllegalArgumentException("The applet must be loaded over http or https");
        }
        String host = codeBase.getHost();
        if (host == null || host.length() == 0) {
            throw new IllegalArgumentException("The code base has no host");
        }
        StringBuilder sb = new StringBuilder();
        sb.append(protocol.toLowerCase()).append("://");
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            sb.append('[').append(host).append(']');
        } else {
            sb.append(host);
        }
        if (codeBase.getPort() != -1) {
            sb.append(':').append(codeBase.getPort());
        }
        sb.append(ApiProtocol.API_PATH);
        return sb.toString();
    }

    /** Parses one response body into the {@code data} map, or throws the ApiFailure the error envelope describes. */
    public static Map<String, Object> parseEnvelope(int httpStatus, String text) {
        Map<String, Object> env;
        try {
            env = Json.parseObject(text);
        } catch (RuntimeException ex) {
            throw new ApiFailure(ApiFailure.E_BAD_RESPONSE,
                    "The server sent a response the applet cannot read (HTTP " + httpStatus + ").", null, httpStatus);
        }
        Object ok = env.get("ok");
        if (Boolean.TRUE.equals(ok)) {
            Object data = env.get("data");
            if (data instanceof Map) {
                return castMap(data);
            }
            return new LinkedHashMap<String, Object>();
        }
        Object err = env.get("error");
        if (!Boolean.FALSE.equals(ok) || !(err instanceof Map)) {
            throw new ApiFailure(ApiFailure.E_BAD_RESPONSE,
                    "The server sent a response the applet cannot read (HTTP " + httpStatus + ").", null, httpStatus);
        }
        Map<String, Object> e = castMap(err);
        String code = e.get("code") == null ? ApiProtocol.E_INTERNAL : String.valueOf(e.get("code"));
        String message = e.get("message") == null ? defaultMessage(code) : String.valueOf(e.get("message"));
        Map<String, String> fields = new LinkedHashMap<String, String>();
        Object f = e.get("fields");
        if (f instanceof Map) {
            for (Map.Entry<String, Object> en : castMap(f).entrySet()) {
                fields.put(en.getKey(), en.getValue() == null ? "" : String.valueOf(en.getValue()));
            }
        }
        throw new ApiFailure(code, message, fields, httpStatus);
    }

    static String defaultMessage(String code) {
        if (ApiProtocol.E_AUTH.equals(code) || ApiProtocol.E_EXPIRED.equals(code)) {
            return "Please sign in.";
        }
        if (ApiProtocol.E_DENIED.equals(code)) {
            return "You do not have permission for this operation.";
        }
        if (ApiProtocol.E_VALIDATION.equals(code)) {
            return "Please correct the highlighted fields.";
        }
        return "The request failed.";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    /** A new correlation id: letters, digits and dashes only, at most 40 characters, as the server requires. */
    static String newCorrelationId() {
        return "a" + Long.toString(System.currentTimeMillis(), 36) + "-" + COUNTER.incrementAndGet();
    }

    /** Sends one request and returns the parsed {@code data} map. Blocking: never call this on the EDT. */
    public Map<String, Object> call(String module, String action, Map<String, Object> body) {
        String payload = Json.stringify(body == null ? new LinkedHashMap<String, Object>() : body);
        byte[] bytes = payload.getBytes(UTF8);
        if (bytes.length > ApiProtocol.MAX_BODY_BYTES) {
            throw new ApiFailure(ApiProtocol.E_VALIDATION,
                    "The request is larger than the server accepts (1 MB).", null, 0);
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + "/" + module + "/" + action);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(TIMEOUT_MILLIS);
            conn.setReadTimeout(TIMEOUT_MILLIS);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty(ApiProtocol.CORRELATION_HEADER, newCorrelationId());
            String token = session.token();
            if (token != null) {
                conn.setRequestProperty(ApiProtocol.TOKEN_HEADER, token);
            }
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = readAll(in);
            Map<String, Object> data = parseEnvelope(status, text);
            session.touch(System.currentTimeMillis());
            return data;
        } catch (SocketTimeoutException ex) {
            throw new ApiFailure(ApiFailure.E_NETWORK,
                    "The server did not answer within 15 seconds. Try again.", null, 0);
        } catch (IOException ex) {
            throw new ApiFailure(ApiFailure.E_NETWORK,
                    "The server could not be reached. Check the connection and try again.", null, 0);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_RESPONSE_BYTES) {
                    throw new IOException("response too large");
                }
            }
            return new String(buf.toByteArray(), UTF8);
        } finally {
            in.close();
        }
    }

    /**
     * Runs a request off the EDT. The listed components are disabled until the response arrives (duplicate
     * submission prevention) and get their earlier enabled state back before the callback runs.
     * Must be called on the EDT.
     */
    public void submit(final String module, final String action, final Map<String, Object> body,
            final Callback callback, final JComponent... disable) {
        final boolean[] before = new boolean[disable == null ? 0 : disable.length];
        for (int i = 0; i < before.length; i++) {
            before[i] = disable[i].isEnabled();
            disable[i].setEnabled(false);
        }
        if (inFlight.incrementAndGet() == 1) {
            notifyBusy(true);
        }
        SwingWorker<Object, Void> worker = new SwingWorker<Object, Void>() {
            @Override
            protected Object doInBackground() {
                try {
                    return call(module, action, body);
                } catch (ApiFailure f) {
                    return f;
                } catch (RuntimeException ex) {
                    return new ApiFailure(ApiProtocol.E_INTERNAL, "The applet could not complete the request.",
                            null, 0);
                }
            }

            @Override
            protected void done() {
                Object result;
                try {
                    result = get();
                } catch (Exception ex) {
                    result = new ApiFailure(ApiProtocol.E_INTERNAL, "The applet could not complete the request.",
                            null, 0);
                }
                for (int i = 0; i < before.length; i++) {
                    disable[i].setEnabled(before[i]);
                }
                if (inFlight.decrementAndGet() == 0) {
                    notifyBusy(false);
                }
                deliver(result, callback);
            }
        };
        worker.execute();
    }

    @SuppressWarnings("unchecked")
    private void deliver(Object result, Callback callback) {
        ClientListener l = listener;
        if (result instanceof ApiFailure) {
            ApiFailure f = (ApiFailure) result;
            if (l != null) {
                l.reachabilityChanged(!ApiFailure.E_NETWORK.equals(f.getCode()));
            }
            boolean handled = callback != null && callback.failed(f);
            if (f.isSessionEnded()) {
                session.clear();
                if (l != null) {
                    l.sessionEnded(f.getMessage());
                }
            } else if (!handled && l != null) {
                l.showFailure(f);
            }
            return;
        }
        if (l != null) {
            l.reachabilityChanged(true);
        }
        if (callback != null) {
            callback.success((Map<String, Object>) result);
        }
    }

    private void notifyBusy(final boolean busy) {
        final ClientListener l = listener;
        if (l == null) {
            return;
        }
        if (SwingUtilities.isEventDispatchThread()) {
            l.busyChanged(busy);
        } else {
            SwingUtilities.invokeLater(new Runnable() {
                public void run() {
                    l.busyChanged(busy);
                }
            });
        }
    }
}
