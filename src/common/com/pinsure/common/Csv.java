package com.pinsure.common;

import java.util.List;

/**
 * CSV writer (RFC 4180 quoting). Text cells that start with a spreadsheet formula character
 * (= + - @ tab CR) and are not plain numbers get a leading apostrophe so a spreadsheet will not run them.
 */
public final class Csv {
    private Csv() {
    }

    public static String escape(Object value) {
        if (value == null) {
            return "";
        }
        String s = String.valueOf(value);
        if (s.length() > 0 && isFormulaStart(s.charAt(0)) && !looksNumeric(s)) {
            s = "'" + s;
        }
        boolean quote = s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0
                || s.indexOf('\r') >= 0 || s.startsWith(" ") || s.endsWith(" ");
        if (!quote) {
            return s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    public static String row(List<?> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escape(cells.get(i)));
        }
        return sb.toString();
    }

    /** Header row plus data rows, CRLF line endings. */
    public static String table(List<String> headers, List<? extends List<?>> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(row(headers)).append("\r\n");
        for (List<?> r : rows) {
            sb.append(row(r)).append("\r\n");
        }
        return sb.toString();
    }

    private static boolean isFormulaStart(char c) {
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r';
    }

    private static boolean looksNumeric(String s) {
        try {
            new java.math.BigDecimal(s);
            return true;
        } catch (NumberFormatException ex) {
            return false;
        }
    }
}
