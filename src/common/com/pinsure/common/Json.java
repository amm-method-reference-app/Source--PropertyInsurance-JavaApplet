package com.pinsure.common;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON reader and writer (Java 6, no third-party library) shared by the applet and the server.
 * Parsed objects are LinkedHashMap, arrays are ArrayList, integers are Long, other numbers are BigDecimal.
 * On output BigDecimal values are written as JSON strings so money never passes through floating point,
 * java.sql.Date as yyyy-MM-dd and java.sql.Timestamp / java.util.Date as yyyy-MM-dd HH:mm:ss.
 */
public final class Json {
    private static final int MAX_DEPTH = 64;

    private final String src;
    private int pos;

    private Json(String src) {
        this.src = src;
    }

    /** Thrown for malformed input. */
    public static final class JsonException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public JsonException(String message) {
            super(message);
        }
    }

    public static Object parse(String text) {
        if (text == null) {
            throw new JsonException("No JSON text");
        }
        Json p = new Json(text);
        p.skipWs();
        Object v = p.readValue(0);
        p.skipWs();
        if (p.pos != text.length()) {
            throw new JsonException("Unexpected data after JSON value at " + p.pos);
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) {
            throw new JsonException("JSON object expected");
        }
        return (Map<String, Object>) v;
    }

    // ------------------------------------------------------------------ reader
    private Object readValue(int depth) {
        if (depth > MAX_DEPTH) {
            throw new JsonException("JSON nested too deeply");
        }
        if (pos >= src.length()) {
            throw new JsonException("Unexpected end of JSON");
        }
        char c = src.charAt(pos);
        switch (c) {
            case '{':
                return readObject(depth);
            case '[':
                return readArray(depth);
            case '"':
                return readString();
            case 't':
                expect("true");
                return Boolean.TRUE;
            case 'f':
                expect("false");
                return Boolean.FALSE;
            case 'n':
                expect("null");
                return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return readNumber();
                }
                throw new JsonException("Unexpected character '" + c + "' at " + pos);
        }
    }

    private void expect(String word) {
        if (!src.startsWith(word, pos)) {
            throw new JsonException("Invalid literal at " + pos);
        }
        pos += word.length();
    }

    private Map<String, Object> readObject(int depth) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        pos++;
        skipWs();
        if (peek() == '}') {
            pos++;
            return m;
        }
        while (true) {
            skipWs();
            if (peek() != '"') {
                throw new JsonException("Object key expected at " + pos);
            }
            String key = readString();
            skipWs();
            if (peek() != ':') {
                throw new JsonException("':' expected at " + pos);
            }
            pos++;
            skipWs();
            m.put(key, readValue(depth + 1));
            skipWs();
            char d = peek();
            pos++;
            if (d == '}') {
                return m;
            }
            if (d != ',') {
                throw new JsonException("',' or '}' expected at " + (pos - 1));
            }
        }
    }

    private List<Object> readArray(int depth) {
        List<Object> list = new ArrayList<Object>();
        pos++;
        skipWs();
        if (peek() == ']') {
            pos++;
            return list;
        }
        while (true) {
            skipWs();
            list.add(readValue(depth + 1));
            skipWs();
            char d = peek();
            pos++;
            if (d == ']') {
                return list;
            }
            if (d != ',') {
                throw new JsonException("',' or ']' expected at " + (pos - 1));
            }
        }
    }

    private String readString() {
        StringBuilder sb = new StringBuilder();
        pos++;
        while (true) {
            if (pos >= src.length()) {
                throw new JsonException("Unterminated string");
            }
            char c = src.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c < 0x20) {
                throw new JsonException("Control character in string at " + (pos - 1));
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (pos >= src.length()) {
                throw new JsonException("Unterminated escape");
            }
            char e = src.charAt(pos++);
            switch (e) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u':
                    if (pos + 4 > src.length()) {
                        throw new JsonException("Bad unicode escape");
                    }
                    try {
                        sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                    } catch (NumberFormatException ex) {
                        throw new JsonException("Bad unicode escape at " + pos);
                    }
                    pos += 4;
                    break;
                default:
                    throw new JsonException("Bad escape \\" + e);
            }
        }
    }

    private Object readNumber() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        boolean fractional = false;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c >= '0' && c <= '9') {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                fractional = true;
                pos++;
            } else {
                break;
            }
        }
        String t = src.substring(start, pos);
        try {
            if (!fractional && t.length() <= 18) {
                return Long.valueOf(t);
            }
            return new BigDecimal(t);
        } catch (NumberFormatException ex) {
            throw new JsonException("Bad number '" + t + "'");
        }
    }

    private char peek() {
        if (pos >= src.length()) {
            throw new JsonException("Unexpected end of JSON");
        }
        return src.charAt(pos);
    }

    private void skipWs() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                break;
            }
        }
    }

    // ------------------------------------------------------------------ writer
    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(256);
        write(sb, value, 0);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v, int depth) {
        if (depth > MAX_DEPTH) {
            throw new JsonException("Value nested too deeply");
        }
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String) {
            quote(sb, (String) v);
        } else if (v instanceof Boolean) {
            sb.append(((Boolean) v).booleanValue() ? "true" : "false");
        } else if (v instanceof BigDecimal) {
            quote(sb, ((BigDecimal) v).toPlainString());
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new JsonException("Non-finite number");
            }
            sb.append(new BigDecimal(d).toPlainString());
        } else if (v instanceof Number) {
            sb.append(((Number) v).longValue());
        } else if (v instanceof java.sql.Date) {
            quote(sb, new SimpleDateFormat("yyyy-MM-dd").format((java.util.Date) v));
        } else if (v instanceof java.util.Date) {
            quote(sb, new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((java.util.Date) v));
        } else if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                quote(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue(), depth + 1);
            }
            sb.append('}');
        } else if (v instanceof Collection) {
            sb.append('[');
            boolean first = true;
            for (Object o : (Collection<?>) v) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                write(sb, o, depth + 1);
            }
            sb.append(']');
        } else if (v instanceof Object[]) {
            sb.append('[');
            Object[] arr = (Object[]) v;
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                write(sb, arr[i], depth + 1);
            }
            sb.append(']');
        } else {
            quote(sb, v.toString());
        }
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        String h = Integer.toHexString(c);
                        sb.append("\\u");
                        for (int k = h.length(); k < 4; k++) {
                            sb.append('0');
                        }
                        sb.append(h);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
