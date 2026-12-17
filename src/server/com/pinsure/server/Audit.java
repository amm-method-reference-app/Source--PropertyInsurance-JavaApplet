package com.pinsure.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

/** Writes AUDIT_LOG rows. Callers must never put passwords, tokens or hashes in the detail text. */
public final class Audit {
    public static final String SUCCESS = "SUCCESS";
    public static final String DENIED = "DENIED";
    public static final String FAILURE = "FAILURE";

    private Audit() {
    }

    public static void write(Connection c, Timestamp time, String username, String action, String entityType,
            String entityId, String outcome, String detail, String correlationId) throws SQLException {
        Sql.update(c, "INSERT INTO AUDIT_LOG (EVENT_TIME, USERNAME, ACTION_CODE, ENTITY_TYPE, ENTITY_ID, OUTCOME, "
                + "DETAIL, CORRELATION_ID) VALUES (?,?,?,?,?,?,?,?)",
                time, trunc(username, 30), trunc(action, 60), trunc(entityType, 30), trunc(entityId, 40), outcome,
                trunc(detail, 500), trunc(correlationId, 40));
    }

    public static String trunc(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
