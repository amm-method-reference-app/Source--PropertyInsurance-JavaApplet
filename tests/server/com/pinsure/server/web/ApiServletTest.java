package com.pinsure.server.web;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.util.HashMap;
import java.util.Map;

import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.common.Json;
import com.pinsure.server.Dispatcher;
import com.pinsure.server.Module;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.TestEnv;

/** The servlet is a thin wrapper: path, headers, body in; status, headers, JSON out. */
public class ApiServletTest {
    private static final String PW = "Winter2026x";
    private static TestEnv t;
    private static Gateway gateway;

    private ServletStubs.Context context;
    private ApiServlet servlet;

    @BeforeClass
    public static void createDatabase() throws Exception {
        t = TestEnv.create("apiservlet", "auth");
        t.user("agent1", PW, false, "AGENT");
        t.user("auditor1", PW, false, "AUDITOR");
        Map<String, Module> modules = new HashMap<String, Module>();
        modules.put("auth", new ModuleRegistry().modules().get("auth"));
        modules.put("probe", new GatewayTest.Probe("probe"));
        gateway = new Gateway(new Dispatcher(t.env, modules));
    }

    @Before
    public void setUp() throws Exception {
        context = new ServletStubs.Context();
        context.attributes.put(AppListener.ATTR_GATEWAY, gateway);
        servlet = new ApiServlet();
        servlet.init(ServletStubs.config(context.proxy));
    }

    private void run(ServletStubs.Exchange x) throws Exception {
        servlet.service((ServletRequest) x.request(), (ServletResponse) x.response());
    }

    private static ServletStubs.Exchange post(String path, String body) {
        ServletStubs.Exchange x = new ServletStubs.Exchange();
        x.pathInfo = path;
        x.body(body);
        return x;
    }

    private static Map<String, Object> envelope(ServletStubs.Exchange x) {
        return Json.parseObject(x.responseText());
    }

    @SuppressWarnings("unchecked")
    private static String errorCode(ServletStubs.Exchange x) {
        return (String) ((Map<String, Object>) envelope(x).get("error")).get("code");
    }

    @SuppressWarnings("unchecked")
    private static String errorMessage(ServletStubs.Exchange x) {
        return (String) ((Map<String, Object>) envelope(x).get("error")).get("message");
    }

    @SuppressWarnings("unchecked")
    private String login(String user) throws Exception {
        ServletStubs.Exchange x = post("/auth/login", "{\"username\":\"" + user + "\",\"password\":\"" + PW + "\"}");
        run(x);
        assertEquals(x.responseText(), 200, x.status);
        return (String) ((Map<String, Object>) envelope(x).get("data")).get("token");
    }

