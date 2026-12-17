package com.pinsure.applet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.pinsure.common.ApiProtocol;

/** Envelope parsing and base URL building, from canned JSON text. No network is used. */
public class ApiClientTest {

    private static ApiFailure failureOf(int status, String text) {
        try {
            ApiClient.parseEnvelope(status, text);
        } catch (ApiFailure f) {
            return f;
        }
        fail("expected an ApiFailure for: " + text);
        return null;
    }

    @Test
    public void successEnvelopeGivesTheDataMap() {
        Map<String, Object> data = ApiClient.parseEnvelope(200,
                "{\"ok\":true,\"data\":{\"token\":\"abc\",\"idleMinutes\":20,\"user\":{\"username\":\"adm\"}}}");
        assertEquals("abc", data.get("token"));
        assertEquals(Long.valueOf(20), data.get("idleMinutes"));
        assertEquals("adm", ((Map<?, ?>) data.get("user")).get("username"));
    }

    @Test
    public void successWithListResponseKeepsRowsAndFlags() {
        Map<String, Object> data = ApiClient.parseEnvelope(200,
                "{\"ok\":true,\"data\":{\"rows\":[{\"claimNo\":\"C1\",\"totalPaid\":\"10.50\"}],\"count\":1,"
                + "\"truncated\":false,\"limit\":200}}");
        List<Map<String, Object>> rows = Ui.rows(data);
        assertEquals(1, rows.size());
        assertEquals("10.50", rows.get(0).get("totalPaid"));
        assertEquals(Boolean.FALSE, data.get("truncated"));
    }

    @Test
    public void successWithoutDataGivesAnEmptyMap() {
        Map<String, Object> data = ApiClient.parseEnvelope(200, "{\"ok\":true}");
        assertNotNull(data);
        assertTrue(data.isEmpty());
    }

    @Test
    public void errorEnvelopeCarriesCodeMessageAndFields() {
        ApiFailure f = failureOf(400, "{\"ok\":false,\"error\":{\"code\":\"E_VALIDATION\","
                + "\"message\":\"Please correct the fields.\",\"fields\":{\"lastName\":\"Required\","
                + "\"creditScore\":\"Must be 300 to 850\"}}}");
        assertEquals(ApiProtocol.E_VALIDATION, f.getCode());
        assertEquals("Please correct the fields.", f.getMessage());
        assertEquals(400, f.getHttpStatus());
        assertEquals(2, f.getFields().size());
        assertEquals("Required", f.getFields().get("lastName"));
        assertEquals("Must be 300 to 850", f.getFields().get("creditScore"));
        assertFalse(f.isSessionEnded());
    }

    @Test
    public void authErrorsEndTheSession() {
        ApiFailure auth = failureOf(401, "{\"ok\":false,\"error\":{\"code\":\"E_AUTH\",\"message\":\"Sign in.\"}}");
        assertTrue(auth.isSessionEnded());
        assertEquals(401, auth.getHttpStatus());
        assertTrue(auth.getFields().isEmpty());
        ApiFailure expired = failureOf(401,
                "{\"ok\":false,\"error\":{\"code\":\"E_EXPIRED\",\"message\":\"Session expired.\"}}");
        assertTrue(expired.isSessionEnded());
        assertEquals("Session expired.", expired.getMessage());
    }

    @Test
    public void deniedAndLockedDoNotEndTheSession() {
        ApiFailure denied = failureOf(403, "{\"ok\":false,\"error\":{\"code\":\"E_DENIED\",\"message\":\"No.\"}}");
        assertEquals(ApiProtocol.E_DENIED, denied.getCode());
        assertFalse(denied.isSessionEnded());
        ApiFailure locked = failureOf(403, "{\"ok\":false,\"error\":{\"code\":\"E_LOCKED\",\"message\":\"Locked.\"}}");
        assertEquals(ApiProtocol.E_LOCKED, locked.getCode());
        assertFalse(locked.isSessionEnded());
    }

    @Test
    public void businessErrorKeepsItsCodeAndStatus() {
        ApiFailure f = failureOf(409, "{\"ok\":false,\"error\":{\"code\":\"E_CONFLICT\","
                + "\"message\":\"The record changed.\",\"fields\":{}}}");
        assertEquals(ApiProtocol.E_CONFLICT, f.getCode());
        assertEquals(409, f.getHttpStatus());
        assertEquals("The record changed.", f.getMessage());
    }

