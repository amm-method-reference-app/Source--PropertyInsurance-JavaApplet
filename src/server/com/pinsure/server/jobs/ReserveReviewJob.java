package com.pinsure.server.jobs;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Money;
import com.pinsure.server.Ctx;
import com.pinsure.server.Job;
import com.pinsure.server.Sql;
import com.pinsure.server.Work;
import com.pinsure.server.claim.ClaimService;

/**
 * RESERVE_REVIEW: two checks on open claims.
 * <ol>
 * <li>A claim in ASSIGNED, INVESTIGATING or ASSESSED with no APPROVED and no PENDING reserve gets a reserve equal to
 * its loss estimate. At or below RESERVE_APPROVAL_LIMIT it is APPROVED at once; above it, a PENDING request is created
 * and a task "Approve reserve" is opened for the first CLAIMS_MGR (when there is one).</li>
 * <li>A claim with an assignee whose latest APPROVED reserve was decided more than RESERVE_REVIEW_DAYS ago gets one
 * DIARY task for the assignee, unless an open "Reserve review" diary for the claim already exists.</li>
 * </ol>
 *
 * <p>The item is the claim id; {@link #process} looks at the claim again and does the check that still applies, so a
 * repeated or concurrent run does nothing twice. The sets are disjoint because the second one needs an approved
 * reserve. Each item runs in its own transaction; nothing here commits.</p>
 */
public final class ReserveReviewJob implements Job {
    private static final String NEEDS_RESERVE = "CL.STATUS_CODE IN ('ASSIGNED','INVESTIGATING','ASSESSED') "
            + "AND NOT EXISTS (SELECT 1 FROM CLAIM_RESERVE R WHERE R.CLAIM_ID = CL.CLAIM_ID "
            + "AND R.STATUS_CODE IN ('APPROVED','PENDING'))";
    private static final String NEEDS_DIARY = ClaimService.OPEN_CLAIMS + " AND CL.ASSIGNED_TO IS NOT NULL "
            + "AND (SELECT MAX(R.DECIDED_AT) FROM CLAIM_RESERVE R WHERE R.CLAIM_ID = CL.CLAIM_ID "
            + "AND R.STATUS_CODE = 'APPROVED') < ? AND NOT EXISTS (SELECT 1 FROM TASK T WHERE T.ENTITY_TYPE = 'CLAIM' "
            + "AND T.ENTITY_ID = CL.CLAIM_ID AND T.TASK_KIND = 'DIARY' AND T.STATUS_CODE = 'OPEN' "
            + "AND T.TITLE LIKE 'Reserve review%')";

    public String name() {
        return "RESERVE_REVIEW";
    }

    public String description() {
        return "Sets missing reserves on assigned claims and opens diary tasks for stale reserves";
    }

    private static Timestamp cutoff(Ctx ctx) throws Exception {
        long days = ctx.settingInt("RESERVE_REVIEW_DAYS", 90);
        return new Timestamp(ctx.now().getTime() - days * 24L * 60L * 60L * 1000L);
    }

    public List<Object> select(Ctx ctx) throws Exception {
        Connection c = ctx.connection();
        List<Map<String, Object>> rows = Sql.list(c, "SELECT CL.CLAIM_ID FROM CLAIM CL WHERE (" + NEEDS_RESERVE
                + ") OR (" + NEEDS_DIARY + ") ORDER BY CL.CLAIM_ID", cutoff(ctx));
        List<Object> ids = new ArrayList<Object>();
        for (int i = 0; i < rows.size(); i++) {
            ids.add(rows.get(i).get("claimId"));
        }
        return ids;
    }

    public void process(Ctx ctx, Object item) throws Exception {
        Integer claimId = Integer.valueOf(((Number) item).intValue());
        Connection c = ctx.connection();
        if (Sql.count(c, "SELECT COUNT(*) FROM CLAIM CL WHERE CL.CLAIM_ID = ? AND " + NEEDS_RESERVE, claimId) > 0) {
            setReserve(ctx, claimId);
        } else if (Sql.count(c, "SELECT COUNT(*) FROM CLAIM CL WHERE CL.CLAIM_ID = ? AND " + NEEDS_DIARY, claimId,
                cutoff(ctx)) > 0) {
            openDiary(ctx, claimId);
        }
    }

    private void setReserve(Ctx ctx, Integer claimId) throws Exception {
        Connection c = ctx.connection();
        Map<String, Object> claim = Sql.one(c, "SELECT CLAIM_NO, LOSS_ESTIMATE FROM CLAIM WHERE CLAIM_ID = ?", claimId);
        BigDecimal estimate = Money.nz((BigDecimal) claim.get("lossEstimate"));
        Map<String, Object> result = ClaimService.requestReserve(ctx, claimId.intValue(), estimate,
                "Initial reserve from the loss estimate (reserve review)");
        Map<?, ?> reserve = (Map<?, ?>) result.get("reserve");
        boolean pending = "PENDING".equals(reserve.get("statusCode"));
        String claimNo = (String) claim.get("claimNo");
        if (pending) {
            String manager = Work.firstUserWithRole(ctx, "CLAIMS_MGR");
            if (manager != null) {
                Work.createTask(ctx, "TASK", "Approve reserve " + claimNo, "A reserve of " + Money.format(estimate)
                        + " on claim " + claimNo + " is above the approval limit and waits for a decision.", "CLAIM",
                        claimId, manager, ctx.today(), "NORMAL");
            }
        }
        ctx.audit("job/reserveReview", "CLAIM", claimId, claimNo + " reserve " + Money.format(estimate)
                + (pending ? " pending approval" : " approved"));
    }

    private void openDiary(Ctx ctx, Integer claimId) throws Exception {
        Map<String, Object> claim = Sql.one(ctx.connection(), "SELECT CLAIM_NO, ASSIGNED_TO FROM CLAIM "
                + "WHERE CLAIM_ID = ?", claimId);
        String claimNo = (String) claim.get("claimNo");
        Work.createTask(ctx, "DIARY", "Reserve review " + claimNo, "The reserve on claim " + claimNo + " was last "
                + "approved more than " + ctx.settingInt("RESERVE_REVIEW_DAYS", 90) + " days ago. Review it.", "CLAIM",
                claimId, (String) claim.get("assignedTo"), ctx.today(), "NORMAL");
        ctx.audit("job/reserveReview", "CLAIM", claimId, claimNo + " reserve review diary opened");
    }
}
