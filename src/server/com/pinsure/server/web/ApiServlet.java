package com.pinsure.server.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.pinsure.common.ApiProtocol;

/**
 * The HTTP wrapper around {@link Gateway}: it reads the path after {@code /api/} ({@code <module>/<action>}), the
 * headers {@code X-Session-Token} and {@code X-Correlation-Id} and the UTF-8 body, hands them to the gateway and
 * writes the status and JSON text it returns. Only POST is accepted. All logic lives in the gateway and the
 * dispatcher.
 */
public class ApiServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    public static final String CONTENT_TYPE = "application/json; charset=UTF-8";

    /** Thrown when the body is larger than the limit. */
    private static final class TooLarge extends IOException {
        private static final long serialVersionUID = 1L;
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        if (!"POST".equals(req.getMethod())) {
            resp.setHeader("Allow", "POST");
            Gateway g = gateway();
            if (g == null) {
                send(resp, 503, "{\"ok\":false,\"error\":{\"code\":\"E_INTERNAL\",\"message\":\"The service is not available.\","
                        + "\"fields\":{}}}", null);
            } else {
                Gateway.Reply r = g.error(405, ApiProtocol.E_VALIDATION, "Use POST for API calls.",
                        req.getHeader(ApiProtocol.CORRELATION_HEADER));
                send(resp, 405, r.body, r.correlationId);
            }
            return;
        }
        doPost(req, resp);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        Gateway g = gateway();
        if (g == null) {
            send(resp, 503, "{\"ok\":false,\"error\":{\"code\":\"E_INTERNAL\",\"message\":\"The service is not available.\","
                    + "\"fields\":{}}}", null);
            return;
        }
        String correlation = req.getHeader(ApiProtocol.CORRELATION_HEADER);
        String[] parts = parsePath(req.getPathInfo());
        String body;
        try {
            body = readBody(req.getInputStream(), maxBody());
        } catch (TooLarge ex) {
            Gateway.Reply r = g.error(400, ApiProtocol.E_VALIDATION, "The request is too large.", correlation);
            send(resp, r.status, r.body, r.correlationId);
            return;
        } catch (CharacterCodingException ex) {
            Gateway.Reply r = g.error(400, ApiProtocol.E_VALIDATION, "The request body is not valid UTF-8.",
                    correlation);
            send(resp, r.status, r.body, r.correlationId);
            return;
        }
        Gateway.Reply r = g.handle(parts[0], parts[1], req.getHeader(ApiProtocol.TOKEN_HEADER), correlation, body);
        send(resp, r.status, r.body, r.correlationId);
    }

    /** The gateway the listener stored in the servlet context; null before the listener has started it. */
    Gateway gateway() {
        Object o = getServletContext().getAttribute(AppListener.ATTR_GATEWAY);
        return o instanceof Gateway ? (Gateway) o : null;
    }

    private int maxBody() {
        Object o = getServletContext().getAttribute(AppListener.ATTR_MAX_BODY);
        return o instanceof Integer ? ((Integer) o).intValue() : ApiProtocol.MAX_BODY_BYTES;
    }

    /** {@code /module/action} to {module, action}; a path with another shape gives {null, null} (404 later). */
    static String[] parsePath(String pathInfo) {
        String[] none = new String[] {null, null};
        if (pathInfo == null || pathInfo.length() < 4 || pathInfo.charAt(0) != '/') {
            return none;
        }
        String rest = pathInfo.substring(1);
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1 || rest.indexOf('/', slash + 1) >= 0) {
            return none;
        }
        return new String[] {rest.substring(0, slash), rest.substring(slash + 1)};
    }

    /** Reads at most {@code max} bytes and decodes them as strict UTF-8. */
    static String readBody(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buffer)) >= 0) {
            total += n;
            if (total > max) {
                throw new TooLarge();
            }
            out.write(buffer, 0, n);
        }
        byte[] bytes = out.toByteArray();
        CharsetDecoder decoder = UTF8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String text = decoder.decode(ByteBuffer.wrap(bytes)).toString();
        if (hasSurrogate(text)) {
            requireCanonical(text, bytes);
        }
        return text;
    }

    private static boolean hasSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch) || Character.isLowSurrogate(ch)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The Java 6 UTF-8 decoder also accepts surrogates written as three-byte sequences (CESU-8), which is not UTF-8.
     * Text with surrogates is therefore encoded again and must give exactly the bytes that were received; a lone
     * surrogate fails the strict encoder.
     */
    private static void requireCanonical(String text, byte[] original) throws CharacterCodingException {
        ByteBuffer again = UTF8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text));
        if (again.remaining() != original.length) {
            throw new CharacterCodingException();
        }
        for (int i = 0; i < original.length; i++) {
            if (again.get() != original[i]) {
                throw new CharacterCodingException();
            }
        }
    }

    private static void send(HttpServletResponse resp, int status, String body, String correlationId)
            throws IOException {
        byte[] bytes = body.getBytes(UTF8);
        resp.setStatus(status);
        resp.setContentType(CONTENT_TYPE);
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        if (correlationId != null) {
            resp.setHeader(ApiProtocol.CORRELATION_HEADER, correlationId);
        }
        resp.setContentLength(bytes.length);
        OutputStream os = resp.getOutputStream();
        os.write(bytes);
        os.flush();
    }
}
