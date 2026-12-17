package com.pinsure.server.workflow;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;
import com.pinsure.server.Work;

/**
 * Tasks and diary entries (table TASK, status OPEN, DONE or CANCELLED).
 *
 * <p>Rules enforced here, on the server: a task can only be given to an existing ACTIVE user; the list of all
 * users' tasks needs ADMIN_USERS or CLAIM_ASSIGN; only the assignee, the creator or an ADMIN_USERS holder may
 * complete or cancel a task; only an OPEN task can change status. A refused attempt by the wrong user is also
 * written to the audit log as DENIED (in its own transaction, because the request is rolled back).
 */
public final class TaskModule implements Module {
    private static final String COLUMNS = "TASK_ID, TASK_KIND, TITLE, DESCRIPTION, ENTITY_TYPE, ENTITY_ID, ASSIGNED_TO, "
            + "DUE_DATE, PRIORITY, STATUS_CODE, CREATED_BY, CREATED_AT, COMPLETED_AT";

    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("list", "TASK_USE");
        a.put("create", "TASK_USE");
        a.put("complete", "TASK_USE");
        a.put("cancel", "TASK_USE");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    public String name() {
        return "task";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        if ("create".equals(action)) {
            return create(ctx, p);
        }
        if ("complete".equals(action)) {
            return change(ctx, p, "complete", "DONE");
        }
        if ("cancel".equals(action)) {
            return change(ctx, p, "cancel", "CANCELLED");
        }
        throw ApiException.notFound("Operation task/" + action);
    }

    private Map<String, Object> list(Ctx ctx, Params p) throws Exception {
        String scope = p.oneOf("scope", false, "MINE", "ALL");
        String status = p.oneOf("status", false, "OPEN", "DONE", "CANCELLED");
        String kind = p.oneOf("kind", false, "TASK", "DIARY");
        int limit = p.limit(ctx.env().config());
        p.check();
        boolean all = "ALL".equals(scope);
        if (all && !(ctx.hasPermission("ADMIN_USERS") || ctx.hasPermission("CLAIM_ASSIGN"))) {
            throw refuse(ctx, "task/list", null, "scope ALL needs ADMIN_USERS or CLAIM_ASSIGN",
                    "You are not allowed to list the tasks of all users.");
        }
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM TASK WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (!all) {
            sql.append(" AND ASSIGNED_TO = ?");
            args.add(ctx.username());
        }
        if (status != null) {
            sql.append(" AND STATUS_CODE = ?");
            args.add(status);
        }
        if (kind != null) {
            sql.append(" AND TASK_KIND = ?");
            args.add(kind);
        }
        sql.append(" ORDER BY DUE_DATE, TASK_ID");
        List<Map<String, Object>> rows = Sql.listMax(ctx.connection(), sql.toString(), limit + 1, args.toArray());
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

    private Map<String, Object> create(Ctx ctx, Params p) throws Exception {
        String kind = p.oneOf("taskKind", true, "TASK", "DIARY");
        String title = p.str("title", true, 100);
        String assignedTo = p.str("assignedTo", true, 30);
        java.sql.Date due = p.date("dueDate", true);
        String priority = p.oneOf("priority", true, "LOW", "NORMAL", "HIGH");
        String description = p.str("description", false, 300);
        String entityType = p.str("entityType", false, 10);
        Integer entityId = p.integer("entityId", false, 1, Integer.MAX_VALUE);
        if (entityType != null && entityId == null && !p.has("entityId")) {
            p.error("entityId", "Required when a record type is given");
        }
        if (entityId != null && entityType == null) {
            p.error("entityType", "Required when a record id is given");
        }
        p.check();
        Connection c = ctx.connection();
        if (Sql.count(c, "SELECT COUNT(*) FROM APP_USER WHERE USERNAME = ? AND STATUS_CODE = 'ACTIVE'", assignedTo) == 0) {
            p.error("assignedTo", "No active user with this name");
            p.check();
        }
        int id = Work.createTask(ctx, kind, title, description, entityType, entityId, assignedTo, due, priority);
        ctx.failPoint("task.create");
        ctx.audit("task/create", "TASK", Integer.valueOf(id), kind + " for " + assignedTo + " due " + due + " priority "
                + priority);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("task", load(c, id));
        return out;
    }

    /** Shared by complete and cancel: same people may do it and only OPEN tasks change. */
    private Map<String, Object> change(Ctx ctx, Params p, String verb, String newStatus) throws Exception {
        Integer id = p.integer("taskId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> task = load(c, id.intValue());
        if (task == null) {
            throw ApiException.notFound("Task");
        }
        boolean mine = ctx.username().equals(task.get("assignedTo")) || ctx.username().equals(task.get("createdBy"));
        if (!mine && !ctx.hasPermission("ADMIN_USERS")) {
            throw refuse(ctx, "task/" + verb, id, "not the assignee or creator",
                    "Only the assignee, the creator or an administrator may change this task.");
        }
        if (!"OPEN".equals(task.get("statusCode"))) {
            throw ApiException.state("Only an open task can be changed; this task is " + task.get("statusCode") + ".");
        }
        int n;
        if ("DONE".equals(newStatus)) {
            n = Sql.update(c, "UPDATE TASK SET STATUS_CODE = 'DONE', COMPLETED_AT = ? WHERE TASK_ID = ? "
                    + "AND STATUS_CODE = 'OPEN'", ctx.now(), id);
        } else {
            n = Sql.update(c, "UPDATE TASK SET STATUS_CODE = 'CANCELLED', COMPLETED_AT = ? WHERE TASK_ID = ? "
                    + "AND STATUS_CODE = 'OPEN'", ctx.now(), id);
        }
        if (n == 0) {
            throw ApiException.state("The task was changed by someone else.");
        }
        ctx.audit("task/" + verb, "TASK", id, "task now " + newStatus);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("task", load(c, id.intValue()));
        return out;
    }

    private static Map<String, Object> load(Connection c, int id) throws SQLException {
        return Sql.one(c, "SELECT " + COLUMNS + " FROM TASK WHERE TASK_ID = ?", Integer.valueOf(id));
    }

    /**
     * Records a DENIED audit row in its own transaction (the request transaction is rolled back after the exception)
     * and returns the exception to throw.
     */
    private static ApiException refuse(final Ctx ctx, final String action, final Object entityId, final String detail,
            String message) throws Exception {
        ctx.env().db().inTx(new Db.Work<Object>() {
            public Object run(Connection c) throws Exception {
                Audit.write(c, ctx.now(), ctx.username(), action, "TASK", entityId == null ? null : entityId.toString(),
                        Audit.DENIED, detail, ctx.correlationId());
                return null;
            }
        });
        return ApiException.denied(message);
    }
}
