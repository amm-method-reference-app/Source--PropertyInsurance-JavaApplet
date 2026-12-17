package com.pinsure.server.workflow;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * The signed-in user's own notifications. Rows of other users are never listed or changed: asking for another
 * user's notification id answers "not found", the same as an id that does not exist. Notifications are created by
 * other modules and jobs through {@code Work.notifyUser}.
 */
public final class NotifyModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("list", null);
        a.put("read", null);
        ACTIONS = Collections.unmodifiableMap(a);
    }

    public String name() {
        return "notify";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        if ("read".equals(action)) {
            return read(ctx, p);
        }
        throw ApiException.notFound("Operation notify/" + action);
    }

    private Map<String, Object> list(Ctx ctx, Params p) throws SQLException {
        int limit = p.limit(ctx.env().config());
        boolean unreadOnly = p.bool("unreadOnly");
        p.check();
        StringBuilder sql = new StringBuilder("SELECT NOTIFICATION_ID, USERNAME, SUBJECT_TEXT, BODY_TEXT, SOURCE_REF, "
                + "READ_FLAG, CREATED_AT FROM NOTIFICATION WHERE USERNAME = ?");
        if (unreadOnly) {
            sql.append(" AND READ_FLAG = 0");
        }
        sql.append(" ORDER BY CREATED_AT DESC, NOTIFICATION_ID DESC");
        List<Map<String, Object>> rows = Sql.listMax(ctx.connection(), sql.toString(), limit + 1, ctx.username());
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = new ArrayList<Map<String, Object>>(rows.subList(0, limit));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", rows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("limit", Integer.valueOf(limit));
        return out;
    }

    /** Marks one notification (notificationId) or every unread one (all=true) of the caller as read. */
    private Map<String, Object> read(Ctx ctx, Params p) throws SQLException {
        Integer id = p.integer("notificationId", false, 1, Integer.MAX_VALUE);
        boolean all = p.bool("all");
        if (id == null && !all && p.ok()) {
            p.error("notificationId", "Give notificationId or all=true");
        }
        p.check();
        Connection c = ctx.connection();
        int updated;
        String detail;
        if (id != null) {
            Map<String, Object> row = Sql.one(c, "SELECT NOTIFICATION_ID FROM NOTIFICATION WHERE NOTIFICATION_ID = ? "
                    + "AND USERNAME = ?", id, ctx.username());
            if (row == null) {
                throw ApiException.notFound("Notification");
            }
            updated = Sql.update(c, "UPDATE NOTIFICATION SET READ_FLAG = 1 WHERE NOTIFICATION_ID = ? AND USERNAME = ? "
                    + "AND READ_FLAG = 0", id, ctx.username());
            detail = "notification " + id + " read";
        } else {
            updated = Sql.update(c, "UPDATE NOTIFICATION SET READ_FLAG = 1 WHERE USERNAME = ? AND READ_FLAG = 0",
                    ctx.username());
            detail = updated + " notification(s) read";
        }
        ctx.audit("notify/read", "NOTIFICATION", id, detail);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("updated", Integer.valueOf(updated));
        return out;
    }
}
