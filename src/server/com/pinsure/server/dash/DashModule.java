package com.pinsure.server.dash;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Env;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * The home dashboard: counts read from the real tables, a few facts about the server and the latest job runs.
 *
 * <p>Definitions used for the counts: customers are ACTIVE customers; open claims are claims not yet DENIED,
 * SETTLED or CLOSED; pending approvals are PENDING claim reserves, claim payments and refunds; open tasks and unread
 * notifications belong to the signed-in user; an invoice is overdue when it is OPEN or PARTIAL and its due date is
 * before today.
 */
public final class DashModule implements Module {
    private static final int RECENT_JOBS = 10;

    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("get", "DASHBOARD");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    public String name() {
        return "dash";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("get".equals(action)) {
            return get(ctx);
        }
        throw ApiException.notFound("Operation dash/" + action);
    }

    private Map<String, Object> get(Ctx ctx) throws SQLException {
        Connection c = ctx.connection();
        String me = ctx.username();
        Map<String, Object> counts = new LinkedHashMap<String, Object>();
        counts.put("customers", count(c, "SELECT COUNT(*) FROM CUSTOMER WHERE STATUS_CODE = 'ACTIVE'"));
        counts.put("policiesActive", count(c, "SELECT COUNT(*) FROM POLICY WHERE STATUS_CODE = 'ACTIVE'"));
        counts.put("claimsOpen", count(c, "SELECT COUNT(*) FROM CLAIM WHERE STATUS_CODE NOT IN "
                + "('DENIED','SETTLED','CLOSED')"));
        counts.put("pendingReferrals", count(c, "SELECT COUNT(*) FROM UW_REFERRAL WHERE STATUS_CODE = 'PENDING'"));
        long approvals = Sql.count(c, "SELECT COUNT(*) FROM CLAIM_RESERVE WHERE STATUS_CODE = 'PENDING'")
                + Sql.count(c, "SELECT COUNT(*) FROM CLAIM_PAYMENT WHERE STATUS_CODE = 'PENDING'")
                + Sql.count(c, "SELECT COUNT(*) FROM REFUND WHERE STATUS_CODE = 'PENDING'");
        counts.put("pendingApprovals", Long.valueOf(approvals));
        counts.put("openTasks", count(c, "SELECT COUNT(*) FROM TASK WHERE ASSIGNED_TO = ? AND STATUS_CODE = 'OPEN'", me));
        counts.put("unreadNotifications", count(c, "SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = ? "
                + "AND READ_FLAG = 0", me));
        counts.put("overdueInvoices", count(c, "SELECT COUNT(*) FROM INVOICE WHERE STATUS_CODE IN ('OPEN','PARTIAL') "
                + "AND DUE_DATE < ?", ctx.today()));

        Map<String, Object> system = new LinkedHashMap<String, Object>();
        system.put("serverTime", Dates.formatTime(ctx.now()));
        system.put("database", c.getMetaData().getDatabaseProductName());
        system.put("schedulerEnabled", Boolean.valueOf(ctx.env().config().getBool("scheduler.enabled", true)));
        system.put("version", Env.VERSION);

        List<Map<String, Object>> jobs = Sql.listMax(c, "SELECT RUN_ID, JOB_NAME, STARTED_AT, FINISHED_AT, STATUS_CODE, "
                + "ITEMS_READ, ITEMS_OK, ITEMS_FAILED, MESSAGE_TEXT, TRIGGERED_BY FROM JOB_RUN "
                + "ORDER BY STARTED_AT DESC, RUN_ID DESC", RECENT_JOBS);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("counts", counts);
        out.put("system", system);
        out.put("recentJobs", jobs);
        return out;
    }

    private static Long count(Connection c, String sql, Object... args) throws SQLException {
        return Long.valueOf(Sql.count(c, sql, args));
    }
}
