package com.pinsure.applet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/** Small helpers: request bodies, text rendering, result lines, choices and upload content types. */
public class HelpersTest {

    private static Map<String, Object> data(String json) {
        return ApiClient.parseEnvelope(200, "{\"ok\":true,\"data\":" + json + "}");
    }

    @Test
    public void argsDropsNullValuesAndKeepsOrder() {
        Map<String, Object> m = Detail.args("policyId", Long.valueOf(5), "note", null, "reason", "late");
        assertEquals(2, m.size());
        assertEquals("[policyId, reason]", m.keySet().toString());
        assertEquals(Long.valueOf(5), m.get("policyId"));
        assertTrue(Detail.args().isEmpty());
    }

    @Test
    public void renderShowsNestedMapsAndLists() {
        Map<String, Object> d = data("{\"claimNo\":\"C-1\",\"insured\":{\"name\":\"Pat\"},"
                + "\"reserves\":[{\"amount\":\"100.00\"},{\"amount\":\"50.00\"}],\"notes\":[\"a\"],\"gone\":null}");
        String text = Detail.render(d);
        assertTrue(text, text.contains("claimNo: C-1\n"));
        assertTrue(text, text.contains("insured:\n  name: Pat\n"));
        assertTrue(text, text.contains("reserves: 2 items\n"));
        assertTrue(text, text.contains("  [1]\n    amount: 100.00\n"));
        assertTrue(text, text.contains("notes: 1 item\n  a\n"));
        assertTrue(text, text.contains("gone: \n"));
        assertEquals("", Detail.render(null));
    }

    @Test
    public void linesJoinTheChosenKeys() {
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        r.put("a", "x");
        r.put("b", Long.valueOf(2));
        rows.add(r);
        List<String> lines = Detail.lines(rows, "a", "b", "missing");
        assertEquals(1, lines.size());
        assertEquals("x  2  ", lines.get(0));
    }

    @Test
    public void uiListHelpersTolerateMissingOrWrongTypes() {
        Map<String, Object> d = data("{\"rows\":[{\"a\":1},\"junk\",null],\"allowed\":[\"OPEN\",null,\"CLOSED\"],"
                + "\"claim\":{\"id\":3},\"text\":\"not a list\"}");
        assertEquals(1, Ui.rows(d).size());
        assertEquals(2, Ui.strings(d, "allowed").size());
        assertEquals("CLOSED", Ui.strings(d, "allowed").get(1));
        assertTrue(Ui.strings(d, "text").isEmpty());
        assertTrue(Ui.list(d, "nothing").isEmpty());
        assertEquals(Long.valueOf(3), Ui.map(d, "claim").get("id"));
        assertTrue(Ui.map(d, "text").isEmpty());
        assertTrue(Ui.rows(null).isEmpty());
        assertEquals("", Ui.text(null));
        assertEquals("7", Ui.text(Long.valueOf(7)));
    }

    @Test
    public void resultLineReportsCountAndTruncation() {
        assertEquals("No matches for these criteria.",
                Ui.resultLine(data("{\"rows\":[],\"count\":0,\"truncated\":false,\"limit\":200}")));
        assertEquals("1 row.", Ui.resultLine(data("{\"rows\":[{\"a\":1}],\"count\":1,\"truncated\":false}")));
        String truncated = Ui.resultLine(data("{\"rows\":[{\"a\":1},{\"a\":2}],\"count\":200,\"truncated\":true}"));
        assertTrue(truncated, truncated.startsWith("200 rows."));
        assertTrue(truncated, truncated.contains("truncated"));
        assertEquals("2 rows.", Ui.resultLine(data("{\"rows\":[{\"a\":1},{\"a\":2}]}")));
        assertEquals("3 rows.", Ui.resultLine(data("{\"jobs\":[]}"), 3));
    }

    @Test
    public void choicesCarryValueAndLabel() {
        Choice c = new Choice("PL-12", "Twelve payments");
        assertEquals("PL-12", c.value());
        assertEquals("Twelve payments", c.label());
        assertEquals("Twelve payments", c.toString());
        assertEquals("X", new Choice("X", null).label());
        assertEquals("", new Choice(null, null).value());

        List<Map<String, Object>> rows = Ui.rows(data("{\"rows\":[{\"planCode\":\"A\",\"planName\":\"Annual\"},"
                + "{\"planCode\":\"M\",\"planName\":null}]}"));
        List<Choice> choices = Ui.choices(rows, "planCode", "planName");
        assertEquals(2, choices.size());
        assertEquals("A", choices.get(0).value());
        assertEquals("Annual", choices.get(0).label());
        assertEquals("", choices.get(1).label());
        assertEquals("B", Ui.choicesOf(java.util.Arrays.asList("A", "B")).get(1).label());
    }

    @Test
    public void uploadContentTypeComesFromTheExtension() {
        assertEquals("application/pdf", FileDialogs.contentTypeFor("Policy.PDF"));
        assertEquals("image/jpeg", FileDialogs.contentTypeFor("photo.jpeg"));
        assertEquals("image/jpeg", FileDialogs.contentTypeFor("a.b.jpg"));
        assertEquals("image/png", FileDialogs.contentTypeFor("x.png"));
        assertEquals("text/plain", FileDialogs.contentTypeFor("notes.txt"));
        assertEquals("text/csv", FileDialogs.contentTypeFor("t.csv"));
        assertEquals("application/octet-stream", FileDialogs.contentTypeFor("run.exe"));
        assertEquals("application/octet-stream", FileDialogs.contentTypeFor("noextension"));
        assertEquals("application/octet-stream", FileDialogs.contentTypeFor(null));
    }

    @Test
    public void uploadLimitLeavesRoomForBase64InTheRequestBody() {
        long encoded = (FileDialogs.MAX_UPLOAD_BYTES + 2) / 3 * 4;
        assertTrue(encoded + 2048 < 1048576L);
    }

    @Test
    public void decimalAndWholeNumberParsing() {
        assertEquals(new BigDecimal("2.5"), Form.parseDecimal(" 2.5 ", 2));
        assertEquals(new BigDecimal("2.50"), Form.parseDecimal("2.50", 1));
        assertNull(Form.parseDecimal("2.555", 2));
        assertNull(Form.parseDecimal("abc", 2));
        assertEquals(Long.valueOf(12), Form.parseLong(" 12 "));
        assertNull(Form.parseLong("1.5"));
        assertNull(Form.parseLong(""));
    }

    @Test
    public void numericallyEqualTextsAreTheSameChoice() {
        assertTrue(Form.sameValue("500", "500.00"));
        assertTrue(Form.sameValue("A", "A"));
        assertFalse(Form.sameValue("500", "1000"));
        assertFalse(Form.sameValue("A", "B"));
    }
}
