package com.pinsure.server.tools;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Sql;
import com.pinsure.server.SqlScript;

/**
 * Creates, verifies and resets the demo database. Every command refuses a datastore that is not local and does not
 * carry the exact demo title in DB_MARKER. Init refuses a database that already has the schema; reset deletes
 * only after the operator types {@link #RESET_PHRASE}.
 *
 * <p>Usage: {@code DatabaseTool init|verify|reset [config-file]}. Seeding is {@link DemoSeeder}.
 */
public final class DatabaseTool {
    /** The exact value of APP_TITLE in DB_MARKER. Changing it breaks every existing demo database. */
    public static final String DEMO_TITLE = "PropertyInsurance-JavaApplet DEMO DATABASE - synthetic data only";
    /** The operator must type this exact phrase before any row is deleted. */
    public static final String RESET_PHRASE = "DELETE ALL DEMO DATA";
    public static final String DEFAULT_CONFIG = "config/pinsure.properties";
    public static final String SCHEMA_FILE = "database/schema.sql";
    public static final String REFERENCE_FILE = "database/reference-data.sql";

    /** Tables that make up the seed targets "related operational records" (see docs/status). */
    public static final List<String> RELATED_TABLES = Arrays.asList(
            "PROPERTY", "POLICY_COVERAGE", "POLICY_HISTORY", "ENDORSEMENT", "UW_REFERRAL", "INVOICE",
            "PREMIUM_PAYMENT", "PAYMENT_ALLOCATION", "REFUND", "LEDGER_ENTRY", "COMMISSION_TXN", "CLAIM",
            "CLAIM_RESERVE", "CLAIM_PAYMENT", "CLAIM_ACTIVITY", "CLAIM_FRAUD_SCORE", "SUBROGATION",
            "SUBRO_RECOVERY", "CESSION", "TASK", "NOTIFICATION", "DOCUMENT", "CORRESPONDENCE");

    private DatabaseTool() {
    }

