package com.pinsure.server.reins;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Ledger;
import com.pinsure.server.Sql;

/**
 * Reinsurance cessions (docs/api-contract.md section 5, "Cession rules").
 *
 * <p>Premium cessions are written once per treaty and policy. Loss cessions are cumulative snapshots: every approved
 * claim payment or void writes one LOSS row per treaty and claim whose BASIS_AMT is the cumulative net paid and whose
 * CEDED_AMT is the cumulative amount ceded; the row with the highest CESSION_ID is the current one.</p>
 *
 * <p>Total insured value (TIV) is the sum of the DWELL, OTHSTR, PERSPROP and LOSSUSE coverage limits, the same
 * definition the rating engine uses (liability and medical payments are not property values).</p>
 *
 * <p>Nothing here commits: the callers (policy bind, claim payment, the reins module) own the transaction.</p>
 */
public final class ReinsService {
    public static final String QUOTA_SHARE = "QUOTA_SHARE";
    public static final String SURPLUS = "SURPLUS";
    public static final String XOL = "XOL";

    private static final String TREATY_COLUMNS = "TREATY_ID, TREATY_NO, TREATY_NAME, TREATY_TYPE, REINSURER_NAME, "
            + "EFFECTIVE_DATE, EXPIRATION_DATE, CESSION_PCT, RETENTION_AMT, TREATY_LIMIT, STATUS_CODE";

    private ReinsService() {
    }

    // ------------------------------------------------------------------ premium

    /** Premium cessions for every ACTIVE treaty that covers the policy dates, once per treaty and policy. */
    public static void cedePolicyPremium(Ctx ctx, int policyId) throws Exception {
        cedePremium(ctx, policyId);
    }

