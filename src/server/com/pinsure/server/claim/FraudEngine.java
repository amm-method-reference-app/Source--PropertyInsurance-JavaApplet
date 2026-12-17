package com.pinsure.server.claim;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Sql;
import com.pinsure.server.Work;

/**
 * Weighted fraud indicators. Every ACTIVE row of FRAUD_INDICATOR carries a weight; an indicator whose test fires adds
 * its weight, the total is capped at 100 and stored in CLAIM_FRAUD_SCORE. The tests read only stored data (the claim,
 * its policy, property, invoices and endorsements) plus the business date, so the same inputs always give the same
 * score and the same list of triggered codes (listed in code order).
 *
 * <p>Indicator tests (loss date L, reported date R, policy inception I):</p>
 * <ul>
 * <li>LATE_REPORT: R is more than 30 days after L.</li>
 * <li>RECENT_POLICY: new business (no prior policy) whose loss falls 0 to 60 days after inception.</li>
 * <li>HIGH_ESTIMATE: the estimate is more than half of the DWELL limit.</li>
 * <li>PRIOR_CLAIMS: the property's PRIOR_CLAIMS_5YR plus its other claims on file is 2 or more.</li>
 * <li>NO_POLICE_REPORT: a THEFT, VANDALISM or FIRE loss without a police report.</li>
 * <li>PAYMENT_ARREARS: the policy has an OPEN or PARTIAL invoice past its due date.</li>
 * <li>ROUND_ESTIMATE: a positive estimate that is an exact multiple of 5,000.</li>
 * <li>LIMIT_INCREASE: a coverage limit was raised by endorsement in the 90 days before the loss.</li>
 * </ul>
 *
 * <p>A score at or above FRAUD_SIU_THRESHOLD (default 70) is an SIU referral. The first referral of a claim sets
 * SIU_FLAG and sends a HIGH task and a notification to the first CLAIMS_MGR user. Scoring never lowers the flag and
 * never raises it again after the first referral: only a CLEARED disposition lowers it.</p>
 */
public final class FraudEngine {
    public static final int MAX_SCORE = 100;
    public static final int DEFAULT_SIU_THRESHOLD = 70;

    private static final int LATE_REPORT_DAYS = 30;
    private static final int RECENT_POLICY_DAYS = 60;
    private static final int LIMIT_INCREASE_DAYS = 90;
    private static final BigDecimal ROUND_UNIT = new BigDecimal("5000");
    private static final BigDecimal HALF = new BigDecimal("0.5");
    private static final int PRIOR_CLAIMS_MIN = 2;

    private FraudEngine() {
    }

    /** The outcome of one scoring run. */
    public static final class Result {
        private final int scoreId;
        private final int score;
        private final List<String> triggered;
        private final boolean siuReferred;

        Result(int scoreId, int score, List<String> triggered, boolean siuReferred) {
            this.scoreId = scoreId;
            this.score = score;
            this.triggered = Collections.unmodifiableList(triggered);
            this.siuReferred = siuReferred;
        }

        public int scoreId() {
            return scoreId;
        }

        public int score() {
            return score;
        }

        public List<String> triggered() {
            return triggered;
        }

        public boolean siuReferred() {
            return siuReferred;
        }

