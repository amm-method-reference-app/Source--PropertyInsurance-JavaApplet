package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.fields;
import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.list;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/** The claim status machine, its guards, optimistic locking, history and audit. */
public class ClaimStatusTest {
    /** First entry is the current status, the rest are the statuses it may move to (contract section 5). */
    private static final String[][] ALLOWED = {
        {"FNOL", "ASSIGNED", "DENIED", "CLOSED"},
        {"ASSIGNED", "INVESTIGATING", "DENIED", "CLOSED"},
        {"INVESTIGATING", "ASSESSED", "DENIED", "CLOSED", "LITIGATION"},
        {"ASSESSED", "APPROVED", "DENIED", "CLOSED"},
        {"APPROVED", "SETTLED", "CLOSED"},
        {"DENIED", "REOPENED", "CLOSED"},
        {"SETTLED", "CLOSED", "REOPENED"},
        {"CLOSED", "REOPENED"},
        {"REOPENED", "INVESTIGATING", "ASSIGNED"},
        {"LITIGATION", "SETTLED", "CLOSED", "DENIED"},
    };

    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("claimstatus");
    }

    private Map<String, Object> move(int claimId, String to, String note) throws Exception {
        return f.call("adj1", "claim", "status", "claimId", Integer.valueOf(claimId), "toStatus", to, "note", note,
                "rowVersion", Integer.valueOf(f.rowVersion(claimId)));
    }

    private static boolean allowed(String[] row, String to) {
        for (int i = 1; i < row.length; i++) {
            if (row[i].equals(to)) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void everyStatusPairFollowsTheTransitionTable() throws Exception {
        int claimId = f.assigned("5000.00");
        String[] all = ClaimService.STATUSES;
        assertEquals(ALLOWED.length, all.length);
        int checked = 0;
        for (int i = 0; i < ALLOWED.length; i++) {
            String from = ALLOWED[i][0];
            assertEquals(from, ALLOWED[i].length - 1, ClaimService.transitionsFrom(from).size());
            for (int j = 0; j < all.length; j++) {
                String to = all[j];
                f.exec("UPDATE CLAIM SET STATUS_CODE = ?, CLOSED_DATE = NULL, CLOSE_REASON = NULL WHERE CLAIM_ID = ?", from,
                        Integer.valueOf(claimId));
                Map<String, Object> e = move(claimId, to, "table check");
                // SETTLED has its own guard (an approved reserve and payment) that this bare claim does not meet
                boolean expectOk = allowed(ALLOWED[i], to) && !"SETTLED".equals(to);
                if (expectOk) {
                    assertEquals(from + " -> " + to, "OK", TestEnv.codeOf(e));
                    assertEquals(to, f.claimStatus(claimId));
                    assertEquals(from, map(TestEnv.dataOf(e)).get("previousStatus"));
                } else {
                    assertEquals(from + " -> " + to, "E_STATE", TestEnv.codeOf(e));
                    assertEquals(409, httpStatus(e));
                    assertEquals(from, f.claimStatus(claimId));
                }
                checked++;
            }
        }
        assertEquals(100, checked);
    }

    @Test
    public void fullLifecycleKeepsHistoryAuditAndTheQueue() throws Exception {
        int claimId = f.fnol("20000.00");
        ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId), "assignedTo", "adj1", "rowVersion",
                Integer.valueOf(f.rowVersion(claimId))));
        ok(move(claimId, "INVESTIGATING", null));
        ok(move(claimId, "ASSESSED", "Inspection complete"));
        ok(move(claimId, "APPROVED", null));
        f.approvedReserve(claimId, "20000.00");
        f.pay(claimId, "5000.00");
        Map<String, Object> settled = ok(move(claimId, "SETTLED", null));
        assertEquals("SETTLED", map(settled.get("claim")).get("statusCode"));
        assertEquals("APPROVED", settled.get("previousStatus"));
        assertTrue(list(ok(f.call("adj1", "claim", "myQueue")).get("rows")).isEmpty());

        Map<String, Object> closed = ok(move(claimId, "CLOSED", "Paid in full"));
        assertEquals("CLOSED", map(closed.get("claim")).get("statusCode"));
        assertEquals("2026-06-01", String.valueOf(f.scalar("SELECT CLOSED_DATE FROM CLAIM WHERE CLAIM_ID = ?",
                Integer.valueOf(claimId))));
        assertEquals("Paid in full", f.scalar("SELECT CLOSE_REASON FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));

        ok(move(claimId, "REOPENED", "New damage found"));
        assertNull(f.scalar("SELECT CLOSED_DATE FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertNull(f.scalar("SELECT CLOSE_REASON FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        ok(move(claimId, "INVESTIGATING", null));
        assertEquals("INVESTIGATING", f.claimStatus(claimId));

        // 1 (FNOL) + assign + 7 status moves
        assertEquals(9, f.count("SELECT COUNT(*) FROM CLAIM_STATUS_HISTORY WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        Map<String, Object> last = f.row("SELECT FROM_STATUS, TO_STATUS, USERNAME FROM CLAIM_STATUS_HISTORY "
                + "WHERE CLAIM_ID = ? ORDER BY HISTORY_ID DESC FETCH FIRST 1 ROWS ONLY", Integer.valueOf(claimId));
        assertEquals("REOPENED", last.get("fromStatus"));
        assertEquals("INVESTIGATING", last.get("toStatus"));
        assertEquals("adj1", last.get("username"));
        assertEquals(7, f.auditCount("claim/status", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        assertTrue(list(ok(f.call("adj1", "claim", "myQueue")).get("rows")).size() == 1);
    }

    @Test
    public void deniedAndClosedNeedANote() throws Exception {
        int claimId = f.assigned("5000.00");
        String[] needNote = {"DENIED", "CLOSED"};
        for (int i = 0; i < needNote.length; i++) {
            Map<String, Object> e = f.call("adj1", "claim", "status", "claimId", Integer.valueOf(claimId), "toStatus",
                    needNote[i], "rowVersion", Integer.valueOf(f.rowVersion(claimId)));
            assertEquals(needNote[i], "E_VALIDATION", TestEnv.codeOf(e));
            assertEquals("Required when the new status is DENIED or CLOSED", fields(e).get("note"));
        }
        assertEquals("ASSIGNED", f.claimStatus(claimId));
        // other moves need no note, and an over long note is refused
        ok(move(claimId, "INVESTIGATING", null));
        StringBuilder longNote = new StringBuilder();
        for (int i = 0; i < 251; i++) {
            longNote.append('n');
        }
        Map<String, Object> tooLong = move(claimId, "DENIED", longNote.toString());
        assertEquals("At most 250 characters", fields(tooLong).get("note"));
    }

    @Test
    public void statusValidationNamesTheField() throws Exception {
        int claimId = f.assigned("5000.00");
        Map<String, Object> none = f.call("adj1", "claim", "status", "claimId", Integer.valueOf(claimId));
        assertEquals("E_VALIDATION", TestEnv.codeOf(none));
        assertEquals("Required", fields(none).get("toStatus"));
        assertEquals("Required", fields(none).get("rowVersion"));
        Map<String, Object> bad = move(claimId, "FINISHED", null);
        assertEquals("Not an allowed value", fields(bad).get("toStatus"));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("adj1", "claim", "status", "claimId", "99999", "toStatus",
                "INVESTIGATING", "rowVersion", "1")));
        assertEquals("ASSIGNED", f.claimStatus(claimId));
    }

    @Test
    public void aStaleRowVersionIsAConflict() throws Exception {
        int claimId = f.assigned("5000.00");
        int version = f.rowVersion(claimId);
        f.approvedReserve(claimId, "1000.00"); // money actions take the claim row, which bumps the version
        assertTrue(f.rowVersion(claimId) > version);
        Map<String, Object> e = f.call("adj1", "claim", "status", "claimId", Integer.valueOf(claimId), "toStatus",
                "INVESTIGATING", "rowVersion", Integer.valueOf(version));
        assertEquals("E_CONFLICT", TestEnv.codeOf(e));
        assertEquals(409, httpStatus(e));
        assertEquals("ASSIGNED", f.claimStatus(claimId));
        assertEquals(1, f.auditCount("claim/status", "FAILURE"));
        ok(move(claimId, "INVESTIGATING", null));
    }

    @Test
    public void settledNeedsAnApprovedReserveAndAnApprovedPayment() throws Exception {
        int claimId = f.assigned("5000.00");
        ok(move(claimId, "INVESTIGATING", null));
        ok(move(claimId, "ASSESSED", null));
        ok(move(claimId, "APPROVED", null));
        Map<String, Object> noReserve = move(claimId, "SETTLED", null);
        assertEquals("E_STATE", TestEnv.codeOf(noReserve));
        assertTrue(message(noReserve).contains("approved reserve"));
        f.approvedReserve(claimId, "3000.00");
        assertEquals("E_STATE", TestEnv.codeOf(move(claimId, "SETTLED", null)));
        f.pay(claimId, "1000.00");
        ok(move(claimId, "SETTLED", null));
        assertEquals("SETTLED", f.claimStatus(claimId));
    }

    @Test
    public void closedIsRefusedWhileAnApprovalIsWaiting() throws Exception {
        int claimId = f.reserved("30000.00", "30000.00");
        Object paymentId = map(ok(f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY")).get("payment"))
                .get("paymentId");
        Map<String, Object> blocked = move(claimId, "CLOSED", "Try to close");
        assertEquals("E_STATE", TestEnv.codeOf(blocked));
        assertTrue(message(blocked).contains("waiting for approval"));
        ok(f.call("mgr1", "claim", "paymentDecide", "paymentId", paymentId, "approve", Boolean.FALSE));
        Object reserveId = map(ok(f.call("adj1", "claim", "reserve", "claimId", Integer.valueOf(claimId), "amount",
                "80000.00", "reason", "More damage")).get("reserve")).get("reserveId");
        assertEquals("E_STATE", TestEnv.codeOf(move(claimId, "CLOSED", "Try to close")));
        ok(f.call("mgr1", "claim", "reserveDecide", "reserveId", reserveId, "approve", Boolean.FALSE));
        ok(move(claimId, "CLOSED", "Closed after review"));
        assertEquals("CLOSED", f.claimStatus(claimId));
    }

    @Test
    public void aClosedClaimCanBeReopenedAndWorkedAgain() throws Exception {
        int claimId = f.reserved("5000.00", "5000.00");
        ok(move(claimId, "CLOSED", "Withdrawn"));
        ok(move(claimId, "REOPENED", "Insured called back"));
        // REOPENED allows reserves and payments again
        f.approvedReserve(claimId, "6000.00");
        f.pay(claimId, "100.00");
        assertEquals("100.00", f.claimMoney(claimId, "TOTAL_PAID"));
        ok(move(claimId, "ASSIGNED", null));
    }

    @Test
    public void statusIsDeniedWithoutClaimEdit() throws Exception {
        int claimId = f.assigned("5000.00");
        String[] users = {"agent1", "aud1"};
        for (int i = 0; i < users.length; i++) {
            Map<String, Object> e = f.call(users[i], "claim", "status", "claimId", Integer.valueOf(claimId), "toStatus",
                    "INVESTIGATING", "rowVersion", Integer.valueOf(f.rowVersion(claimId)));
            assertEquals(users[i], "E_DENIED", TestEnv.codeOf(e));
        }
        assertEquals(2, f.auditCount("claim/status", "DENIED"));
        assertEquals("ASSIGNED", f.claimStatus(claimId));
    }

    @Test
    public void getListsTheAllowedMovesForEveryStatus() throws Exception {
        int claimId = f.assigned("5000.00");
        for (int i = 0; i < ALLOWED.length; i++) {
            f.exec("UPDATE CLAIM SET STATUS_CODE = ? WHERE CLAIM_ID = ?", ALLOWED[i][0], Integer.valueOf(claimId));
            List<?> moves = (List<?>) ok(f.call("adj1", "claim", "get", "claimId", Integer.valueOf(claimId)))
                    .get("allowedTransitions");
            assertEquals(ALLOWED[i][0], ALLOWED[i].length - 1, moves.size());
            for (int j = 1; j < ALLOWED[i].length; j++) {
                assertTrue(ALLOWED[i][0] + " -> " + ALLOWED[i][j], moves.contains(ALLOWED[i][j]));
            }
        }
        assertEquals(0, id(Integer.valueOf(0)));
    }
}