    /**
     * Same as {@link #cedePolicyPremium} but returns the cession rows it created (empty when every covering treaty
     * already had one). Used by the reins/cedePolicy action.
     */
    public static List<Map<String, Object>> cedePremium(Ctx ctx, int policyId) throws Exception {
        Connection c = ctx.connection();
        // Take the policy row for this transaction (no value changes) so two cessions of one policy never interleave.
        Sql.update(c, "UPDATE POLICY SET ROW_VERSION = ROW_VERSION WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        Map<String, Object> policy = loadPolicy(c, policyId);
        BigDecimal base = Money.nz((BigDecimal) policy.get("basePremium"));
        BigDecimal tiv = tiv(c, policyId);
        Integer pid = Integer.valueOf(policyId);
        List<Map<String, Object>> created = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> treaties = coveringTreaties(c, (java.sql.Date) policy.get("effectiveDate"),
                (java.sql.Date) policy.get("expirationDate"));
        for (int i = 0; i < treaties.size(); i++) {
            Map<String, Object> treaty = treaties.get(i);
            Integer treatyId = (Integer) treaty.get("treatyId");
            long already = Sql.count(c, "SELECT COUNT(*) FROM CESSION WHERE TREATY_ID = ? AND POLICY_ID = ? "
                    + "AND CESSION_TYPE = 'PREMIUM'", treatyId, pid);
            if (already > 0) {
                continue;
            }
            BigDecimal ceded = premiumCession(treaty, base, tiv);
            int cessionId = Sql.insert(c, "INSERT INTO CESSION (TREATY_ID, POLICY_ID, CLAIM_ID, CESSION_TYPE, "
                    + "BASIS_AMT, CEDED_AMT, CREATED_AT) VALUES (?,?,NULL,'PREMIUM',?,?,?)", treatyId, pid, base,
                    ceded, ctx.now());
            if (ceded.signum() > 0) {
                Ledger.post(c, ctx.now(), Ledger.CESSION, pid, null, ceded, (String) treaty.get("treatyNo"),
                        ctx.username());
            }
            created.add(Sql.one(c, "SELECT * FROM CESSION WHERE CESSION_ID = ?", Integer.valueOf(cessionId)));
        }
        return created;
    }

    /** Amount of premium ceded to one treaty for a policy (scale 2, HALF_UP, never negative). */
    public static BigDecimal premiumCession(Map<String, Object> treaty, BigDecimal basePremium, BigDecimal tiv) {
        String type = (String) treaty.get("treatyType");
        if (QUOTA_SHARE.equals(type) || XOL.equals(type)) {
            return Money.round(basePremium.multiply(pct(treaty)).max(BigDecimal.ZERO));
        }
        if (SURPLUS.equals(type)) {
            return proportion(basePremium, surplusShare(treaty, tiv), tiv);
        }
        return Money.ZERO;
    }

    // ------------------------------------------------------------------ loss

    /** Writes the cumulative LOSS cession snapshot for each treaty of a claim (see the cession rules in the contract). */
    public static void cedeLoss(Ctx ctx, int claimId) throws Exception {
        Connection c = ctx.connection();
        Integer id = Integer.valueOf(claimId);
        // Serialise concurrent payments on the same claim so each snapshot builds on the previous one.
        Sql.update(c, "UPDATE CLAIM SET ROW_VERSION = ROW_VERSION WHERE CLAIM_ID = ?", id);
        Map<String, Object> claim = Sql.one(c, "SELECT CLAIM_ID, POLICY_ID FROM CLAIM WHERE CLAIM_ID = ?", id);
        if (claim == null) {
            throw ApiException.notFound("Claim");
        }
        Integer policyId = (Integer) claim.get("policyId");
        Map<String, Object> policy = loadPolicy(c, policyId.intValue());
        BigDecimal tiv = tiv(c, policyId.intValue());
        Object sum = Sql.scalar(c, "SELECT SUM(PAYMENT_AMT) FROM CLAIM_PAYMENT WHERE CLAIM_ID = ? "
                + "AND STATUS_CODE = 'APPROVED'", id);
        BigDecimal cumPaid = sum == null ? Money.ZERO : Money.round((BigDecimal) sum);
        List<Map<String, Object>> treaties = coveringTreaties(c, (java.sql.Date) policy.get("effectiveDate"),
                (java.sql.Date) policy.get("expirationDate"));
        for (int i = 0; i < treaties.size(); i++) {
            Map<String, Object> treaty = treaties.get(i);
            Integer treatyId = (Integer) treaty.get("treatyId");
            long previous = Sql.count(c, "SELECT COUNT(*) FROM CESSION WHERE TREATY_ID = ? AND CLAIM_ID = ? "
                    + "AND CESSION_TYPE = 'LOSS'", treatyId, id);
            if (previous == 0 && cumPaid.signum() == 0) {
                continue;
            }
            BigDecimal ceded = lossCession(treaty, cumPaid, tiv);
            Sql.update(c, "INSERT INTO CESSION (TREATY_ID, POLICY_ID, CLAIM_ID, CESSION_TYPE, BASIS_AMT, CEDED_AMT, "
                    + "CREATED_AT) VALUES (?,?,?,'LOSS',?,?,?)", treatyId, policyId, id, cumPaid, ceded, ctx.now());
        }
    }

    /**
     * Cumulative amount ceded to one treaty after the claim has paid {@code cumulativePaid} in total (scale 2,
     * HALF_UP, never negative). QUOTA_SHARE and SURPLUS cede a share of what was paid, XOL cedes the excess over the
     * retention up to the treaty limit.
     */
    public static BigDecimal lossCession(Map<String, Object> treaty, BigDecimal cumulativePaid, BigDecimal tiv) {
        if (cumulativePaid.signum() <= 0) {
            return Money.ZERO;
        }
        String type = (String) treaty.get("treatyType");
        if (QUOTA_SHARE.equals(type)) {
            return Money.round(cumulativePaid.multiply(pct(treaty)));
        }
        if (SURPLUS.equals(type)) {
            return proportion(cumulativePaid, surplusShare(treaty, tiv), tiv);
        }
        if (XOL.equals(type)) {
            BigDecimal excess = cumulativePaid.subtract(Money.nz((BigDecimal) treaty.get("retentionAmt")));
            if (excess.signum() < 0) {
                excess = BigDecimal.ZERO;
            }
            BigDecimal limit = Money.nz((BigDecimal) treaty.get("treatyLimit"));
            if (limit.signum() < 0) {
                limit = BigDecimal.ZERO;
            }
            return Money.round(excess.min(limit));
        }
        return Money.ZERO;
    }

    // ------------------------------------------------------------------ shared helpers

    /** Total insured value of a policy: DWELL + OTHSTR + PERSPROP + LOSSUSE limits (zero when it has none). */
    public static BigDecimal tiv(Connection c, int policyId) throws SQLException {
        Object v = Sql.scalar(c, "SELECT SUM(LIMIT_AMT) FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "AND COVERAGE_CODE IN ('DWELL','OTHSTR','PERSPROP','LOSSUSE')", Integer.valueOf(policyId));
        return v == null ? Money.ZERO : Money.round((BigDecimal) v);
    }

    /** min(treatyLimit, max(0, TIV - retention)): the part of the insured value the surplus treaty takes. */
    public static BigDecimal surplusShare(Map<String, Object> treaty, BigDecimal tiv) {
        BigDecimal excess = tiv.subtract(Money.nz((BigDecimal) treaty.get("retentionAmt")));
        if (excess.signum() < 0) {
            excess = Money.ZERO;
        }
        BigDecimal limit = Money.nz((BigDecimal) treaty.get("treatyLimit"));
        if (limit.signum() < 0) {
            limit = Money.ZERO;
        }
        return Money.round(excess.min(limit));
    }

    /** amount x share / tiv rounded once at the end; a zero insured value gives zero. */
    private static BigDecimal proportion(BigDecimal amount, BigDecimal share, BigDecimal tiv) {
        if (tiv.signum() <= 0 || amount.signum() <= 0 || share.signum() <= 0) {
            return Money.ZERO;
        }
        return amount.multiply(share).divide(tiv, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal pct(Map<String, Object> treaty) {
        BigDecimal p = (BigDecimal) treaty.get("cessionPct");
        return p == null ? BigDecimal.ZERO : p;
    }

    /** ACTIVE treaties whose dates cover both the effective and the expiration date of the policy term. */
    public static List<Map<String, Object>> coveringTreaties(Connection c, java.sql.Date effective,
            java.sql.Date expiration) throws SQLException {
        return Sql.list(c, "SELECT " + TREATY_COLUMNS + " FROM TREATY WHERE STATUS_CODE = 'ACTIVE' "
                + "AND EFFECTIVE_DATE <= ? AND EXPIRATION_DATE >= ? ORDER BY TREATY_ID", effective, expiration);
    }

    /** Ids of ACTIVE or BOUND policies that lack a PREMIUM cession for at least one covering ACTIVE treaty. */
    public static List<Object> policiesNeedingCession(Connection c) throws SQLException {
        List<Map<String, Object>> rows = Sql.list(c, "SELECT P.POLICY_ID FROM POLICY P "
                + "WHERE P.STATUS_CODE IN ('ACTIVE','BOUND') AND EXISTS (SELECT 1 FROM TREATY T "
                + "WHERE T.STATUS_CODE = 'ACTIVE' AND T.EFFECTIVE_DATE <= P.EFFECTIVE_DATE "
                + "AND T.EXPIRATION_DATE >= P.EXPIRATION_DATE AND NOT EXISTS (SELECT 1 FROM CESSION C "
                + "WHERE C.TREATY_ID = T.TREATY_ID AND C.POLICY_ID = P.POLICY_ID AND C.CESSION_TYPE = 'PREMIUM')) "
                + "ORDER BY P.POLICY_ID");
        List<Object> ids = new ArrayList<Object>();
        for (int i = 0; i < rows.size(); i++) {
            ids.add(rows.get(i).get("policyId"));
        }
        return ids;
    }

    /** Sum of the current (latest snapshot per claim) LOSS cession for one treaty. */
    public static BigDecimal lossRecoverable(Connection c, int treatyId) throws SQLException {
        Object v = Sql.scalar(c, "SELECT SUM(C.CEDED_AMT) FROM CESSION C WHERE C.TREATY_ID = ? "
                + "AND C.CESSION_TYPE = 'LOSS' AND C.CESSION_ID = (SELECT MAX(C2.CESSION_ID) FROM CESSION C2 "
                + "WHERE C2.TREATY_ID = C.TREATY_ID AND C2.CLAIM_ID = C.CLAIM_ID AND C2.CESSION_TYPE = 'LOSS')",
                Integer.valueOf(treatyId));
        return v == null ? Money.ZERO : Money.round((BigDecimal) v);
    }

    private static Map<String, Object> loadPolicy(Connection c, int policyId) throws SQLException {
        Map<String, Object> policy = Sql.one(c, "SELECT POLICY_ID, EFFECTIVE_DATE, EXPIRATION_DATE, BASE_PREMIUM "
                + "FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        if (policy == null) {
            throw ApiException.notFound("Policy");
        }
        return policy;
    }
}
