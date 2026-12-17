package com.pinsure.server;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.Properties;

/**
 * File based configuration (endpoints, database, session and lockout limits, paths, schedules).
 * Layers, later wins: built-in defaults, config file, optional local override file (generated secrets),
 * environment variable PINSURE_DB_PASSWORD, system properties named pinsure.&lt;key&gt;.
 * Business thresholds that administrators may change live in the APP_CONFIG table, see {@link Settings}.
 */
public final class Config {
    private final Properties props = new Properties();

    private Config() {
        props.setProperty("db.url", "jdbc:derby://127.0.0.1:1528/pinsuredb");
        props.setProperty("db.user", "pinsure");
        props.setProperty("db.password", "");
        props.setProperty("server.loopbackOnly", "true");
        props.setProperty("session.idleMinutes", "20");
        props.setProperty("session.maxMinutes", "480");
        props.setProperty("security.maxFailedAttempts", "5");
        props.setProperty("security.lockMinutes", "15");
        props.setProperty("security.pbkdf2.iterations", "20000");
        props.setProperty("security.passwordMinLength", "10");
        props.setProperty("search.maxRows", "200");
        props.setProperty("files.dir", "data/documents");
        props.setProperty("files.maxBytes", "1048576");
        props.setProperty("files.allowedExtensions", "txt,csv,pdf,png,jpg,docx");
        props.setProperty("download.ticketSeconds", "60");
        props.setProperty("scheduler.enabled", "true");
        props.setProperty("job.RENEWAL.schedule", "daily 02:00");
        props.setProperty("job.EXPIRATION.schedule", "daily 03:00");
        props.setProperty("job.FRAUD_SCORING.schedule", "daily 04:00");
        props.setProperty("job.PAYMENT.schedule", "daily 05:00");
        props.setProperty("job.RESERVE_REVIEW.schedule", "weekly SUN 01:00");
        props.setProperty("job.REINSURANCE.schedule", "monthly 1 06:00");
        props.setProperty("demo.credentialsFile", "data/demo-credentials.txt");
        props.setProperty("locale", "en_US");
    }

    /** Built-in defaults only (used by tests). */
    public static Config defaults() {
        Config c = new Config();
        c.applyOverrides();
        return c;
    }

    /** Defaults plus the given files, which may be missing. */
    public static Config load(File... files) throws IOException {
        Config c = new Config();
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (f != null && f.isFile()) {
                InputStream in = new FileInputStream(f);
                try {
                    c.props.load(in);
                } finally {
                    in.close();
                }
            }
        }
        c.applyOverrides();
        return c;
    }

    private void applyOverrides() {
        String env = System.getenv("PINSURE_DB_PASSWORD");
        if (env != null && env.length() > 0) {
            props.setProperty("db.password", env);
        }
        for (String key : props.stringPropertyNames()) {
            String sys = System.getProperty("pinsure." + key);
            if (sys != null) {
                props.setProperty(key, sys);
            }
        }
    }

    /** Returns a copy with one value replaced (tests). */
    public Config with(String key, String value) {
        Config c = new Config();
        c.props.putAll(props);
        c.props.setProperty(key, value);
        return c;
    }

    public String get(String key) {
        String v = props.getProperty(key);
        return v == null ? "" : v.trim();
    }

    public String get(String key, String def) {
        String v = props.getProperty(key);
        return v == null || v.trim().length() == 0 ? def : v.trim();
    }

    public int getInt(String key, int def) {
        String v = props.getProperty(key);
        if (v == null || v.trim().length() == 0) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Configuration value " + key + " is not a whole number: " + v);
        }
    }

    public boolean getBool(String key, boolean def) {
        String v = props.getProperty(key);
        if (v == null || v.trim().length() == 0) {
            return def;
        }
        return "true".equalsIgnoreCase(v.trim()) || "yes".equalsIgnoreCase(v.trim()) || "1".equals(v.trim());
    }

    public BigDecimal getDecimal(String key, BigDecimal def) {
        String v = props.getProperty(key);
        if (v == null || v.trim().length() == 0) {
            return def;
        }
        try {
            return new BigDecimal(v.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Configuration value " + key + " is not a number: " + v);
        }
    }

    public int maxRows() {
        return getInt("search.maxRows", 200);
    }
}
