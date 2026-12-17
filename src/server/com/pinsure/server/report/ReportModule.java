package com.pinsure.server.report;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.pinsure.common.Csv;
import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * Filtered operational reports on policies, claims, billing, commissions, reinsurance, jobs and the audit log.
 *
 * <p>Each report returns a title, the time it was generated, the filters that were applied, column headers and
 * rows of plain cells (money as a scale-2 string, dates as text). A report with no matching data still returns its
 * headers and {@code rowCount} 0. The CSV action builds the same table and writes it through {@link Csv}, so a cell
 * that starts with a spreadsheet formula character is neutralised.
 *
 * <p>Row-level reports are cut at the configured search limit and say so in {@code truncated}. Summary reports
 * (aging, loss ratio, production, commission) are small by construction and are never cut.
 *
 * <p>Beyond REPORT_RUN, which the dispatcher checks, AUDIT_EXTRACT also needs AUDIT_VIEW and JOB_HISTORY also needs
 * JOB_VIEW, because they expose the audit log and the job log. Reports the caller may not run are left out of the
 * catalog.
 */
public final class ReportModule implements Module {
    private static final String[] POLICY_STATUSES = {"QUOTE", "REFERRED", "DECLINED", "BOUND", "ACTIVE", "CANCELLED",
        "EXPIRED"};
    private static final String[] CLAIM_STATUSES = {"FNOL", "ASSIGNED", "INVESTIGATING", "ASSESSED", "APPROVED",
        "SETTLED", "DENIED", "CLOSED", "REOPENED", "LITIGATION"};
    private static final String OPEN_CLAIM = "STATUS_CODE NOT IN ('DENIED','SETTLED','CLOSED')";
    private static final int MAX_DAYS = 3650;

    private static final Map<String, String> ACTIONS;
    private static final Map<String, Def> DEFS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("catalog", "REPORT_RUN");
        a.put("run", "REPORT_RUN");
        a.put("csv", "REPORT_RUN");
        ACTIONS = Collections.unmodifiableMap(a);

