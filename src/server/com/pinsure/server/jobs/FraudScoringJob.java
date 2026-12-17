package com.pinsure.server.jobs;

import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.claim.ClaimService;
import com.pinsure.server.claim.FraudEngine;

/**
 * FRAUD_SCORING: every open claim (not CLOSED, DENIED or SETTLED) that has no fraud score from the last 7 days is
 * scored. A score at or above FRAUD_SIU_THRESHOLD flags the claim for SIU and opens one "SIU review" task for the
 * CLAIMS_MGR pool (done inside {@link FraudEngine}, once per claim).
 *
 * <p>The item is the claim id. A scored claim has a fresh CLAIM_FRAUD_SCORE row, so the next run does not select it
 * again until the score is 7 days old. Each item runs in its own transaction; nothing here commits.</p>
 */
public final class FraudScoringJob implements Job {
    static final long SEVEN_DAYS_MILLIS = 7L * 24L * 60L * 60L * 1000L;

    public String name() {
        return "FRAUD_SCORING";
    }

    public String description() {
        return "Scores open claims that have no fraud score from the last 7 days and refers high scores to SIU";
    }

    public List<Object> select(Ctx ctx) throws Exception {
        Connection c = ctx.connection();
        Timestamp since = new Timestamp(ctx.now().getTime() - SEVEN_DAYS_MILLIS);
        List<Map<String, Object>> rows = Sql.list(c, "SELECT CL.CLAIM_ID FROM CLAIM CL WHERE "
                + ClaimService.OPEN_CLAIMS + " AND NOT EXISTS (SELECT 1 FROM CLAIM_FRAUD_SCORE S "
                + "WHERE S.CLAIM_ID = CL.CLAIM_ID AND S.SCORED_AT >= ?) ORDER BY CL.CLAIM_ID", since);
        List<Object> ids = new ArrayList<Object>();
        for (int i = 0; i < rows.size(); i++) {
            ids.add(rows.get(i).get("claimId"));
        }
        return ids;
    }

    public void process(Ctx ctx, Object item) throws Exception {
        Integer claimId = Integer.valueOf(((Number) item).intValue());
        FraudEngine.Result r = FraudEngine.score(ctx, claimId.intValue());
        ctx.audit("job/fraudScore", "CLAIM", claimId, "score " + r.score() + (r.siuReferred() ? " SIU" : ""));
    }
}
