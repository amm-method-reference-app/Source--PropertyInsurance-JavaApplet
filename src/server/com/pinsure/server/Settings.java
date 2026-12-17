package com.pinsure.server;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;

/** Administrator-changeable business thresholds, read from the APP_CONFIG table on every use. */
public final class Settings {
    private Settings() {
    }

    public static String get(Connection c, String key, String def) throws SQLException {
        Object v = Sql.scalar(c, "SELECT CONFIG_VALUE FROM APP_CONFIG WHERE CONFIG_KEY = ?", key);
        return v == null ? def : v.toString().trim();
    }

    public static BigDecimal decimal(Connection c, String key, BigDecimal def) throws SQLException {
        String v = get(c, key, null);
        if (v == null) {
            return def;
        }
        try {
            return new BigDecimal(v);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Setting " + key + " is not a number");
        }
    }

    public static int integer(Connection c, String key, int def) throws SQLException {
        String v = get(c, key, null);
        if (v == null) {
            return def;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Setting " + key + " is not a whole number");
        }
    }
}
