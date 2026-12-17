package com.pinsure.server;

import java.sql.SQLException;
import java.util.Map;

/** Shared workflow helpers: tasks, notifications and role lookups used by several modules and jobs. */
public final class Work {
    private Work() {
    }

    /** Creates an OPEN task or diary entry and returns its id. */
    public static int createTask(Ctx ctx, String kind, String title, String description, String entityType,
            Integer entityId, String assignedTo, java.sql.Date dueDate, String priority) throws SQLException {
        return Sql.insert(ctx.connection(), "INSERT INTO TASK (TASK_KIND, TITLE, DESCRIPTION, ENTITY_TYPE, ENTITY_ID, "
                + "ASSIGNED_TO, DUE_DATE, PRIORITY, STATUS_CODE, CREATED_BY, CREATED_AT) VALUES (?,?,?,?,?,?,?,?,'OPEN',?,?)",
                kind, Audit.trunc(title, 100), Audit.trunc(description, 300), entityType, entityId, assignedTo,
                dueDate, priority, ctx.username(), ctx.now());
    }

    public static void notifyUser(Ctx ctx, String username, String subject, String body, String sourceRef)
            throws SQLException {
        Sql.update(ctx.connection(), "INSERT INTO NOTIFICATION (USERNAME, SUBJECT_TEXT, BODY_TEXT, SOURCE_REF, READ_FLAG, "
                + "CREATED_AT) VALUES (?,?,?,?,0,?)", username, Audit.trunc(subject, 120), Audit.trunc(body, 500),
                Audit.trunc(sourceRef, 40), ctx.now());
    }

    /** The first ACTIVE user (by username) holding the role, or null. */
    public static String firstUserWithRole(Ctx ctx, String roleCode) throws SQLException {
        Map<String, Object> row = Sql.one(ctx.connection(), "SELECT U.USERNAME FROM APP_USER U JOIN USER_ROLE R "
                + "ON R.USER_ID = U.USER_ID WHERE R.ROLE_CODE = ? AND U.STATUS_CODE = 'ACTIVE' ORDER BY U.USERNAME",
                roleCode);
        return row == null ? null : (String) row.get("username");
    }

    public static boolean userHasRole(Ctx ctx, String username, String roleCode) throws SQLException {
        return Sql.count(ctx.connection(), "SELECT COUNT(*) FROM APP_USER U JOIN USER_ROLE R ON R.USER_ID = U.USER_ID "
                + "WHERE U.USERNAME = ? AND U.STATUS_CODE = 'ACTIVE' AND R.ROLE_CODE = ?", username, roleCode) > 0;
    }
}