        /** The response shape of claim/fraudScore: {score, triggered[], siuReferred}. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("score", Integer.valueOf(score));
            m.put("triggered", new ArrayList<Object>(triggered));
            m.put("siuReferred", Boolean.valueOf(siuReferred));
            return m;
        }
    }

    /** Scores the claim, stores the CLAIM_FRAUD_SCORE row, updates the claim and opens the SIU review when due. */
    public static Result score(Ctx ctx, int claimId) throws SQLException {
        Connection c = ctx.connection();
        Integer id = Integer.valueOf(claimId);
        Map<String, Object> claim = Sql.one(c, "SELECT CLAIM_ID, CLAIM_NO, POLICY_ID, LOSS_DATE, REPORTED_DATE, "
                + "LOSS_TYPE, LOSS_ESTIMATE, POLICE_REPORT_FLAG, SIU_FLAG FROM CLAIM WHERE CLAIM_ID = ?", id);
        if (claim == null) {
            throw ApiException.notFound("Claim");
        }
        Map<String, Integer> weights = activeWeights(c);
        Set<String> hits = hits(c, claim, ctx.today());
        List<String> triggered = new ArrayList<String>();
        int score = total(weights, hits, triggered);
        int threshold = ctx.settingInt("FRAUD_SIU_THRESHOLD", DEFAULT_SIU_THRESHOLD);
        boolean referred = score >= threshold;
        long priorReferrals = Sql.count(c, "SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ? "
                + "AND SIU_REFERRED = 1", id);
        int scoreId = Sql.insert(c, "INSERT INTO CLAIM_FRAUD_SCORE (CLAIM_ID, SCORED_AT, SCORE, TRIGGERED, "
                + "SIU_REFERRED, SCORED_BY) VALUES (?,?,?,?,?,?)", id, ctx.now(), Integer.valueOf(score),
                Audit.trunc(join(triggered), 300), Integer.valueOf(referred ? 1 : 0), ctx.username());
        // Only the first referral raises the flag and opens the review, so a later re-score (for example the weekly
        // job) does not undo a CLEARED disposition or pile up duplicate SIU tasks.
        if (referred && priorReferrals == 0) {
            Sql.update(c, "UPDATE CLAIM SET FRAUD_SCORE = ?, SIU_FLAG = 1 WHERE CLAIM_ID = ?", Integer.valueOf(score),
                    id);
            openSiuReview(ctx, claim, score, triggered);
        } else {
            Sql.update(c, "UPDATE CLAIM SET FRAUD_SCORE = ? WHERE CLAIM_ID = ?", Integer.valueOf(score), id);
        }
        return new Result(scoreId, score, triggered, referred);
    }

    /** Pure scoring step: the sum of the weights of the fired indicators, capped; fired codes go to {@code out}. */
    public static int total(Map<String, Integer> weights, Set<String> hits, List<String> out) {
        int sum = 0;
        for (Map.Entry<String, Integer> e : weights.entrySet()) {
            if (hits.contains(e.getKey())) {
                out.add(e.getKey());
                sum += e.getValue().intValue();
            }
        }
        return Math.min(MAX_SCORE, sum);
    }

    /** Active indicator weights in code order. */
    public static Map<String, Integer> activeWeights(Connection c) throws SQLException {
        List<Map<String, Object>> rows = Sql.list(c, "SELECT INDICATOR_CODE, WEIGHT FROM FRAUD_INDICATOR "
                + "WHERE ACTIVE_FLAG = 1 ORDER BY INDICATOR_CODE");
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < rows.size(); i++) {
            out.put((String) rows.get(i).get("indicatorCode"), Integer.valueOf(intOf(rows.get(i).get("weight"))));
        }
        return out;
    }