    @Test
    public void missingMessageGetsASafeDefault() {
        ApiFailure f = failureOf(403, "{\"ok\":false,\"error\":{\"code\":\"E_DENIED\"}}");
        assertEquals("You do not have permission for this operation.", f.getMessage());
        ApiFailure g = failureOf(500, "{\"ok\":false,\"error\":{\"code\":\"E_INTERNAL\"}}");
        assertEquals("The request failed.", g.getMessage());
    }

    @Test
    public void malformedJsonIsABadResponse() {
        ApiFailure f = failureOf(200, "<html>proxy error</html>");
        assertEquals(ApiFailure.E_BAD_RESPONSE, f.getCode());
        assertFalse("raw server text must not be shown", f.getMessage().contains("proxy"));
        assertEquals(200, f.getHttpStatus());
    }

    @Test
    public void emptyAndTruncatedBodiesAreBadResponses() {
        assertEquals(ApiFailure.E_BAD_RESPONSE, failureOf(502, "").getCode());
        assertEquals(ApiFailure.E_BAD_RESPONSE, failureOf(200, "{\"ok\":tr").getCode());
    }

    @Test
    public void missingOkFlagIsABadResponse() {
        assertEquals(ApiFailure.E_BAD_RESPONSE, failureOf(200, "{\"data\":{}}").getCode());
        assertEquals(ApiFailure.E_BAD_RESPONSE, failureOf(200, "{\"ok\":\"yes\",\"data\":{}}").getCode());
    }

    @Test
    public void failureWithoutErrorObjectIsABadResponse() {
        assertEquals(ApiFailure.E_BAD_RESPONSE, failureOf(500, "{\"ok\":false}").getCode());
        assertEquals(ApiFailure.E_BAD_RESPONSE, failureOf(500, "{\"ok\":false,\"error\":\"boom\"}").getCode());
    }

    @Test
    public void baseUrlKeepsSchemeHostAndPort() throws MalformedURLException {
        assertEquals("http://127.0.0.1:8080" + ApiProtocol.API_PATH,
                ApiClient.baseUrlFor(new URL("http://127.0.0.1:8080/pinsure/applet/")));
        assertEquals("https://training.example.test" + ApiProtocol.API_PATH,
                ApiClient.baseUrlFor(new URL("https://training.example.test/pinsure/applet/")));
        assertEquals("http://localhost:9090" + ApiProtocol.API_PATH,
                ApiClient.baseUrlFor(new URL("HTTP://localhost:9090/x/")));
    }

    @Test
    public void baseUrlBracketsAnIpv6Host() throws MalformedURLException {
        assertEquals("http://[::1]:8080" + ApiProtocol.API_PATH,
                ApiClient.baseUrlFor(new URL("http://[::1]:8080/pinsure/applet/")));
    }

    @Test
    public void baseUrlIgnoresPathAndQueryOfTheCodeBase() throws MalformedURLException {
        assertEquals("http://host1:81" + ApiProtocol.API_PATH,
                ApiClient.baseUrlFor(new URL("http://host1:81/deep/path/?a=b")));
    }

    @Test
    public void baseUrlRejectsNonHttpAndMissingCodeBase() throws MalformedURLException {
        try {
            ApiClient.baseUrlFor(new URL("file:/C:/applet/"));
            fail("file code base must be refused");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
        try {
            ApiClient.baseUrlFor(new URL("ftp://example.test/applet/"));
            fail("ftp code base must be refused");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
        try {
            ApiClient.baseUrlFor(null);
            fail("null code base must be refused");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void correlationIdsAreUniqueAndAcceptedByTheServer() {
        String a = ApiClient.newCorrelationId();
        String b = ApiClient.newCorrelationId();
        assertFalse(a.equals(b));
        assertTrue(a.matches("[A-Za-z0-9._-]{1,40}"));
        assertTrue(b.matches("[A-Za-z0-9._-]{1,40}"));
    }

    @Test
    public void failureWithNullFieldsHasAnEmptyFieldMap() {
        ApiFailure f = new ApiFailure(ApiFailure.E_NETWORK, "No answer.", null, 0);
        assertTrue(f.getFields().isEmpty());
        assertEquals(ApiFailure.E_NETWORK, f.getCode());
        assertFalse(f.isSessionEnded());
    }
}