    private static byte[] utf8(String s) throws Exception {
        return s.getBytes("UTF-8");
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ parsePath

    @Test
    public void aPathWithModuleAndActionIsSplit() {
        assertArrayEquals(new String[] {"policy", "list"}, ApiServlet.parsePath("/policy/list"));
        assertArrayEquals(new String[] {"a", "b"}, ApiServlet.parsePath("/a/b"));
        assertArrayEquals(new String[] {"auth", "changePassword"}, ApiServlet.parsePath("/auth/changePassword"));
    }

    @Test
    public void anyOtherShapeOfPathGivesNoModuleAndNoAction() {
        String[] bad = {null, "", "/", "//", "/a", "/a/", "//b", "a/b", "/a/b/", "/a/b/c", "/a//b", "x",
            "///", "\\a\\b"};
        for (int i = 0; i < bad.length; i++) {
            String[] r = ApiServlet.parsePath(bad[i]);
            assertEquals("path " + bad[i], 2, r.length);
            assertNull("module for " + bad[i], r[0]);
            assertNull("action for " + bad[i], r[1]);
        }
    }

    @Test
    public void parsePathOnlySplitsAndTheGatewayRefusesNamesThatAreNotWords() {
        // the shape is checked here, the characters of the names in Gateway (see aPathThatIsNotModuleSlashActionIs404)
        assertArrayEquals(new String[] {"..", "x"}, ApiServlet.parsePath("/../x"));
        assertEquals(404, gateway.handle("..", "x", null, null, "{}").status);
        assertEquals(404, gateway.handle("%2e%2e", "x", null, null, "{}").status);
    }

    // ------------------------------------------------------------------ readBody

    @Test
    public void readBodyDecodesUtf8IncludingMultibyteCharacters() throws Exception {
        String text = "{\"n\":\"Zoë – € 😀 中文\"}";
        assertEquals(text, ApiServlet.readBody(new ByteArrayInputStream(utf8(text)), 1000));
        assertEquals("", ApiServlet.readBody(new ByteArrayInputStream(new byte[0]), 0));
        assertEquals("", ApiServlet.readBody(new ByteArrayInputStream(new byte[0]), 10));
    }

    @Test
    public void readBodyAcceptsABodyOfExactlyTheLimitAndRefusesOneByteMore() throws Exception {
        String ok = repeat('a', 100);
        assertEquals(ok, ApiServlet.readBody(new ByteArrayInputStream(utf8(ok)), 100));
        try {
            ApiServlet.readBody(new ByteArrayInputStream(utf8(repeat('a', 101))), 100);
            fail("101 bytes must be refused");
        } catch (CharacterCodingException ex) {
            fail("a body that is too large is not an encoding error");
        } catch (IOException ex) {
            assertEquals("TooLarge", ex.getClass().getSimpleName());
        }
    }

    @Test
    public void readBodyStopsAtTheLimitAndDoesNotReadTheRest() throws Exception {
        final long[] served = new long[1];
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                served[0]++;
                return 'a';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                served[0] += len;
                for (int i = 0; i < len; i++) {
                    b[off + i] = 'a';
                }
                return len;
            }
        };
        try {
            ApiServlet.readBody(endless, 50000);
            fail("an endless body must be refused");
        } catch (IOException ex) {
            assertEquals("TooLarge", ex.getClass().getSimpleName());
        }
        assertTrue("read " + served[0], served[0] < 50000 + 2 * 8192);
    }

    @Test
    public void readBodyHandlesBodiesLongerThanItsReadBuffer() throws Exception {
        String big = repeat('x', 30000);
        assertEquals(big, ApiServlet.readBody(new ByteArrayInputStream(utf8(big)), 40000));
    }

    @Test
    public void readBodyRefusesBytesThatAreNotValidUtf8() throws Exception {
        byte[][] bad = {{(byte) 0xC3, (byte) 0x28}, {(byte) 0x80}, {(byte) 0xFF}, {(byte) 0xC3},
            {(byte) 0xC0, (byte) 0xAF}, {(byte) 0xE2, (byte) 0x82}, {(byte) 0xF8, (byte) 0x88, (byte) 0x80,
                (byte) 0x80, (byte) 0x80}, {'a', (byte) 0xED, (byte) 0xA0, (byte) 0x80, 'b'}};
        for (int i = 0; i < bad.length; i++) {
            try {
                String s = ApiServlet.readBody(new ByteArrayInputStream(bad[i]), 100);
                fail("case " + i + " decoded to " + s.length() + " chars");
            } catch (CharacterCodingException ex) {
                // expected
            }
        }
    }

    @Test
    public void readBodyPassesOnAReadFailure() throws Exception {
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        try {
            ApiServlet.readBody(broken, 100);
            fail();
        } catch (IOException ex) {
            assertEquals("connection reset", ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ successful calls

    @Test
    public void aPostIsAnsweredWithJsonUtf8AndTheStandardHeaders() throws Exception {
        String token = login("agent1");
        ServletStubs.Exchange x = post("/probe/ok", "{}").header("X-Session-Token", token)
                .header("X-Correlation-Id", "req-123");
        run(x);
        assertEquals(200, x.status);
        assertEquals("application/json; charset=UTF-8", x.contentType);
        assertEquals("UTF-8", x.characterEncoding);
        assertEquals("no-store", x.responseHeader("Cache-Control"));
        assertEquals("nosniff", x.responseHeader("X-Content-Type-Options"));
        assertEquals("req-123", x.responseHeader("X-Correlation-Id"));
        assertEquals(x.written.size(), x.contentLength);
        assertEquals(1, x.outputStreamRequests);
        Map<String, Object> e = envelope(x);
        assertEquals(Boolean.TRUE, e.get("ok"));
        assertEquals("req-123", e.get("correlationId"));
        assertNull(x.responseHeader("Allow"));
    }

    @Test
    public void theSessionTokenComesFromTheHeaderOnly() throws Exception {
        String token = login("agent1");
        ServletStubs.Exchange noHeader = post("/probe/ok", "{\"token\":\"" + token + "\"}");
        run(noHeader);
        assertEquals(401, noHeader.status);
        assertEquals("E_AUTH", errorCode(noHeader));
        ServletStubs.Exchange wrong = post("/probe/ok", "{}").header("X-Session-Token", "not-a-token");
        run(wrong);
        assertEquals(401, wrong.status);
        assertFalse(wrong.responseText(), wrong.responseText().indexOf("not-a-token") >= 0);
    }

    @Test
    public void aDeniedCallIs403AndAnUnauthenticatedOneIs401() throws Exception {
        ServletStubs.Exchange denied = post("/probe/need", "{}").header("X-Session-Token", login("auditor1"));
        run(denied);
        assertEquals(403, denied.status);
        assertEquals("E_DENIED", errorCode(denied));
        ServletStubs.Exchange anonymous = post("/probe/need", "{}");
        run(anonymous);
        assertEquals(401, anonymous.status);
    }

    @Test
    public void multibyteTextSurvivesTheRoundTripAndTheLengthIsInBytes() throws Exception {
        String text = "Zoë – € 中文 😀";
        Map<String, Object> request = new HashMap<String, Object>();
        request.put("text", text);
        ServletStubs.Exchange x = post("/probe/pub", Json.stringify(request));
        run(x);
        assertEquals(x.responseText(), 200, x.status);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) envelope(x).get("data");
        assertEquals(text, data.get("text"));
        assertEquals(x.written.size(), x.contentLength);
        assertEquals(x.responseText().length() <= x.contentLength, true);
    }

    @Test
    public void theRequestBodyIsReadAsUtf8NotAsThePlatformCharset() throws Exception {
        ServletStubs.Exchange x = new ServletStubs.Exchange();
        x.pathInfo = "/probe/pub";
        x.body = utf8("{\"text\":\"ééé\"}");
        run(x);
        assertEquals(x.responseText(), 200, x.status);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) envelope(x).get("data");
        assertEquals(3L, ((Number) data.get("length")).longValue());
    }

    @Test
    public void theWholeChainWorksThroughTheRealAuthModule() throws Exception {
        String token = login("agent1");
        ServletStubs.Exchange me = post("/auth/me", "").header("X-Session-Token", token);
        run(me);
        assertEquals(me.responseText(), 200, me.status);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) envelope(me).get("data");
        assertTrue(data.toString(), data.toString().indexOf("agent1") >= 0);
        ServletStubs.Exchange bad = post("/auth/login", "{\"username\":\"agent1\",\"password\":\"wrong-password\"}");
        run(bad);
        assertEquals(401, bad.status);
        assertFalse(bad.responseText(), bad.responseText().indexOf("wrong-password") >= 0);
    }

    // ------------------------------------------------------------------ correlation id

    @Test
    public void anInvalidCorrelationHeaderIsReplacedAndTheNewIdIsEchoed() throws Exception {
        String[] bad = {"has space", repeat('a', 41), "a/b", "<b>x</b>", "x;y"};
        for (int i = 0; i < bad.length; i++) {
            ServletStubs.Exchange x = post("/probe/noaction", "{}").header("X-Correlation-Id", bad[i]);
            run(x);
            String echoed = x.responseHeader("X-Correlation-Id");
            assertNotNull(bad[i], echoed);
            assertTrue(echoed, echoed.matches("g[a-z0-9]+-[0-9]+"));
            assertEquals(echoed, envelope(x).get("correlationId"));
        }
    }

    @Test
    public void aMissingCorrelationHeaderGetsAGeneratedId() throws Exception {
        ServletStubs.Exchange x = post("/probe/noaction", "{}");
        run(x);
        assertTrue(x.responseHeader("X-Correlation-Id"), x.responseHeader("X-Correlation-Id").startsWith("g"));
    }

    // ------------------------------------------------------------------ path errors

    @Test
    public void aPathThatIsNotModuleSlashActionIs404() throws Exception {
        String[] bad = {null, "", "/", "/probe", "/probe/", "//ok", "/probe/ok/extra", "probe/ok", "/pro be/ok",
            "/../ok", "/probe/..", "/%2e%2e/ok"};
        for (int i = 0; i < bad.length; i++) {
            ServletStubs.Exchange x = post(bad[i], "{}");
            run(x);
            assertEquals("path " + bad[i], 404, x.status);
            assertEquals("path " + bad[i], "E_NOT_FOUND", errorCode(x));
        }
    }

    @Test
    public void anUnknownModuleOrActionIs404() throws Exception {
        ServletStubs.Exchange a = post("/nomodule/ok", "{}").header("X-Session-Token", login("agent1"));
        run(a);
        assertEquals(404, a.status);
        ServletStubs.Exchange b = post("/probe/noaction", "{}").header("X-Session-Token", login("agent1"));
        run(b);
        assertEquals(404, b.status);
    }

    // ------------------------------------------------------------------ methods

    @Test
    public void everyMethodExceptPostIs405WithAnAllowHeaderAndNoBodyRead() throws Exception {
        String[] methods = {"GET", "PUT", "DELETE", "HEAD", "OPTIONS", "TRACE", "PATCH", "get", "post", "Post", ""};
        for (int i = 0; i < methods.length; i++) {
            ServletStubs.Exchange x = post("/probe/ok", "{}").header("X-Correlation-Id", "m-" + i);
            x.method = methods[i];
            x.bodyStream = new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new IOException("the body of a refused method must not be read");
                }
            };
            run(x);
            assertEquals("method " + methods[i], 405, x.status);
            assertEquals("method " + methods[i], "POST", x.responseHeader("Allow"));
            assertEquals("E_VALIDATION", errorCode(x));
            assertEquals("Use POST for API calls.", errorMessage(x));
            assertEquals("m-" + i, x.responseHeader("X-Correlation-Id"));
            assertEquals("application/json; charset=UTF-8", x.contentType);
        }
    }

    @Test
    public void aNullMethodIsTreatedAsNotPost() throws Exception {
        ServletStubs.Exchange x = post("/probe/ok", "{}");
        x.method = null;
        run(x);
        assertEquals(405, x.status);
    }

    // ------------------------------------------------------------------ body errors

    @Test
    public void aBodyOverTheLimitIs400AndTheGatewayIsNotCalled() throws Exception {
        context.attributes.put(AppListener.ATTR_MAX_BODY, Integer.valueOf(100));
        String token = login("agent1");
        ServletStubs.Exchange x = post("/probe/ok", "{\"text\":\"" + repeat('a', 200) + "\"}")
                .header("X-Session-Token", token).header("X-Correlation-Id", "big-1");
        run(x);
        assertEquals(400, x.status);
        assertEquals("E_VALIDATION", errorCode(x));
        assertEquals("The request is too large.", errorMessage(x));
        assertEquals("big-1", x.responseHeader("X-Correlation-Id"));
    }

    @Test
    public void aBodyOfExactlyTheLimitIsAccepted() throws Exception {
        context.attributes.put(AppListener.ATTR_MAX_BODY, Integer.valueOf(100));
        String prefix = "{\"text\":\"";
        String suffix = "\"}";
        String body = prefix + repeat('a', 100 - prefix.length() - suffix.length()) + suffix;
        assertEquals(100, body.length());
        ServletStubs.Exchange x = post("/probe/pub", body);
        run(x);
        assertEquals(x.responseText(), 200, x.status);
        ServletStubs.Exchange over = post("/probe/pub", body + " ");
        run(over);
        assertEquals(400, over.status);
    }

    @Test
    public void theDefaultLimitIsOneMebibyteWhenTheListenerSetNone() throws Exception {
        context.attributes.remove(AppListener.ATTR_MAX_BODY);
        ServletStubs.Exchange ok = post("/probe/pub", "{\"text\":\"" + repeat('a', 100) + "\"}");
        run(ok);
        assertEquals(200, ok.status);
        ServletStubs.Exchange big = post("/probe/pub", repeat(' ', 1048576 + 1));
        run(big);
        assertEquals(400, big.status);
        assertEquals("The request is too large.", errorMessage(big));
    }

    @Test
    public void aWrongTypeOfMaxBodyAttributeFallsBackToTheDefault() throws Exception {
        context.attributes.put(AppListener.ATTR_MAX_BODY, "100");
        ServletStubs.Exchange x = post("/probe/pub", "{\"text\":\"" + repeat('a', 150) + "\"}");
        run(x);
        assertEquals(x.responseText(), 200, x.status);
    }

    @Test
    public void aBodyThatIsNotUtf8Is400() throws Exception {
        ServletStubs.Exchange x = new ServletStubs.Exchange();
        x.pathInfo = "/probe/pub";
        x.body = new byte[] {'{', '"', 't', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'};
        run(x);
        assertEquals(400, x.status);
        assertEquals("E_VALIDATION", errorCode(x));
        assertEquals("The request body is not valid UTF-8.", errorMessage(x));
    }

    @Test
    public void aBodyThatIsNotJsonIs400FromTheDispatcher() throws Exception {
        ServletStubs.Exchange x = post("/probe/pub", "this is not json");
        run(x);
        assertEquals(400, x.status);
        assertEquals("The request body is not valid JSON.", errorMessage(x));
    }

    @Test
    public void aFailureWhileReadingTheBodyIsNotAnsweredAsAnApiResult() throws Exception {
        ServletStubs.Exchange x = post("/probe/ok", "{}");
        x.bodyStream = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        try {
            run(x);
            fail("the container must see the I/O failure");
        } catch (IOException ex) {
            assertEquals("connection reset", ex.getMessage());
        }
        assertEquals(-1, x.status);
        assertEquals(0, x.written.size());
    }

    // ------------------------------------------------------------------ not started

    @Test
    public void withoutAGatewayEveryCallIs503WithAFixedBody() throws Exception {
        context.attributes.remove(AppListener.ATTR_GATEWAY);
        ServletStubs.Exchange x = post("/probe/ok", "{}").header("X-Session-Token", "tok-should-not-appear");
        run(x);
        assertEquals(503, x.status);
        assertEquals("application/json; charset=UTF-8", x.contentType);
        assertEquals("E_INTERNAL", errorCode(x));
        assertEquals("The service is not available.", errorMessage(x));
        assertFalse(x.responseText(), x.responseText().indexOf("tok-should-not-appear") >= 0);
        assertNull(x.responseHeader("X-Correlation-Id"));
        assertEquals(x.written.size(), x.contentLength);
    }

    @Test
    public void withoutAGatewayEvenAWrongMethodIs503NotAFalseAnswer() throws Exception {
        context.attributes.remove(AppListener.ATTR_GATEWAY);
        ServletStubs.Exchange x = post("/probe/ok", "{}");
        x.method = "GET";
        run(x);
        assertEquals(503, x.status);
        assertEquals("POST", x.responseHeader("Allow"));
    }

    @Test
    public void anAttributeOfTheWrongTypeIsNotUsedAsAGateway() throws Exception {
        context.attributes.put(AppListener.ATTR_GATEWAY, "not a gateway");
        ServletStubs.Exchange x = post("/probe/ok", "{}");
        run(x);
        assertEquals(503, x.status);
    }

    @Test
    public void theServletKeepsNoRequestStateBetweenCalls() throws Exception {
        String token = login("agent1");
        ServletStubs.Exchange first = post("/probe/ok", "{}").header("X-Session-Token", token)
                .header("X-Correlation-Id", "first");
        run(first);
        ServletStubs.Exchange second = post("/probe/ok", "{}");
        run(second);
        assertEquals(200, first.status);
        assertEquals(401, second.status);
        assertTrue(second.responseHeader("X-Correlation-Id"), second.responseHeader("X-Correlation-Id").startsWith("g"));
    }
}