        Map<String, Def> d = new LinkedHashMap<String, Def>();
        add(d, "POLICY_LIST", "Policy list", null, "status", "fromDate", "toDate", "agentId");
        add(d, "POLICY_RENEWALS", "Policies due for renewal", null, "days");
        add(d, "CLAIMS_LIST", "Claims list", null, "status", "fromDate", "toDate", "assignedTo");
        add(d, "CLAIMS_AGING", "Open claims aging", null);
        add(d, "LOSS_RATIO", "Loss ratio by policy type", null);
        add(d, "BILLING_AGING", "Billing aging", null);
        add(d, "COMMISSION_BY_AGENT", "Commission by agent", null, "fromDate", "toDate");
        add(d, "PRODUCTION_BY_AGENT", "Production by agent", null);
        add(d, "BORDEREAUX", "Reinsurance bordereaux", null, "treatyId");
        add(d, "JOB_HISTORY", "Job run history", "JOB_VIEW", "jobName");
        add(d, "AUDIT_EXTRACT", "Audit log extract", "AUDIT_VIEW", "fromDate", "toDate");
        DEFS = Collections.unmodifiableMap(d);
    }

    private static void add(Map<String, Def> map, String code, String title, String extraPermission, String... filters) {
        map.put(code, new Def(code, title, extraPermission, Arrays.asList(filters)));
    }

    /** One catalog entry. */
    private static final class Def {
        final String code;
        final String title;
        final String extraPermission;
        final List<String> filters;

        Def(String code, String title, String extraPermission, List<String> filters) {
            this.code = code;
            this.title = title;
            this.extraPermission = extraPermission;
            this.filters = filters;
        }
    }

    /** The validated filter values of one request. */
    private static final class Filters {
        String status;
        java.sql.Date from;
        java.sql.Date to;
        Integer agentId;
        Integer days;
        String assignedTo;
        Integer treatyId;
        String jobName;
    }

    /** A finished report. */
    private static final class Result {
        String code;
        String title;
        Map<String, Object> filters = new LinkedHashMap<String, Object>();
        List<String> headers = new ArrayList<String>();
        List<List<Object>> rows = new ArrayList<List<Object>>();
        boolean truncated;
    }

    public String name() {
        return "report";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("catalog".equals(action)) {
            return catalog(ctx);
        }
        if ("run".equals(action)) {
            return run(ctx, p);
        }
        if ("csv".equals(action)) {
            return csv(ctx, p);
        }
        throw ApiException.notFound("Operation report/" + action);
    }

    // ------------------------------------------------------------------ actions

    private Map<String, Object> catalog(Ctx ctx) {
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        for (Def d : DEFS.values()) {
            if (d.extraPermission != null && !ctx.hasPermission(d.extraPermission)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("code", d.code);
            row.put("title", d.title);
            row.put("filters", new ArrayList<Object>(d.filters));
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", rows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.FALSE);
        out.put("limit", Integer.valueOf(rows.size()));
        return out;
    }

    private Map<String, Object> run(Ctx ctx, Params p) throws Exception {
        Result r = execute(ctx, p, "run");
        if ("AUDIT_EXTRACT".equals(r.code)) {
            ctx.audit("report/run", "REPORT", r.code, "rows=" + r.rows.size());
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("title", r.title);
        out.put("generatedAt", Dates.formatTime(ctx.now()));
        out.put("filters", r.filters);
        out.put("headers", new ArrayList<Object>(r.headers));
        out.put("rows", r.rows);
        out.put("rowCount", Integer.valueOf(r.rows.size()));
        out.put("truncated", Boolean.valueOf(r.truncated));
        return out;
    }

    private Map<String, Object> csv(Ctx ctx, Params p) throws Exception {
        Result r = execute(ctx, p, "csv");
        ctx.audit("report/csv", "REPORT", r.code, "rows=" + r.rows.size() + (r.truncated ? " (truncated)" : ""));
        ctx.failPoint("report.csv");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("fileName", r.code + "-" + Dates.format(ctx.today()).replace("-", "") + ".csv");
        out.put("csv", Csv.table(r.headers, r.rows));
        out.put("generatedAt", Dates.formatTime(ctx.now()));
        out.put("rowCount", Integer.valueOf(r.rows.size()));
        out.put("truncated", Boolean.valueOf(r.truncated));
        return out;
    }

    // ------------------------------------------------------------------ validation and dispatch

    private Result execute(Ctx ctx, Params p, String action) throws Exception {
        String code = p.str("code", true, 40);
        Def def = null;
        if (code != null) {
            def = DEFS.get(code);
            if (def == null) {
                p.error("code", "Not an allowed value");
            }
        }
        int limit = p.limit(ctx.env().config());
        Filters f = new Filters();
        if (def != null) {
            if (def.filters.contains("status")) {
                f.status = p.oneOf("status", false, "CLAIMS_LIST".equals(code) ? CLAIM_STATUSES : POLICY_STATUSES);
            }
            if (def.filters.contains("fromDate")) {
                f.from = p.date("fromDate", false);
            }
            if (def.filters.contains("toDate")) {
                f.to = p.date("toDate", false);
            }
            if (f.from != null && f.to != null && f.to.before(f.from)) {
                p.error("toDate", "Must not be before fromDate");
            }
            if (def.filters.contains("agentId")) {
                f.agentId = p.integer("agentId", false, 1, Integer.MAX_VALUE);
            }
            if (def.filters.contains("days")) {
                f.days = p.integer("days", false, 1, MAX_DAYS);
            }
            if (def.filters.contains("assignedTo")) {
                f.assignedTo = p.str("assignedTo", false, 30);
            }
            if (def.filters.contains("treatyId")) {
                f.treatyId = p.integer("treatyId", false, 1, Integer.MAX_VALUE);
            }
            if (def.filters.contains("jobName")) {
                f.jobName = p.str("jobName", false, 40);
            }
        }
        p.check();
        if (def.extraPermission != null && !ctx.hasPermission(def.extraPermission)) {
            throw refuse(ctx, action, code, "report " + code + " needs " + def.extraPermission);
        }
        Connection c = ctx.connection();
        if (f.treatyId != null
                && Sql.count(c, "SELECT COUNT(*) FROM TREATY WHERE TREATY_ID = ?", f.treatyId) == 0) {
            p.error("treatyId", "No such treaty");
            p.check();
        }
        if (f.days == null && "POLICY_RENEWALS".equals(code)) {
            f.days = Integer.valueOf(ctx.settingInt("RENEWAL_LEAD_DAYS", 60));
        }

        Result r = new Result();
        r.code = code;
        r.title = def.title;
        echo(r, f);
        if ("POLICY_LIST".equals(code)) {
            policyList(c, r, f, limit);
        } else if ("POLICY_RENEWALS".equals(code)) {
            policyRenewals(ctx, r, f, limit);
        } else if ("CLAIMS_LIST".equals(code)) {
            claimsList(c, r, f, limit);
        } else if ("CLAIMS_AGING".equals(code)) {
            claimsAging(ctx, r);
        } else if ("LOSS_RATIO".equals(code)) {
            lossRatio(c, r);
        } else if ("BILLING_AGING".equals(code)) {
            billingAging(ctx, r);
        } else if ("COMMISSION_BY_AGENT".equals(code)) {
            commissionByAgent(c, r, f, limit);
        } else if ("PRODUCTION_BY_AGENT".equals(code)) {
            productionByAgent(c, r, limit);
        } else if ("BORDEREAUX".equals(code)) {
            bordereaux(c, r, f, limit);
        } else if ("JOB_HISTORY".equals(code)) {
            jobHistory(c, r, f, limit);
        } else {
            auditExtract(c, r, f, limit);
        }
        return r;
    }

    /** The filters that were applied, as text, for the response. */
    private static void echo(Result r, Filters f) {
        put(r.filters, "status", f.status);
        put(r.filters, "fromDate", f.from == null ? null : Dates.format(f.from));
        put(r.filters, "toDate", f.to == null ? null : Dates.format(f.to));
        put(r.filters, "agentId", f.agentId == null ? null : f.agentId.toString());
        put(r.filters, "days", f.days == null ? null : f.days.toString());
        put(r.filters, "assignedTo", f.assignedTo);
        put(r.filters, "treatyId", f.treatyId == null ? null : f.treatyId.toString());
        put(r.filters, "jobName", f.jobName);
    }

    private static void put(Map<String, Object> map, String key, String value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    // ------------------------------------------------------------------ the reports

    private static void policyList(Connection c, Result r, Filters f, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT P.POLICY_NO, C.LAST_NAME || ', ' || C.FIRST_NAME AS CUSTOMER_NAME, "
                + "P.POLICY_TYPE, P.STATUS_CODE, P.EFFECTIVE_DATE, P.EXPIRATION_DATE, A.AGENT_CODE, P.TOTAL_PREMIUM "
                + "FROM POLICY P JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID "
                + "JOIN AGENT A ON A.AGENT_ID = P.AGENT_ID WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (f.status != null) {
            sql.append(" AND P.STATUS_CODE = ?");
            args.add(f.status);
        }
        if (f.from != null) {
            sql.append(" AND P.EFFECTIVE_DATE >= ?");
            args.add(f.from);
        }
        if (f.to != null) {
            sql.append(" AND P.EFFECTIVE_DATE <= ?");
            args.add(f.to);
        }
        if (f.agentId != null) {
            sql.append(" AND P.AGENT_ID = ?");
            args.add(f.agentId);
        }
        sql.append(" ORDER BY P.POLICY_NO");
        headers(r, "Policy no", "Customer", "Type", "Status", "Effective", "Expires", "Agent", "Total premium");
        listRows(c, r, sql.toString(), args, limit, "policyNo", "customerName", "policyType", "statusCode",
                "effectiveDate", "expirationDate", "agentCode", "totalPremium");
    }

    private static void policyRenewals(Ctx ctx, Result r, Filters f, int limit) throws SQLException {
        java.sql.Date today = ctx.today();
        java.sql.Date last = Dates.addDays(today, f.days.intValue());
        String sql = "SELECT P.POLICY_NO, C.LAST_NAME || ', ' || C.FIRST_NAME AS CUSTOMER_NAME, P.POLICY_TYPE, "
                + "P.EXPIRATION_DATE, P.RENEWAL_STATUS, A.AGENT_CODE, P.TOTAL_PREMIUM "
                + "FROM POLICY P JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID "
                + "JOIN AGENT A ON A.AGENT_ID = P.AGENT_ID "
                + "WHERE P.STATUS_CODE = 'ACTIVE' AND P.EXPIRATION_DATE >= ? AND P.EXPIRATION_DATE <= ? "
                + "ORDER BY P.EXPIRATION_DATE, P.POLICY_NO";
        List<Map<String, Object>> rows = Sql.listMax(ctx.connection(), sql, limit + 1, today, last);
        r.truncated = rows.size() > limit;
        if (r.truncated) {
            rows = rows.subList(0, limit);
        }
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> m = rows.get(i);
            m.put("daysLeft", Integer.valueOf(Dates.daysBetween(today, (java.sql.Date) m.get("expirationDate"))));
        }
        headers(r, "Policy no", "Customer", "Type", "Expires", "Days left", "Renewal status", "Agent", "Total premium");
        addRows(r, rows, "policyNo", "customerName", "policyType", "expirationDate", "daysLeft", "renewalStatus",
                "agentCode", "totalPremium");
    }

    /** The date filters of the claims list apply to the loss date. */
    private static void claimsList(Connection c, Result r, Filters f, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT CL.CLAIM_NO, P.POLICY_NO, CL.LOSS_DATE, CL.REPORTED_DATE, "
                + "CL.LOSS_TYPE, CL.STATUS_CODE, CL.ASSIGNED_TO, CL.LOSS_ESTIMATE, CL.TOTAL_RESERVE, CL.TOTAL_PAID "
                + "FROM CLAIM CL JOIN POLICY P ON P.POLICY_ID = CL.POLICY_ID WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (f.status != null) {
            sql.append(" AND CL.STATUS_CODE = ?");
            args.add(f.status);
        }
        if (f.from != null) {
            sql.append(" AND CL.LOSS_DATE >= ?");
            args.add(f.from);
        }
        if (f.to != null) {
            sql.append(" AND CL.LOSS_DATE <= ?");
            args.add(f.to);
        }
        if (f.assignedTo != null) {
            sql.append(" AND CL.ASSIGNED_TO = ?");
            args.add(f.assignedTo);
        }
        sql.append(" ORDER BY CL.CLAIM_NO");
        headers(r, "Claim no", "Policy no", "Loss date", "Reported", "Loss type", "Status", "Assigned to",
                "Loss estimate", "Reserve", "Paid");
        listRows(c, r, sql.toString(), args, limit, "claimNo", "policyNo", "lossDate", "reportedDate", "lossType",
                "statusCode", "assignedTo", "lossEstimate", "totalReserve", "totalPaid");
    }

    /** Open claims in age buckets by days since the claim was reported (90+ means more than 90 days). */
    private static void claimsAging(Ctx ctx, Result r) throws SQLException {
        headers(r, "Age in days", "Claims", "Reserve", "Paid", "Outstanding reserve");
        Object[][] buckets = {{"0-30", null, Integer.valueOf(30)}, {"31-60", Integer.valueOf(31), Integer.valueOf(60)},
            {"61-90", Integer.valueOf(61), Integer.valueOf(90)}, {"90+", Integer.valueOf(91), null}};
        long total = 0;
        List<List<Object>> rows = new ArrayList<List<Object>>();
        for (int i = 0; i < buckets.length; i++) {
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS CLAIM_COUNT, SUM(TOTAL_RESERVE) AS RESERVE_AMT, "
                    + "SUM(TOTAL_PAID) AS PAID_AMT, SUM(CASE WHEN TOTAL_RESERVE > TOTAL_PAID "
                    + "THEN TOTAL_RESERVE - TOTAL_PAID ELSE 0 END) AS OUTSTANDING_AMT FROM CLAIM WHERE " + OPEN_CLAIM);
            List<Object> args = new ArrayList<Object>();
            range(sql, args, "REPORTED_DATE", ctx.today(), (Integer) buckets[i][1], (Integer) buckets[i][2]);
            Map<String, Object> m = Sql.one(ctx.connection(), sql.toString(), args.toArray());
            long n = ((Number) m.get("claimCount")).longValue();
            total += n;
            List<Object> row = new ArrayList<Object>();
            row.add(buckets[i][0]);
            row.add(Long.valueOf(n));
            row.add(money(m.get("reserveAmt")));
            row.add(money(m.get("paidAmt")));
            row.add(money(m.get("outstandingAmt")));
            rows.add(row);
        }
        if (total > 0) {
            addCells(r, rows);
        }
    }

    /**
     * By policy type: premium proxy is the total premium of every policy that is not a quote; incurred is paid plus
     * outstanding reserve (reserve less paid, never below zero, per claim) on claims of those policies.
     */
    private static void lossRatio(Connection c, Result r) throws SQLException {
        headers(r, "Policy type", "Policies", "Earned premium", "Claims", "Paid", "Outstanding reserve", "Incurred",
                "Loss ratio %");
        List<Map<String, Object>> prem = Sql.list(c, "SELECT POLICY_TYPE, COUNT(*) AS POLICY_COUNT, "
                + "SUM(TOTAL_PREMIUM) AS PREMIUM_AMT FROM POLICY WHERE STATUS_CODE <> 'QUOTE' GROUP BY POLICY_TYPE");
        List<Map<String, Object>> loss = Sql.list(c, "SELECT P.POLICY_TYPE, COUNT(*) AS CLAIM_COUNT, "
                + "SUM(C.TOTAL_PAID) AS PAID_AMT, SUM(CASE WHEN C.TOTAL_RESERVE > C.TOTAL_PAID "
                + "THEN C.TOTAL_RESERVE - C.TOTAL_PAID ELSE 0 END) AS OUTSTANDING_AMT "
                + "FROM CLAIM C JOIN POLICY P ON P.POLICY_ID = C.POLICY_ID WHERE P.STATUS_CODE <> 'QUOTE' "
                + "GROUP BY P.POLICY_TYPE");
        Map<String, Map<String, Object>> byType = new TreeMap<String, Map<String, Object>>();
        for (int i = 0; i < prem.size(); i++) {
            byType.put((String) prem.get(i).get("policyType"), prem.get(i));
        }
        Map<String, Map<String, Object>> lossByType = new TreeMap<String, Map<String, Object>>();
        for (int i = 0; i < loss.size(); i++) {
            String type = (String) loss.get(i).get("policyType");
            lossByType.put(type, loss.get(i));
            if (!byType.containsKey(type)) {
                byType.put(type, new LinkedHashMap<String, Object>());
            }
        }
        List<List<Object>> rows = new ArrayList<List<Object>>();
        for (Map.Entry<String, Map<String, Object>> e : byType.entrySet()) {
            Map<String, Object> pm = e.getValue();
            Map<String, Object> lm = lossByType.get(e.getKey());
            BigDecimal premium = money(pm.get("premiumAmt"));
            BigDecimal paid = lm == null ? Money.ZERO : money(lm.get("paidAmt"));
            BigDecimal outstanding = lm == null ? Money.ZERO : money(lm.get("outstandingAmt"));
            BigDecimal incurred = Money.round(paid.add(outstanding));
            List<Object> row = new ArrayList<Object>();
            row.add(e.getKey());
            row.add(Long.valueOf(pm.get("policyCount") == null ? 0L : ((Number) pm.get("policyCount")).longValue()));
            row.add(premium);
            row.add(Long.valueOf(lm == null ? 0L : ((Number) lm.get("claimCount")).longValue()));
            row.add(paid);
            row.add(outstanding);
            row.add(incurred);
            if (premium.signum() > 0) {
                row.add(incurred.multiply(new BigDecimal("100")).divide(premium, 2, RoundingMode.HALF_UP));
            } else {
                row.add("");
            }
            rows.add(row);
        }
        addCells(r, rows);
    }

    /** OPEN and PARTIAL invoices by days past due; owed is amount due plus late fee less amount paid. */
    private static void billingAging(Ctx ctx, Result r) throws SQLException {
        headers(r, "Days past due", "Invoices", "Amount outstanding");
        Object[][] buckets = {{"Current", null, Integer.valueOf(0)}, {"1-30", Integer.valueOf(1), Integer.valueOf(30)},
            {"31-60", Integer.valueOf(31), Integer.valueOf(60)}, {"61-90", Integer.valueOf(61), Integer.valueOf(90)},
            {"90+", Integer.valueOf(91), null}};
        long total = 0;
        List<List<Object>> rows = new ArrayList<List<Object>>();
        for (int i = 0; i < buckets.length; i++) {
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS INVOICE_COUNT, "
                    + "SUM(AMOUNT_DUE + LATE_FEE_AMT - AMOUNT_PAID) AS OWED_AMT FROM INVOICE "
                    + "WHERE STATUS_CODE IN ('OPEN','PARTIAL')");
            List<Object> args = new ArrayList<Object>();
            range(sql, args, "DUE_DATE", ctx.today(), (Integer) buckets[i][1], (Integer) buckets[i][2]);
            Map<String, Object> m = Sql.one(ctx.connection(), sql.toString(), args.toArray());
            long n = ((Number) m.get("invoiceCount")).longValue();
            total += n;
            List<Object> row = new ArrayList<Object>();
            row.add(buckets[i][0]);
            row.add(Long.valueOf(n));
            row.add(money(m.get("owedAmt")));
            rows.add(row);
        }
        if (total > 0) {
            addCells(r, rows);
        }
    }

    private static void commissionByAgent(Connection c, Result r, Filters f, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT A.AGENT_CODE, A.AGENT_NAME, COUNT(*) AS TXN_COUNT, "
                + "SUM(T.BASIS_AMT) AS BASIS_TOTAL, SUM(T.COMMISSION_AMT) AS COMMISSION_TOTAL "
                + "FROM COMMISSION_TXN T JOIN AGENT A ON A.AGENT_ID = T.AGENT_ID WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        timeRange(sql, args, "T.CREATED_AT", f);
        sql.append(" GROUP BY A.AGENT_CODE, A.AGENT_NAME ORDER BY A.AGENT_CODE");
        headers(r, "Agent", "Agent name", "Transactions", "Premium basis", "Commission");
        listRows(c, r, sql.toString(), args, limit, "agentCode", "agentName", "txnCount", "basisTotal",
                "commissionTotal");
    }

    /** Written premium of policies that were bound at some point (not QUOTE, REFERRED or DECLINED). */
    private static void productionByAgent(Connection c, Result r, int limit) throws SQLException {
        String sql = "SELECT A.AGENT_CODE, A.AGENT_NAME, COUNT(*) AS POLICY_COUNT, SUM(P.TOTAL_PREMIUM) AS PREMIUM_TOTAL "
                + "FROM POLICY P JOIN AGENT A ON A.AGENT_ID = P.AGENT_ID "
                + "WHERE P.STATUS_CODE NOT IN ('QUOTE','REFERRED','DECLINED') "
                + "GROUP BY A.AGENT_CODE, A.AGENT_NAME ORDER BY A.AGENT_CODE";
        headers(r, "Agent", "Agent name", "Policies", "Written premium");
        listRows(c, r, sql, new ArrayList<Object>(), limit, "agentCode", "agentName", "policyCount", "premiumTotal");
    }

    /**
     * Cessions by treaty. Loss cessions are cumulative snapshots, so only the latest loss row per treaty and claim
     * is listed (the current position); premium cessions are listed in full.
     */
    private static void bordereaux(Connection c, Result r, Filters f, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT T.TREATY_NO, P.POLICY_NO, CL.CLAIM_NO, S.CESSION_TYPE, "
                + "S.BASIS_AMT, S.CEDED_AMT, S.CREATED_AT FROM CESSION S JOIN TREATY T ON T.TREATY_ID = S.TREATY_ID "
                + "JOIN POLICY P ON P.POLICY_ID = S.POLICY_ID LEFT JOIN CLAIM CL ON CL.CLAIM_ID = S.CLAIM_ID "
                + "WHERE (S.CESSION_TYPE = 'PREMIUM' OR S.CESSION_ID = (SELECT MAX(S2.CESSION_ID) FROM CESSION S2 "
                + "WHERE S2.TREATY_ID = S.TREATY_ID AND S2.CLAIM_ID = S.CLAIM_ID AND S2.CESSION_TYPE = 'LOSS'))");
        List<Object> args = new ArrayList<Object>();
        if (f.treatyId != null) {
            sql.append(" AND S.TREATY_ID = ?");
            args.add(f.treatyId);
        }
        sql.append(" ORDER BY T.TREATY_NO, S.CESSION_ID");
        headers(r, "Treaty", "Policy no", "Claim no", "Type", "Basis", "Ceded", "Booked");
        listRows(c, r, sql.toString(), args, limit, "treatyNo", "policyNo", "claimNo", "cessionType", "basisAmt",
                "cededAmt", "createdAt");
    }

    private static void jobHistory(Connection c, Result r, Filters f, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT RUN_ID, JOB_NAME, STARTED_AT, FINISHED_AT, STATUS_CODE, "
                + "ITEMS_READ, ITEMS_OK, ITEMS_FAILED, TRIGGERED_BY, MESSAGE_TEXT FROM JOB_RUN WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (f.jobName != null) {
            sql.append(" AND JOB_NAME = ?");
            args.add(f.jobName);
        }
        sql.append(" ORDER BY STARTED_AT DESC, RUN_ID DESC");
        headers(r, "Run", "Job", "Started", "Finished", "Status", "Read", "Ok", "Failed", "Triggered by", "Message");
        listRows(c, r, sql.toString(), args, limit, "runId", "jobName", "startedAt", "finishedAt", "statusCode",
                "itemsRead", "itemsOk", "itemsFailed", "triggeredBy", "messageText");
    }

    private static void auditExtract(Connection c, Result r, Filters f, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT EVENT_TIME, USERNAME, ACTION_CODE, ENTITY_TYPE, ENTITY_ID, "
                + "OUTCOME, DETAIL, CORRELATION_ID FROM AUDIT_LOG WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        timeRange(sql, args, "EVENT_TIME", f);
        sql.append(" ORDER BY EVENT_TIME DESC, AUDIT_ID DESC");
        headers(r, "Time", "User", "Action", "Entity type", "Entity", "Outcome", "Detail", "Correlation");
        listRows(c, r, sql.toString(), args, limit, "eventTime", "username", "actionCode", "entityType", "entityId",
                "outcome", "detail", "correlationId");
    }

    // ------------------------------------------------------------------ helpers

    private static void headers(Result r, String... names) {
        r.headers.addAll(Arrays.asList(names));
    }

    /** Runs the query for at most {@code limit} rows and says whether more were available. */
    private static void listRows(Connection c, Result r, String sql, List<Object> args, int limit, String... keys)
            throws SQLException {
        List<Map<String, Object>> rows = Sql.listMax(c, sql, limit + 1, args.toArray());
        r.truncated = rows.size() > limit;
        if (r.truncated) {
            rows = rows.subList(0, limit);
        }
        addRows(r, rows, keys);
    }

    private static void addRows(Result r, List<Map<String, Object>> rows, String... keys) {
        for (int i = 0; i < rows.size(); i++) {
            List<Object> cells = new ArrayList<Object>();
            for (int k = 0; k < keys.length; k++) {
                cells.add(cell(rows.get(i).get(keys[k])));
            }
            r.rows.add(cells);
        }
    }

    private static void addCells(Result r, List<List<Object>> rows) {
        for (int i = 0; i < rows.size(); i++) {
            List<Object> cells = new ArrayList<Object>();
            for (int k = 0; k < rows.get(i).size(); k++) {
                cells.add(cell(rows.get(i).get(k)));
            }
            r.rows.add(cells);
        }
    }

    /** Report cells are text or whole numbers: money is scale 2, dates are yyyy-MM-dd, times yyyy-MM-dd HH:mm:ss. */
    private static Object cell(Object v) {
        if (v == null) {
            return "";
        }
        if (v instanceof BigDecimal) {
            return Money.format((BigDecimal) v);
        }
        if (v instanceof java.sql.Date) {
            return Dates.format((java.sql.Date) v);
        }
        if (v instanceof java.util.Date) {
            return Dates.formatTime((java.util.Date) v);
        }
        if (v instanceof Number) {
            return Long.valueOf(((Number) v).longValue());
        }
        return v.toString();
    }

    private static BigDecimal money(Object v) {
        if (v == null) {
            return Money.ZERO;
        }
        if (v instanceof BigDecimal) {
            return Money.round((BigDecimal) v);
        }
        return Money.round(new BigDecimal(v.toString()));
    }

    /**
     * Restricts {@code column} (a date) to an age bucket: at least {@code minDays} and at most {@code maxDays} days
     * before today. A null bound is open.
     */
    private static void range(StringBuilder sql, List<Object> args, String column, java.sql.Date today, Integer minDays,
            Integer maxDays) {
        if (minDays != null) {
            sql.append(" AND ").append(column).append(" <= ?");
            args.add(Dates.addDays(today, -minDays.intValue()));
        }
        if (maxDays != null) {
            sql.append(" AND ").append(column).append(" >= ?");
            args.add(Dates.addDays(today, -maxDays.intValue()));
        }
    }

    /** Restricts a TIMESTAMP column to the whole days fromDate..toDate (both inclusive). */
    private static void timeRange(StringBuilder sql, List<Object> args, String column, Filters f) {
        if (f.from != null) {
            sql.append(" AND ").append(column).append(" >= ?");
            args.add(Dates.timestamp(f.from));
        }
        if (f.to != null) {
            sql.append(" AND ").append(column).append(" < ?");
            args.add(Dates.timestamp(Dates.addDays(f.to, 1)));
        }
    }

    /** Writes a DENIED audit row in its own transaction (the caller's is rolled back) and returns the exception. */
    private static ApiException refuse(final Ctx ctx, final String action, final String code, final String detail)
            throws Exception {
        ctx.env().db().inTx(new Db.Work<Object>() {
            public Object run(Connection c) throws Exception {
                Audit.write(c, ctx.now(), ctx.username(), "report/" + action, "REPORT", code, Audit.DENIED, detail,
                        ctx.correlationId());
                return null;
            }
        });
        return ApiException.denied("You are not allowed to run this report.");
    }
}
