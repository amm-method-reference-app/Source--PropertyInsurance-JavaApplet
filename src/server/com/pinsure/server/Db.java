package com.pinsure.server;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** JDBC connection factory for Apache Derby (network client or embedded, chosen by the URL). */
public final class Db {
    /** A unit of work that runs inside one transaction. */
    public interface Work<T> {
        T run(Connection c) throws Exception;
    }

    private final String url;
    private final String user;
    private final String password;

    public Db(Config config) {
        this(config.get("db.url"), config.get("db.user"), config.get("db.password"));
    }

    public Db(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
        try {
            if (url.startsWith("jdbc:derby://")) {
                Class.forName("org.apache.derby.jdbc.ClientDriver");
            } else {
                Class.forName("org.apache.derby.jdbc.EmbeddedDriver");
            }
        } catch (ClassNotFoundException ex) {
            throw new IllegalStateException("Derby JDBC driver is missing from the class path: " + ex.getMessage());
        }
    }

    public String url() {
        return url;
    }

    /** Opens a connection with auto-commit off and READ COMMITTED isolation. */
    public Connection open() throws SQLException {
        Connection c;
        if (user == null || user.length() == 0) {
            c = DriverManager.getConnection(url);
        } else {
            c = DriverManager.getConnection(url, user, password == null ? "" : password);
        }
        c.setAutoCommit(false);
        c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        return c;
    }

    /** Runs the work in its own connection and transaction: commit on success, rollback on any failure. */
    public <T> T inTx(Work<T> work) throws Exception {
        Connection c = open();
        try {
            T result = work.run(c);
            c.commit();
            return result;
        } catch (Exception ex) {
            rollbackQuietly(c);
            throw ex;
        } finally {
            closeQuietly(c);
        }
    }

    public static void rollbackQuietly(Connection c) {
        if (c != null) {
            try {
                c.rollback();
            } catch (SQLException ignored) {
                // nothing more can be done
            }
        }
    }

    public static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // nothing more can be done
            }
        }
    }

    /** Message that is safe to show: a connection failure without the URL or credentials. */
    public static String describe(SQLException ex) {
        String state = ex.getSQLState();
        if (state != null && state.startsWith("08")) {
            return "The database is not reachable. Check that the Derby network server is running.";
        }
        return "A database error occurred (SQLState " + state + ").";
    }
}