    /** The codes of every indicator whose test fires for the claim (active or not; weights decide what counts). */
    static Set<String> hits(Connection c, Map<String, Object> claim, java.sql.Date today) throws SQLException {
        Set<String> hits = new HashSet<String>();
        java.sql.Date lossDate = (java.sql.Date) claim.get("lossDate");
        java.sql.Date reported = (java.sql.Date) claim.get("reportedDate");
        BigDecimal estimate = Money.nz((BigDecimal) claim.get("lossEstimate"));
        Integer policyId = (Integer) claim.get("policyId");
        Integer claimId = (Integer) claim.get("claimId");
        String lossType = (String) claim.get("lossType");

        if (Dates.daysBetween(lossDate, reported) > LATE_REPORT_DAYS) {
            hits.add("LATE_REPORT");
        }
        Map<String, Object> policy = Sql.one(c, "SELECT EFFECTIVE_DATE, PRIOR_POLICY_ID, PROPERTY_ID FROM POLICY "
                + "WHERE POLICY_ID = ?", policyId);
        if (policy != null) {
            int sinceInception = Dates.daysBetween((java.sql.Date) policy.get("effectiveDate"), lossDate);
            if (policy.get("priorPolicyId") == null && sinceInception >= 0 && sinceInception <= RECENT_POLICY_DAYS) {
                hits.add("RECENT_POLICY");
            }
            if (priorClaims(c, (Integer) policy.get("propertyId"), claimId) >= PRIOR_CLAIMS_MIN) {
                hits.add("PRIOR_CLAIMS");
            }
        }
        Object dwell = Sql.scalar(c, "SELECT LIMIT_AMT FROM POLICY_COVERAGE WHERE POLICY_ID = ? "
                + "AND COVERAGE_CODE = 'DWELL'", policyId);
        if (dwell != null && estimate.compareTo(((BigDecimal) dwell).multiply(HALF)) > 0) {
            hits.add("HIGH_ESTIMATE");
        }
        boolean policeRelevant = "THEFT".equals(lossType) || "VANDALISM".equals(lossType) || "FIRE".equals(lossType);
        if (policeRelevant && intOf(claim.get("policeReportFlag")) == 0) {
            hits.add("NO_POLICE_REPORT");
        }
        if (Sql.count(c, "SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ? AND STATUS_CODE IN ('OPEN','PARTIAL') "
                + "AND DUE_DATE < ?", policyId, today) > 0) {
            hits.add("PAYMENT_ARREARS");
        }
        if (estimate.signum() > 0 && estimate.remainder(ROUND_UNIT).signum() == 0) {
            hits.add("ROUND_ESTIMATE");
        }
        if (Sql.count(c, "SELECT COUNT(*) FROM ENDORSEMENT WHERE POLICY_ID = ? AND NEW_LIMIT > OLD_LIMIT "
                + "AND EFFECTIVE_DATE >= ? AND EFFECTIVE_DATE <= ?", policyId,
                Dates.addDays(lossDate, -LIMIT_INCREASE_DAYS), lossDate) > 0) {
            hits.add("LIMIT_INCREASE");
        }
        return hits;
    }

    /** Claims reported in the last five years on the property (stored count) plus the other claims already filed. */
    private static long priorClaims(Connection c, Integer propertyId, Integer claimId) throws SQLException {
        Object stored = Sql.scalar(c, "SELECT PRIOR_CLAIMS_5YR FROM PROPERTY WHERE PROPERTY_ID = ?", propertyId);
        long others = Sql.count(c, "SELECT COUNT(*) FROM CLAIM CL JOIN POLICY P ON P.POLICY_ID = CL.POLICY_ID "
                + "WHERE P.PROPERTY_ID = ? AND CL.CLAIM_ID <> ?", propertyId, claimId);
        return (stored == null ? 0 : intOf(stored)) + others;
    }

    private static void openSiuReview(Ctx ctx, Map<String, Object> claim, int score, List<String> triggered)
            throws SQLException {
        String manager = Work.firstUserWithRole(ctx, "CLAIMS_MGR");
        if (manager == null) {
            return;
        }
        Integer claimId = (Integer) claim.get("claimId");
        String claimNo = (String) claim.get("claimNo");
        Work.createTask(ctx, "TASK", "SIU review " + claimNo, "Fraud score " + score + " (" + join(triggered)
                + "). Review the claim and record the SIU disposition.", "CLAIM", claimId, manager, ctx.today(),
                "HIGH");
        Work.notifyUser(ctx, manager, "SIU referral " + claimNo, "Claim " + claimNo + " scored " + score
                + " and was referred to SIU.", claimNo);
    }

    static String join(List<String> codes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < codes.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(codes.get(i));
        }
        return sb.toString();
    }

    /** Int value of a stored number (SMALLINT and INTEGER both come back as Integer). */
    static int intOf(Object o) {
        return o == null ? 0 : ((Number) o).intValue();
    }
}
