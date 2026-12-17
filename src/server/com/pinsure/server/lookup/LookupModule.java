package com.pinsure.server.lookup;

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
 * Read-only reference lists for the screens: coded values by category, states, agents, payment plans and rating
 * coverages. Every signed-in user may read them; nothing here changes data (maintenance is admin/lookupSave).
 */
public final class LookupModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("list", null);
        a.put("states", null);
        a.put("agents", null);
        a.put("plans", null);
        a.put("coverages", null);
        ACTIONS = Collections.unmodifiableMap(a);
    }

    public String name() {
        return "lookup";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        if ("states".equals(action)) {
            return values(ctx.connection(), "STATE");
        }
        if ("agents".equals(action)) {
            return agents(ctx.connection());
        }
        if ("plans".equals(action)) {
            return plans(ctx.connection());
        }
        if ("coverages".equals(action)) {
            return coverages(ctx.connection());
        }
        throw ApiException.notFound("Operation lookup/" + action);
    }

    private Map<String, Object> list(Ctx ctx, Params p) throws SQLException {
        String category = p.str("category", true, 30);
        p.check();
        return values(ctx.connection(), category);
    }

    /** Active values of one category in display order. An unknown category is an empty list, not an error. */
    private static Map<String, Object> values(Connection c, String category) throws SQLException {
        return wrap(Sql.list(c, "SELECT LOOKUP_CODE, LABEL, SORT_ORDER FROM LOOKUP_VALUE WHERE CATEGORY = ? "
                + "AND ACTIVE_FLAG = 1 ORDER BY SORT_ORDER, LABEL, LOOKUP_CODE", category));
    }

    private static Map<String, Object> agents(Connection c) throws SQLException {
        return wrap(Sql.list(c, "SELECT AGENT_ID, AGENT_CODE, AGENT_NAME, STATE_CODE FROM AGENT "
                + "WHERE STATUS_CODE = 'ACTIVE' ORDER BY AGENT_NAME, AGENT_CODE"));
    }

    private static Map<String, Object> plans(Connection c) throws SQLException {
        return wrap(Sql.list(c, "SELECT PLAN_CODE, PLAN_NAME, INSTALLMENTS, DOWN_PAYMENT_PCT, LATE_FEE_AMT, ACTIVE_FLAG "
                + "FROM PAYMENT_PLAN WHERE ACTIVE_FLAG = 1 ORDER BY INSTALLMENTS, PLAN_CODE"));
    }

    private static Map<String, Object> coverages(Connection c) throws SQLException {
        return wrap(Sql.list(c, "SELECT COVERAGE_CODE, DESCRIPTION, RATE_MULT, MIN_LIMIT, MAX_LIMIT FROM RATE_COVERAGE "
                + "ORDER BY COVERAGE_CODE"));
    }

    /** These lists are small reference data, so they are never cut: truncated is always false. */
    private static Map<String, Object> wrap(List<Map<String, Object>> rows) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", new ArrayList<Map<String, Object>>(rows));
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.FALSE);
        out.put("limit", Integer.valueOf(rows.size()));
        return out;
    }
}