    /** Null when the URL names a local datastore; otherwise the reason it is refused. */
    public static String localProblem(String url) {
        if (url == null || url.length() == 0) {
            return "db.url is empty";
        }
        if (url.startsWith("jdbc:derby://")) {
            String rest = url.substring("jdbc:derby://".length());
            int slash = rest.indexOf('/');
            String hostPort = slash < 0 ? rest : rest.substring(0, slash);
            int colon = hostPort.indexOf(':');
            String host = colon < 0 ? hostPort : hostPort.substring(0, colon);
            if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
                return null;
            }
            return "the database host must be 127.0.0.1 or localhost, not " + host;
        }
        if (url.startsWith("jdbc:derby:")) {
            String path = url.substring("jdbc:derby:".length());
            if (path.startsWith("memory:")) {
                return "an in-memory database is not persistent and cannot be used for the demo";
            }
            if (path.startsWith("//") || path.startsWith("\\\\")) {
                return "an embedded database must be a local folder, not a network path";
            }
            return null;
        }
        return "db.url must be a Derby URL";
    }

    /** Null when the open connection holds the demo marker, otherwise the reason it is refused. */
    public static String demoProblem(Connection c) throws SQLException {
        if (!tableExists(c, "DB_MARKER")) {
            return "the database has no DB_MARKER table, so it was not created as the demo database";
        }
        Object title = Sql.scalar(c, "SELECT MARKER_VALUE FROM DB_MARKER WHERE MARKER_NAME = 'APP_TITLE'");
        if (title == null || !DEMO_TITLE.equals(title.toString())) {
            return "the database title does not match the demo marker";
        }
        return null;
    }

    public static int init(Config config, PrintStream out) throws Exception {
        String url = withCreate(config.get("db.url"));
        String problem = localProblem(url);
        if (problem != null) {
            out.println("REFUSED: " + problem);
            return 1;
        }
        Db db = new Db(url, config.get("db.user"), config.get("db.password"));
        Connection c = db.open();
        try {
            if (tableExists(c, "APP_ROLE")) {
                out.println("REFUSED: the database already holds the schema. Use verify, or reset and then init.");
                return 1;
            }
            SqlScript.run(c, new File(SCHEMA_FILE));
            SqlScript.run(c, new File(REFERENCE_FILE));
        } finally {
            Db.closeQuietly(c);
        }
        out.println("Initialised schema and reference data in " + url);
        return 0;
    }

    public static int verify(Config config, PrintStream out) throws Exception {
        String problem = localProblem(config.get("db.url"));
        if (problem != null) {
            out.println("REFUSED: " + problem);
            return 1;
        }
        Db db = new Db(config);
        Connection c = db.open();
        try {
            String refused = demoProblem(c);
            if (refused != null) {
                out.println("REFUSED: " + refused);
                return 1;
            }
            out.println("Demo database verified: " + config.get("db.url"));
            long related = 0;
            List<String> tables = listTables(c);
            for (String t : tables) {
                long n = Sql.count(c, "SELECT COUNT(*) FROM " + quote(t));
                out.println(String.format("%-22s %d", t, Long.valueOf(n)));
                if (RELATED_TABLES.contains(shortName(t))) {
                    related += n;
                }
            }
            long customers = Sql.count(c, "SELECT COUNT(*) FROM CUSTOMER");
            long policies = Sql.count(c, "SELECT COUNT(*) FROM POLICY");
            long users = Sql.count(c, "SELECT COUNT(*) FROM APP_USER");
            out.println("Seed targets (targets, not results): customers 100, policies 150, related records 500, users 10");
            out.println("Measured now: customers " + customers + ", policies " + policies + ", related records "
                    + related + ", users " + users);
        } finally {
            Db.closeQuietly(c);
        }
        return 0;
    }

    /**
     * Deletes every row of every table, reloads the reference data and removes the demo credentials file. The
     * stored document files under files.dir are not removed; delete that folder yourself if you want them gone.
     */
    public static int reset(Config config, Reader confirm, PrintStream out) throws Exception {
        String problem = localProblem(config.get("db.url"));
        if (problem != null) {
            out.println("REFUSED: " + problem);
            return 1;
        }
        Db db = new Db(config);
        Connection c = db.open();
        try {
            String refused = demoProblem(c);
            if (refused != null) {
                out.println("REFUSED: " + refused);
                return 1;
            }
            out.println("This deletes every row in the demo database " + config.get("db.url") + " and the demo");
            out.println("credentials file " + config.get("demo.credentialsFile") + ". Type " + RESET_PHRASE + " to continue:");
            String typed = readLine(confirm);
            if (!RESET_PHRASE.equals(typed == null ? null : typed.trim())) {
                out.println("Not confirmed. Nothing was deleted.");
                return 1;
            }
            deleteAll(c, listTables(c));
            SqlScript.run(c, new File(REFERENCE_FILE));
            c.commit();
            File creds = new File(config.get("demo.credentialsFile"));
            if (creds.isFile() && !creds.delete()) {
                out.println("WARNING: could not delete " + creds.getPath());
            }
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
        out.println("Demo database reset; reference data reloaded.");
        return 0;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || !Arrays.asList("init", "verify", "reset").contains(args[0])) {
            System.err.println("Usage: DatabaseTool init|verify|reset [config-file]");
            System.exit(2);
        }
        String path = args.length > 1 ? args[1] : DEFAULT_CONFIG;
        if (!new File(path).isFile()) {
            System.err.println("Config file not found, using built-in defaults: " + path);
        }
        Config config = Config.load(new File(path));
        int rc;
        if ("init".equals(args[0])) {
            rc = init(config, System.out);
        } else if ("verify".equals(args[0])) {
            rc = verify(config, System.out);
        } else {
            rc = reset(config, new java.io.InputStreamReader(System.in, "UTF-8"), System.out);
        }
        System.exit(rc);
    }

    static String withCreate(String url) {
        if (url.indexOf("create=true") >= 0) {
            return url;
        }
        return url + ";create=true";
    }

    static boolean tableExists(Connection c, String table) throws SQLException {
        DatabaseMetaData md = c.getMetaData();
        ResultSet rs = md.getTables(null, null, table, new String[] {"TABLE"});
        try {
            return rs.next();
        } finally {
            rs.close();
        }
    }

    /** Qualified names ("SCHEMA.TABLE") of the user tables, in metadata order. */
    static List<String> listTables(Connection c) throws SQLException {
        List<String> out = new ArrayList<String>();
        DatabaseMetaData md = c.getMetaData();
        ResultSet rs = md.getTables(null, null, "%", new String[] {"TABLE"});
        try {
            while (rs.next()) {
                String schema = rs.getString("TABLE_SCHEM");
                if (schema == null || schema.startsWith("SYS")) {
                    continue;
                }
                out.add(schema + "." + rs.getString("TABLE_NAME"));
            }
        } finally {
            rs.close();
        }
        return out;
    }

    /** Deletes children before parents: a table whose delete hits a foreign key is retried after the others. */
    static void deleteAll(Connection c, List<String> tables) throws SQLException {
        List<String> pending = new ArrayList<String>(tables);
        while (!pending.isEmpty()) {
            List<String> failed = new ArrayList<String>();
            SQLException last = null;
            for (String t : pending) {
                Statement st = c.createStatement();
                try {
                    st.executeUpdate("DELETE FROM " + quote(t));
                } catch (SQLException ex) {
                    if (!"23503".equals(ex.getSQLState())) {
                        throw ex;
                    }
                    failed.add(t);
                    last = ex;
                } finally {
                    st.close();
                }
            }
            if (!pending.isEmpty() && failed.size() == pending.size()) {
                throw new SQLException("Cannot delete " + failed + ": " + last.getMessage(), last.getSQLState(), last);
            }
            pending = failed;
        }
    }

    static String quote(String qualified) {
        int dot = qualified.indexOf('.');
        return "\"" + qualified.substring(0, dot) + "\".\"" + qualified.substring(dot + 1) + "\"";
    }

    static String shortName(String qualified) {
        return qualified.substring(qualified.indexOf('.') + 1);
    }

    private static String readLine(Reader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) != -1 && ch != '\n') {
            if (ch != '\r') {
                sb.append((char) ch);
            }
        }
        if (ch == -1 && sb.length() == 0) {
            return null;
        }
        return sb.toString();
    }
}
