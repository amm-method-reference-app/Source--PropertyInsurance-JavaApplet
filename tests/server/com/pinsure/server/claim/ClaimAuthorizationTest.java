package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/** Permission checks of the claim and subrogation actions, run through the real dispatcher. */
public class ClaimAuthorizationTest {
    /** user, module, action, permission the user lacks. */
    private static final String[][] DENIED = {
        {"adj1", "claim", "assign", "CLAIM_ASSIGN"},
        {"adj1", "claim", "reserveDecide", "CLAIM_APPROVE"},
        {"adj1", "claim", "paymentDecide", "CLAIM_APPROVE"},
        {"adj1", "claim", "paymentVoid", "CLAIM_APPROVE"},
        {"adj1", "claim", "fraudScore", "CLAIM_FRAUD"},
        {"adj1", "claim", "fraudQueue", "CLAIM_FRAUD"},
        {"adj1", "claim", "fraudDisposition", "CLAIM_FRAUD"},
        {"agent1", "claim", "fnol", "CLAIM_EDIT"},
        {"agent1", "claim", "activityAdd", "CLAIM_EDIT"},
        {"agent1", "claim", "activityDone", "CLAIM_EDIT"},
        {"agent1", "claim", "status", "CLAIM_EDIT"},
        {"agent1", "claim", "assign", "CLAIM_ASSIGN"},
        {"agent1", "claim", "reserve", "CLAIM_RESERVE"},
        {"agent1", "claim", "payment", "CLAIM_PAY"},
        {"aud1", "claim", "fnol", "CLAIM_EDIT"},
        {"aud1", "claim", "reserve", "CLAIM_RESERVE"},
        {"aud1", "claim", "payment", "CLAIM_PAY"},
        {"aud1", "claim", "status", "CLAIM_EDIT"},
        {"aud1", "claim", "fraudScore", "CLAIM_FRAUD"},
        {"uw1", "claim", "payment", "CLAIM_PAY"},
        {"uw1", "claim", "assign", "CLAIM_ASSIGN"},
        {"agent1", "subro", "create", "CLAIM_EDIT"},
        {"agent1", "subro", "status", "CLAIM_EDIT"},
        {"aud1", "subro", "recover", "CLAIM_PAY"},
        {"uw1", "subro", "recover", "CLAIM_PAY"},
    };

    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("claimauth");
    }

    @Test
    public void everyRestrictedActionIsDeniedAndAudited() throws Exception {
        int claimId = f.assigned("5000.00");
        f.approvedReserve(claimId, "5000.00");
        long claims = f.count("SELECT COUNT(*) FROM CLAIM");
        long reserves = f.count("SELECT COUNT(*) FROM CLAIM_RESERVE");
        for (int i = 0; i < DENIED.length; i++) {
            String user = DENIED[i][0];
            String module = DENIED[i][1];
            String action = DENIED[i][2];
            String permission = DENIED[i][3];
            Map<String, Object> e = f.call(user, module, action);
            String label = user + " " + module + "/" + action;
            assertEquals(label, "E_DENIED", TestEnv.codeOf(e));
            assertEquals(label, 403, httpStatus(e));
            assertTrue(label + ": " + message(e), message(e).contains(permission));
            // each user and action pair appears once in the table, so exactly one DENIED row names it
            assertEquals(label, 1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' "
                    + "AND USERNAME = ? AND DETAIL LIKE ?", module + "/" + action, user, "%" + permission + "%"));
        }
        assertEquals(DENIED.length, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'DENIED' "
                + "AND ACTION_CODE LIKE 'claim/%'") + f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'DENIED' "
                + "AND ACTION_CODE LIKE 'subro/%'"));
        // nothing was created or changed
        assertEquals(claims, f.count("SELECT COUNT(*) FROM CLAIM"));
        assertEquals(reserves, f.count("SELECT COUNT(*) FROM CLAIM_RESERVE"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM_PAYMENT"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM SUBROGATION"));
    }

    @Test
    public void viewActionsAreOpenToEveryClaimViewer() throws Exception {
        int claimId = f.assigned("5000.00");
        String[] users = {"adj1", "mgr1", "agent1", "aud1", "uw1"};
        for (int i = 0; i < users.length; i++) {
            ok(f.call(users[i], "claim", "search"));
            ok(f.call(users[i], "claim", "get", "claimId", Integer.valueOf(claimId)));
            ok(f.call(users[i], "claim", "myQueue"));
            ok(f.call(users[i], "subro", "list"));
        }
    }

    @Test
    public void managerCanDoWhatTheAdjusterCannot() throws Exception {
        int claimId = f.fnol("5000.00");
        ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId), "assignedTo", "adj1", "rowVersion",
                Integer.valueOf(f.rowVersion(claimId))));
        ok(f.call("mgr1", "claim", "fraudScore", "claimId", Integer.valueOf(claimId)));
        ok(f.call("mgr1", "claim", "fraudQueue"));
        assertEquals(0, f.auditCount("claim/assign", "DENIED"));
    }

    @Test
    public void callsWithoutAValidSessionAreRefused() throws Exception {
        String[] actions = {"search", "get", "fnol", "assign", "payment", "paymentVoid", "fraudQueue"};
        for (int i = 0; i < actions.length; i++) {
            Map<String, Object> e = f.call(null, "claim", actions[i]);
            assertEquals(actions[i], "E_AUTH", TestEnv.codeOf(e));
            assertEquals(401, httpStatus(e));
            Map<String, Object> bad = f.t.call("claim", actions[i], ClaimFixture.body(), "not-a-real-token");
            assertEquals(actions[i], "E_AUTH", TestEnv.codeOf(bad));
        }
        assertEquals("E_AUTH", TestEnv.codeOf(f.call(null, "subro", "list")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM"));
    }

    @Test
    public void unknownClaimActionsAreNotFound() {
        Map<String, Object> e = f.call("mgr1", "claim", "explode");
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals(404, httpStatus(e));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("mgr1", "subro", "explode")));
    }
}
