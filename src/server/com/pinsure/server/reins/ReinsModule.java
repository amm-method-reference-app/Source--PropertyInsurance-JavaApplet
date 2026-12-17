package com.pinsure.server.reins;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * Reinsurance actions: treaty maintenance, cession listing, premium cession for one policy and the treaty summary.
 * The cession rules live in {@link ReinsService}.
 *
 * <p>Assumptions where the contract is silent: {@code cessionPct} is a decimal from 0 to 1 with at most 4 decimals;
 * the expiration date must be after the effective date; a treaty number is capital letters, digits and hyphen; the
 * premium summed in {@code premiumCeded} is the sum of PREMIUM cessions of the treaty; {@code count} is the number of
 * cession rows of the treaty; {@code reins/cedePolicy} refuses a policy that is not ACTIVE or BOUND.</p>
 */
public final class ReinsModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("treaties", "REINS_VIEW");
        a.put("treatySave", "REINS_EDIT");
        a.put("cessions", "REINS_VIEW");
        a.put("cedePolicy", "REINS_EDIT");
        a.put("summary", "REINS_VIEW");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final BigDecimal MONEY_MAX = new BigDecimal("999999999999.99");
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal ONE = BigDecimal.ONE;

    public String name() {
        return "reins";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("treaties".equals(action)) {
            return treaties(ctx, p);
        }
        if ("treatySave".equals(action)) {
            return treatySave(ctx, p);
        }
        if ("cessions".equals(action)) {
            return cessions(ctx, p);
        }
        if ("cedePolicy".equals(action)) {
            return cedePolicy(ctx, p);
        }
        if ("summary".equals(action)) {
            return summary(ctx, p);
        }
        throw ApiException.notFound("Operation reins/" + action);
    }

    private Map<String, Object> treaties(Ctx ctx, Params p) throws Exception {
        int limit = p.limit(ctx.env().config());
        p.check();
        return listResponse(ctx.connection(), "SELECT * FROM TREATY ORDER BY TREATY_ID", limit,
                new ArrayList<Object>());
    }

    private Map<String, Object> treatySave(Ctx ctx, Params p) throws Exception {
        String no = p.str("treatyNo", true, 20);
        String name = p.str("treatyName", true, 80);
        String type = p.oneOf("treatyType", true, ReinsService.QUOTA_SHARE, ReinsService.SURPLUS, ReinsService.XOL);
        String reinsurer = p.str("reinsurerName", true, 80);
        java.sql.Date effective = p.date("effectiveDate", true);
        java.sql.Date expiration = p.date("expirationDate", true);
        BigDecimal pct = pct(p);
        BigDecimal retention = p.money("retentionAmt", true, ZERO, MONEY_MAX);
        BigDecimal limit = p.money("treatyLimit", true, ZERO, MONEY_MAX);
        String status = p.str("statusCode", false, 10);
        if (status == null) {
            status = "ACTIVE";
        } else if (!"ACTIVE".equals(status) && !"EXPIRED".equals(status)) {
            p.error("statusCode", "Not an allowed value");
        }
        if (no != null && !no.matches("[A-Z0-9-]+")) {
            p.error("treatyNo", "Use capital letters, digits and hyphen only");
        }
        if (effective != null && expiration != null && !expiration.after(effective)) {
            p.error("expirationDate", "Must be after the effective date");
        }
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> old = Sql.one(c, "SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = ?", no);
        Integer treatyId;
        String detail;
        if (old == null) {
            treatyId = Integer.valueOf(Sql.insert(c, "INSERT INTO TREATY (TREATY_NO, TREATY_NAME, TREATY_TYPE, "
                    + "REINSURER_NAME, EFFECTIVE_DATE, EXPIRATION_DATE, CESSION_PCT, RETENTION_AMT, TREATY_LIMIT, "
                    + "STATUS_CODE) VALUES (?,?,?,?,?,?,?,?,?,?)", no, name, type, reinsurer, effective, expiration,
                    pct, retention, limit, status));
            detail = "new " + type + " treaty " + no + " pct " + pct.toPlainString();
        } else {
            treatyId = (Integer) old.get("treatyId");
            Sql.update(c, "UPDATE TREATY SET TREATY_NAME = ?, TREATY_TYPE = ?, REINSURER_NAME = ?, EFFECTIVE_DATE = ?, "
                    + "EXPIRATION_DATE = ?, CESSION_PCT = ?, RETENTION_AMT = ?, TREATY_LIMIT = ?, STATUS_CODE = ? "
                    + "WHERE TREATY_ID = ?", name, type, reinsurer, effective, expiration, pct, retention, limit,
                    status, treatyId);
            detail = "changed " + type + " treaty " + no + " pct " + pct.toPlainString() + " status " + status;
        }
        ctx.audit("reins/treatySave", "TREATY", treatyId, detail);
        return Sql.one(c, "SELECT * FROM TREATY WHERE TREATY_ID = ?", treatyId);
    }

    /** The cession share as a decimal from 0 to 1 with at most 4 decimals (Params.money allows only 2 decimals). */
    private static BigDecimal pct(Params p) {
        if (!p.has("cessionPct")) {
            p.error("cessionPct", "Required");
            return null;
        }
        BigDecimal d;
        try {
            d = new BigDecimal(p.raw().get("cessionPct").toString().trim());
        } catch (NumberFormatException ex) {
            p.error("cessionPct", "Decimal between 0 and 1 expected");
            return null;
        }
        if (d.stripTrailingZeros().scale() > 4) {
            p.error("cessionPct", "At most 4 decimals");
            return null;
        }
        if (d.signum() < 0 || d.compareTo(ONE) > 0) {
            p.error("cessionPct", "Must be between 0 and 1");
            return null;
        }
        return d.setScale(4, java.math.RoundingMode.HALF_UP);
    }

    private Map<String, Object> cessions(Ctx ctx, Params p) throws Exception {
        Integer treatyId = p.integer("treatyId", false, 1, Integer.MAX_VALUE);
        String type = p.oneOf("cessionType", false, "PREMIUM", "LOSS");
        int limit = p.limit(ctx.env().config());
        p.check();
        StringBuilder sql = new StringBuilder("SELECT C.CESSION_ID, C.TREATY_ID, T.TREATY_NO, C.POLICY_ID, C.CLAIM_ID, "
                + "C.CESSION_TYPE, C.BASIS_AMT, C.CEDED_AMT, C.CREATED_AT FROM CESSION C "
                + "JOIN TREATY T ON T.TREATY_ID = C.TREATY_ID WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        if (treatyId != null) {
            sql.append(" AND C.TREATY_ID = ?");
            args.add(treatyId);
        }
        if (type != null) {
            sql.append(" AND C.CESSION_TYPE = ?");
            args.add(type);
        }
        sql.append(" ORDER BY C.CESSION_ID DESC");
        return listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    private Map<String, Object> cedePolicy(Ctx ctx, Params p) throws Exception {
        Integer policyId = p.integer("policyId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Object status = Sql.scalar(c, "SELECT STATUS_CODE FROM POLICY WHERE POLICY_ID = ?", policyId);
        if (status == null) {
            throw ApiException.notFound("Policy");
        }
        if (!"ACTIVE".equals(status) && !"BOUND".equals(status)) {
            throw ApiException.state("Only an ACTIVE or BOUND policy can be ceded; this policy is " + status + ".");
        }
        List<Map<String, Object>> created = ReinsService.cedePremium(ctx, policyId.intValue());
        BigDecimal total = Money.ZERO;
        for (int i = 0; i < created.size(); i++) {
            total = total.add(Money.nz((BigDecimal) created.get(i).get("cededAmt")));
        }
        ctx.audit("reins/cedePolicy", "POLICY", policyId, created.size() + " premium cessions, "
                + Money.format(total) + " ceded");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("cessions", created);
        return out;
    }

    private Map<String, Object> summary(Ctx ctx, Params p) throws Exception {
        Integer treatyId = p.integer("treatyId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> treaty = Sql.one(c, "SELECT * FROM TREATY WHERE TREATY_ID = ?", treatyId);
        if (treaty == null) {
            throw ApiException.notFound("Treaty");
        }
        Object premium = Sql.scalar(c, "SELECT SUM(CEDED_AMT) FROM CESSION WHERE TREATY_ID = ? "
                + "AND CESSION_TYPE = 'PREMIUM'", treatyId);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("treaty", treaty);
        out.put("premiumCeded", premium == null ? Money.ZERO : Money.round((BigDecimal) premium));
        out.put("lossRecoverable", ReinsService.lossRecoverable(c, treatyId.intValue()));
        out.put("count", Long.valueOf(Sql.count(c, "SELECT COUNT(*) FROM CESSION WHERE TREATY_ID = ?", treatyId)));
        return out;
    }

    private static Map<String, Object> listResponse(Connection c, String sql, int limit, List<Object> args)
            throws Exception {
        List<Map<String, Object>> rows = Sql.listMax(c, sql, limit + 1, args.toArray());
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
}
