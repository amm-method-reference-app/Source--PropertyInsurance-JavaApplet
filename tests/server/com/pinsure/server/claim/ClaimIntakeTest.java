package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.LOSS_DATE;
import static com.pinsure.server.claim.ClaimFixture.fields;
import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.list;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/** First notice of loss, assignment, activities, search, get and my queue through the real dispatcher and Derby. */
public class ClaimIntakeTest {
    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("claimintake");
    }

    // ------------------------------------------------------------------ complexity

    @Test
    public void complexityThresholdsInTheService() {
        assertEquals("SIMPLE", ClaimService.complexityFor(new BigDecimal("0.00")));
        assertEquals("SIMPLE", ClaimService.complexityFor(new BigDecimal("25000.00")));
        assertEquals("MODERATE", ClaimService.complexityFor(new BigDecimal("25000.01")));
        assertEquals("MODERATE", ClaimService.complexityFor(new BigDecimal("100000.00")));
        assertEquals("COMPLEX", ClaimService.complexityFor(new BigDecimal("100000.01")));
    }

    @Test
    public void complexityThroughTheApiAtEachBoundary() {
        String[][] cases = {{"0.00", "SIMPLE"}, {"25000.00", "SIMPLE"}, {"25000.01", "MODERATE"},
            {"100000.00", "MODERATE"}, {"100000.01", "COMPLEX"}};
        for (int i = 0; i < cases.length; i++) {
            Map<String, Object> claim = map(ok(f.fnolCall("adj1", LOSS_DATE, "WATER", cases[i][0])).get("claim"));
            assertEquals("estimate " + cases[i][0], cases[i][1], claim.get("complexity"));
        }
    }

    @Test
    public void transitionTableIsExposed() {
        assertEquals("[ASSIGNED, DENIED, CLOSED]", ClaimService.transitionsFrom("FNOL").toString());
        assertEquals("[REOPENED]", ClaimService.transitionsFrom("CLOSED").toString());
        assertTrue(ClaimService.transitionsFrom("NOT_A_STATUS").isEmpty());
    }

    // ------------------------------------------------------------------ fnol

    @Test
    public void fnolCreatesTheClaimItsHistoryNoteTaskAndAuditRow() throws Exception {
        Map<String, Object> data = ok(f.fnolCall("adj1", LOSS_DATE, "WATER", "12000.50"));
        Map<String, Object> claim = map(data.get("claim"));
        int claimId = id(claim.get("claimId"));
        assertTrue(String.valueOf(claim.get("claimNo")).matches("CL\\d{8}"));
        assertEquals("FNOL", claim.get("statusCode"));
        assertEquals("SIMPLE", claim.get("complexity"));
        assertEquals("12000.50", claim.get("lossEstimate"));
        assertEquals("1000.00", claim.get("deductibleAmt"));
        assertEquals("2026-06-01", claim.get("reportedDate"));
        assertEquals(LOSS_DATE, claim.get("lossDate"));
        assertEquals("PL-T-0001", claim.get("policyNo"));
        assertEquals("Casey Testperson", claim.get("customerName"));
        assertEquals(1, id(claim.get("rowVersion")));
        assertNull(claim.get("assignedTo"));
        assertEquals("0.00", claim.get("totalReserve"));
        assertEquals("0.00", claim.get("totalPaid"));
        Map<String, Object> fraud = map(data.get("fraud"));
        assertEquals(0, id(fraud.get("score")));
        assertEquals(Boolean.FALSE, fraud.get("siuReferred"));

        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_STATUS_HISTORY WHERE CLAIM_ID = ? AND FROM_STATUS IS NULL "
                + "AND TO_STATUS = 'FNOL' AND USERNAME = 'adj1'", Integer.valueOf(claimId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_ACTIVITY WHERE CLAIM_ID = ? AND ACTIVITY_TYPE = 'NOTE' "
                + "AND STATUS_CODE = 'DONE'", Integer.valueOf(claimId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_FRAUD_SCORE WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        List<Map<String, Object>> tasks = f.rows("SELECT TITLE, ASSIGNED_TO, PRIORITY, STATUS_CODE, TASK_KIND FROM TASK "
                + "WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ?", Integer.valueOf(claimId));
        assertEquals(1, tasks.size());
        assertEquals("Assign claim " + claim.get("claimNo"), tasks.get(0).get("title"));
        assertEquals("mgr1", tasks.get(0).get("assignedTo"));
        assertEquals("NORMAL", tasks.get(0).get("priority"));
        assertEquals("OPEN", tasks.get(0).get("statusCode"));
        assertEquals("TASK", tasks.get(0).get("taskKind"));
        assertEquals(1, f.auditCount("claim/fnol", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        Map<String, Object> audit = f.row("SELECT USERNAME, DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'claim/fnol'");
        assertEquals("adj1", audit.get("username"));
        assertTrue(String.valueOf(audit.get("detail")).contains((String) claim.get("claimNo")));
    }

    @Test
    public void fnolOnTheFirstAndLastDayOfTheTermIsAccepted() throws Exception {
        int policy = f.addPolicy("PL-T-0002", "ACTIVE", "2025-06-01", "2026-05-01", "800.00");
        ok(f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policy), "lossDate", "2025-06-01", "lossType",
                "WIND", "lossDescription", "first day", "lossEstimate", "100.00", "policeReportFlag", Boolean.TRUE));
        ok(f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policy), "lossDate", "2026-05-01", "lossType",
                "WIND", "lossDescription", "last day", "lossEstimate", "100.00", "policeReportFlag", Boolean.TRUE));
        Map<String, Object> after = f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policy), "lossDate",
                "2026-05-02", "lossType", "WIND", "lossDescription", "day after", "lossEstimate", "100.00",
                "policeReportFlag", Boolean.TRUE);
        assertEquals("E_STATE", TestEnv.codeOf(after));
        Map<String, Object> before = f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policy), "lossDate",
                "2025-05-31", "lossType", "WIND", "lossDescription", "day before", "lossEstimate", "100.00",
                "policeReportFlag", Boolean.TRUE);
        assertEquals("E_STATE", TestEnv.codeOf(before));
        assertEquals(2, f.count("SELECT COUNT(*) FROM CLAIM WHERE POLICY_ID = ?", Integer.valueOf(policy)));
    }

    @Test
    public void fnolWithoutRequiredFieldsNamesEachField() throws Exception {
        Map<String, Object> e = f.call("adj1", "claim", "fnol");
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        assertEquals(400, httpStatus(e));
        Map<String, Object> fields = fields(e);
        assertEquals("Required", fields.get("policyId"));
        assertEquals("Required", fields.get("lossDate"));
        assertEquals("Required", fields.get("lossType"));
        assertEquals("Required", fields.get("lossDescription"));
        assertEquals("Required", fields.get("lossEstimate"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM"));
        assertEquals(0, f.auditCount("claim/fnol", "FAILURE"));
    }

    @Test
    public void fnolRejectsBadValuesWithFieldMessages() throws Exception {
        Object[][] cases = {
            {"lossType", "METEOR", "Not an allowed value"},
            {"lossEstimate", "-1.00", "Must be at least 0.00"},
            {"lossEstimate", "10.005", "Amount with at most 2 decimals expected"},
            {"lossEstimate", "ten", "Amount with at most 2 decimals expected"},
            {"lossDate", "06/01/2026", "Date as yyyy-MM-dd expected"},
            {"lossDate", "2026-06-02", "Must not be in the future"},
            {"lossDescription", "x", null},
            {"policyId", "abc", "Whole number expected"},
        };
        for (int i = 0; i < cases.length; i++) {
            String field = (String) cases[i][0];
            Map<String, Object> req = new java.util.LinkedHashMap<String, Object>();
            req.put("policyId", Integer.valueOf(f.policyId));
            req.put("lossDate", LOSS_DATE);
            req.put("lossType", "WATER");
            req.put("lossDescription", "Synthetic test loss");
            req.put("lossEstimate", "100.00");
            req.put(field, cases[i][1]);
            if (cases[i][2] == null) {
                // the one valid case: a one character description is allowed
                ok(f.t.call("claim", "fnol", com.pinsure.common.Json.stringify(req), f.token("adj1")));
                continue;
            }
            Map<String, Object> e = f.t.call("claim", "fnol", com.pinsure.common.Json.stringify(req), f.token("adj1"));
            assertEquals(field + "=" + cases[i][1], "E_VALIDATION", TestEnv.codeOf(e));
            assertEquals(field + "=" + cases[i][1], cases[i][2], fields(e).get(field));
            assertEquals(1, fields(e).size());
        }
    }

    @Test
    public void fnolDescriptionIsLimitedTo500Characters() {
        StringBuilder ok500 = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            ok500.append('a');
        }
        ok(f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(f.policyId), "lossDate", LOSS_DATE, "lossType",
                "WATER", "lossDescription", ok500.toString(), "lossEstimate", "1.00"));
        Map<String, Object> e = f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(f.policyId), "lossDate",
                LOSS_DATE, "lossType", "WATER", "lossDescription", ok500.toString() + "b", "lossEstimate", "1.00");
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        assertEquals("At most 500 characters", fields(e).get("lossDescription"));
    }

    @Test
    public void fnolOnAMissingPolicyIsNotFound() {
        Map<String, Object> e = f.call("adj1", "claim", "fnol", "policyId", "999999", "lossDate", LOSS_DATE,
                "lossType", "WATER", "lossDescription", "x", "lossEstimate", "1.00");
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals(404, httpStatus(e));
    }

    @Test
    public void fnolRefusesAPolicyThatIsNotActive() throws Exception {
        String[] statuses = {"BOUND", "QUOTE", "CANCELLED", "EXPIRED"};
        for (int i = 0; i < statuses.length; i++) {
            int policy = f.addPolicy("PL-T-1" + i, statuses[i], "2026-01-01", "2027-01-01", "500.00");
            Map<String, Object> e = f.call("adj1", "claim", "fnol", "policyId", Integer.valueOf(policy), "lossDate",
                    LOSS_DATE, "lossType", "FIRE", "lossDescription", "x", "lossEstimate", "1.00");
            assertEquals(statuses[i], "E_STATE", TestEnv.codeOf(e));
            assertEquals(409, httpStatus(e));
            assertTrue(message(e).contains(statuses[i]));
        }
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM"));
        assertEquals(4, f.auditCount("claim/fnol", "FAILURE"));
    }

    @Test
    public void fnolIsDeniedWithoutClaimEdit() throws Exception {
        String[] users = {"agent1", "aud1", "uw1"};
        for (int i = 0; i < users.length; i++) {
            Map<String, Object> e = f.fnolCall(users[i], LOSS_DATE, "WATER", "100.00");
            assertEquals(users[i], "E_DENIED", TestEnv.codeOf(e));
            assertEquals(403, httpStatus(e));
            assertTrue(message(e).contains("CLAIM_EDIT"));
        }
        assertEquals(3, f.auditCount("claim/fnol", "DENIED"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CLAIM"));
        Map<String, Object> anon = f.fnolCall(null, LOSS_DATE, "WATER", "100.00");
        assertEquals("E_AUTH", TestEnv.codeOf(anon));
        assertEquals(401, httpStatus(anon));
    }

    // ------------------------------------------------------------------ assign

    @Test
    public void assignMovesFnolToAssignedAndNotifiesTheAssignee() throws Exception {
        int claimId = f.fnol("5000.00");
        Map<String, Object> data = ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId),
                "assignedTo", "adj1", "rowVersion", Integer.valueOf(1)));
        Map<String, Object> claim = map(data.get("claim"));
        assertEquals("ASSIGNED", claim.get("statusCode"));
        assertEquals("adj1", claim.get("assignedTo"));
        assertEquals(2, id(claim.get("rowVersion")));
        assertEquals(1, f.count("SELECT COUNT(*) FROM CLAIM_STATUS_HISTORY WHERE CLAIM_ID = ? AND FROM_STATUS = 'FNOL' "
                + "AND TO_STATUS = 'ASSIGNED' AND USERNAME = 'mgr1'", Integer.valueOf(claimId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM TASK WHERE ENTITY_TYPE = 'CLAIM' AND ENTITY_ID = ? "
                + "AND TITLE LIKE 'Assign claim%' AND STATUS_CODE = 'DONE'", Integer.valueOf(claimId)));
        assertEquals(1, f.count("SELECT COUNT(*) FROM NOTIFICATION WHERE USERNAME = 'adj1' AND SOURCE_REF = ?",
                f.claimNo(claimId)));
        assertEquals(1, f.auditCount("claim/assign", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
    }

    @Test
    public void assignWithAStaleRowVersionIsAConflictAndChangesNothing() throws Exception {
        int claimId = f.fnol("5000.00");
        ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId), "assignedTo", "adj1", "rowVersion",
                Integer.valueOf(1)));
        Map<String, Object> e = f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId), "assignedTo",
                "adj2", "rowVersion", Integer.valueOf(1));
        assertEquals("E_CONFLICT", TestEnv.codeOf(e));
        assertEquals(409, httpStatus(e));
        assertEquals("adj1", f.scalar("SELECT ASSIGNED_TO FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
        assertEquals(2, f.rowVersion(claimId));
        assertEquals(1, f.auditCount("claim/assign", "FAILURE"));
    }

    @Test
    public void assignChecksTheAssigneeRoleAndTheFields() throws Exception {
        int claimId = f.fnol("5000.00");
        String[] bad = {"agent1", "uw1", "aud1", "nobody"};
        for (int i = 0; i < bad.length; i++) {
            Map<String, Object> e = f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId),
                    "assignedTo", bad[i], "rowVersion", Integer.valueOf(1));
            assertEquals(bad[i], "E_VALIDATION", TestEnv.codeOf(e));
            assertTrue(fields(e).containsKey("assignedTo"));
        }
        Map<String, Object> missing = f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId));
        assertEquals("E_VALIDATION", TestEnv.codeOf(missing));
        assertEquals("Required", fields(missing).get("assignedTo"));
        assertEquals("Required", fields(missing).get("rowVersion"));
        assertEquals("FNOL", f.claimStatus(claimId));
        // a claims manager may be an assignee too
        ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId), "assignedTo", "mgr2", "rowVersion",
                Integer.valueOf(1)));
        assertEquals("mgr2", f.scalar("SELECT ASSIGNED_TO FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId)));
    }

    @Test
    public void reassigningKeepsTheStatusAndAddsNoHistory() throws Exception {
        int claimId = f.assigned("5000.00");
        long history = f.count("SELECT COUNT(*) FROM CLAIM_STATUS_HISTORY WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        Map<String, Object> data = ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId),
                "assignedTo", "adj2", "rowVersion", Integer.valueOf(f.rowVersion(claimId))));
        assertEquals("ASSIGNED", map(data.get("claim")).get("statusCode"));
        assertEquals("adj2", map(data.get("claim")).get("assignedTo"));
        assertEquals(history, f.count("SELECT COUNT(*) FROM CLAIM_STATUS_HISTORY WHERE CLAIM_ID = ?",
                Integer.valueOf(claimId)));
    }

    @Test
    public void assignIsDeniedWithoutClaimAssignAndRefusedOnAClosedClaim() throws Exception {
        int claimId = f.fnol("5000.00");
        Map<String, Object> denied = f.call("adj1", "claim", "assign", "claimId", Integer.valueOf(claimId),
                "assignedTo", "adj1", "rowVersion", Integer.valueOf(1));
        assertEquals("E_DENIED", TestEnv.codeOf(denied));
        assertTrue(message(denied).contains("CLAIM_ASSIGN"));
        assertEquals(1, f.auditCount("claim/assign", "DENIED"));
        assertEquals("FNOL", f.claimStatus(claimId));
        ok(f.call("adj1", "claim", "status", "claimId", Integer.valueOf(claimId), "toStatus", "CLOSED", "note",
                "Reported in error", "rowVersion", Integer.valueOf(1)));
        Map<String, Object> closed = f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(claimId),
                "assignedTo", "adj1", "rowVersion", Integer.valueOf(f.rowVersion(claimId)));
        assertEquals("E_STATE", TestEnv.codeOf(closed));
    }

    @Test
    public void assignOnAMissingClaimIsNotFound() {
        Map<String, Object> e = f.call("mgr1", "claim", "assign", "claimId", "424242", "assignedTo", "adj1",
                "rowVersion", "1");
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals(404, httpStatus(e));
    }

    // ------------------------------------------------------------------ activities

    @Test
    public void activitiesAreAddedAndCompleted() throws Exception {
        int claimId = f.assigned("5000.00");
        Map<String, Object> note = ok(f.call("adj1", "claim", "activityAdd", "claimId", Integer.valueOf(claimId),
                "activityType", "NOTE", "description", "Called the insured"));
        assertEquals("DONE", map(note.get("activity")).get("statusCode"));
        Map<String, Object> inspection = ok(f.call("adj1", "claim", "activityAdd", "claimId", Integer.valueOf(claimId),
                "activityType", "INSPECTION", "description", "Inspect the roof", "dueDate", "2026-06-10"));
        Map<String, Object> activity = map(inspection.get("activity"));
        assertEquals("OPEN", activity.get("statusCode"));
        assertEquals("2026-06-10", activity.get("dueDate"));
        int activityId = id(activity.get("activityId"));
        Map<String, Object> done = ok(f.call("adj1", "claim", "activityDone", "activityId",
                Integer.valueOf(activityId)));
        assertEquals("DONE", map(done.get("activity")).get("statusCode"));
        assertNotNull(map(done.get("activity")).get("completedAt"));
        Map<String, Object> again = f.call("adj1", "claim", "activityDone", "activityId", Integer.valueOf(activityId));
        assertEquals("E_STATE", TestEnv.codeOf(again));
        assertEquals(2, f.auditCount("claim/activityAdd", "SUCCESS", "CLAIM", Integer.valueOf(claimId)));
        assertEquals(1, f.auditCount("claim/activityDone", "SUCCESS"));
    }

    @Test
    public void activityValidationAndLookups() {
        int claimId = f.fnol("5000.00");
        Map<String, Object> bad = f.call("adj1", "claim", "activityAdd", "claimId", Integer.valueOf(claimId),
                "activityType", "SHOUT", "description", "");
        assertEquals("E_VALIDATION", TestEnv.codeOf(bad));
        assertEquals("Not an allowed value", fields(bad).get("activityType"));
        assertEquals("Required", fields(bad).get("description"));
        Map<String, Object> badDate = f.call("adj1", "claim", "activityAdd", "claimId", Integer.valueOf(claimId),
                "activityType", "CONTACT", "description", "x", "dueDate", "tomorrow");
        assertEquals("Date as yyyy-MM-dd expected", fields(badDate).get("dueDate"));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("adj1", "claim", "activityAdd", "claimId", "777777",
                "activityType", "NOTE", "description", "x")));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("adj1", "claim", "activityDone", "activityId", "777777")));
        assertEquals("E_DENIED", TestEnv.codeOf(f.call("agent1", "claim", "activityAdd", "claimId",
                Integer.valueOf(claimId), "activityType", "NOTE", "description", "x")));
    }

    // ------------------------------------------------------------------ search, get, my queue

    @Test
    public void searchFiltersAndShapesTheRows() throws Exception {
        int a = id(map(ok(f.fnolCall("adj1", "2026-05-20", "WATER", "1000.00")).get("claim")).get("claimId"));
        int b = id(map(ok(f.fnolCall("adj1", "2026-04-10", "FIRE", "2000.00")).get("claim")).get("claimId"));
        int c = id(map(ok(f.fnolCall("adj1", "2026-05-25", "THEFT", "3000.00")).get("claim")).get("claimId"));
        ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(a), "assignedTo", "adj1", "rowVersion",
                Integer.valueOf(1)));

        Map<String, Object> all = ok(f.call("aud1", "claim", "search"));
        assertEquals(3, id(all.get("count")));
        assertEquals(Boolean.FALSE, all.get("truncated"));
        List<Map<String, Object>> rows = list(all.get("rows"));
        assertEquals(c, id(rows.get(0).get("claimId")));
        assertEquals(a, id(rows.get(2).get("claimId")));
        Map<String, Object> first = rows.get(2);
        for (String key : new String[] {"claimId", "claimNo", "policyNo", "customerName", "status", "lossType",
            "lossDate", "assignedTo", "complexity", "totalReserve", "totalPaid", "fraudScore", "siuFlag"}) {
            assertTrue("row key " + key, first.containsKey(key));
        }
        assertEquals("ASSIGNED", first.get("status"));
        assertEquals("0.00", first.get("totalReserve"));

        assertEquals(1, id(ok(f.call("adj1", "claim", "search", "claimNo", f.claimNo(b))).get("count")));
        assertEquals(1, id(ok(f.call("adj1", "claim", "search", "status", "ASSIGNED")).get("count")));
        assertEquals(1, id(ok(f.call("adj1", "claim", "search", "lossType", "FIRE")).get("count")));
        assertEquals(1, id(ok(f.call("adj1", "claim", "search", "assignedTo", "adj")).get("count")));
        assertEquals(3, id(ok(f.call("adj1", "claim", "search", "policyNo", "PL-T")).get("count")));
        assertEquals(0, id(ok(f.call("adj1", "claim", "search", "policyNo", "ZZ")).get("count")));
        assertEquals(2, id(ok(f.call("adj1", "claim", "search", "fromDate", "2026-05-20")).get("count")));
        assertEquals(2, id(ok(f.call("adj1", "claim", "search", "toDate", "2026-05-20")).get("count")));
        assertEquals(1, id(ok(f.call("adj1", "claim", "search", "fromDate", "2026-05-21", "toDate", "2026-05-25"))
                .get("count")));
        Map<String, Object> reversed = f.call("adj1", "claim", "search", "fromDate", "2026-05-25", "toDate",
                "2026-05-01");
        assertEquals("E_VALIDATION", TestEnv.codeOf(reversed));
        assertEquals("Must not be before the from date", fields(reversed).get("toDate"));
        Map<String, Object> badStatus = f.call("adj1", "claim", "search", "status", "BOGUS");
        assertEquals("Not an allowed value", fields(badStatus).get("status"));
    }

    @Test
    public void searchCapsTheRowsAndSaysSo() {
        f.fnol("100.00");
        f.fnol("200.00");
        f.fnol("300.00");
        Map<String, Object> data = ok(f.call("adj1", "claim", "search", "limit", Integer.valueOf(2)));
        assertEquals(2, id(data.get("count")));
        assertEquals(Boolean.TRUE, data.get("truncated"));
        assertEquals(2, id(data.get("limit")));
        assertEquals(2, list(data.get("rows")).size());
    }

    @Test
    public void searchTreatsWildcardCharactersAsText() {
        f.fnol("100.00");
        assertEquals(0, id(ok(f.call("adj1", "claim", "search", "claimNo", "%")).get("count")));
        assertEquals(0, id(ok(f.call("adj1", "claim", "search", "claimNo", "CL' OR '1'='1")).get("count")));
    }

    @Test
    public void getReturnsTheWholeClaimFile() throws Exception {
        int claimId = f.assigned("5000.00");
        Map<String, Object> data = ok(f.call("aud1", "claim", "get", "claimId", Integer.valueOf(claimId)));
        for (String key : new String[] {"claim", "coverageSummary", "reserves", "payments", "activities", "history",
            "fraudScores", "subrogation", "recoveries", "allowedTransitions", "outstanding"}) {
            assertTrue("key " + key, data.containsKey(key));
        }
        Map<String, Object> cover = map(data.get("coverageSummary"));
        assertEquals("300000.00", cover.get("limit"));
        assertEquals("1000.00", cover.get("deductible"));
        assertEquals("0.00", data.get("outstanding"));
        assertEquals(2, list(data.get("history")).size());
        assertEquals(1, list(data.get("fraudScores")).size());
        List<?> allowed = (List<?>) data.get("allowedTransitions");
        assertEquals("[INVESTIGATING, DENIED, CLOSED]", allowed.toString());
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("aud1", "claim", "get", "claimId", "9999")));
        Map<String, Object> missing = f.call("aud1", "claim", "get");
        assertEquals("Required", fields(missing).get("claimId"));
    }

    @Test
    public void theCoverageSummaryFollowsTheLossType() {
        Map<String, Object> theft = map(ok(f.fnolCall("adj1", LOSS_DATE, "THEFT", "10.00")).get("claim"));
        Map<String, Object> liability = map(ok(f.fnolCall("adj1", LOSS_DATE, "LIABILITY", "10.00")).get("claim"));
        Map<String, Object> g1 = ok(f.call("adj1", "claim", "get", "claimId", theft.get("claimId")));
        Map<String, Object> g2 = ok(f.call("adj1", "claim", "get", "claimId", liability.get("claimId")));
        assertEquals("150000.00", map(g1.get("coverageSummary")).get("limit"));
        assertEquals("100000.00", map(g2.get("coverageSummary")).get("limit"));
    }

    @Test
    public void myQueueListsOnlyOpenClaimsAssignedToTheCaller() throws Exception {
        int mine = f.assigned("1000.00");
        int closed = f.assigned("2000.00");
        int other = f.fnol("3000.00");
        ok(f.call("mgr1", "claim", "assign", "claimId", Integer.valueOf(other), "assignedTo", "adj2", "rowVersion",
                Integer.valueOf(1)));
        ok(f.call("adj1", "claim", "status", "claimId", Integer.valueOf(closed), "toStatus", "CLOSED", "note",
                "Withdrawn", "rowVersion", Integer.valueOf(f.rowVersion(closed))));

        List<Map<String, Object>> rows = list(ok(f.call("adj1", "claim", "myQueue")).get("rows"));
        assertEquals(1, rows.size());
        assertEquals(mine, id(rows.get(0).get("claimId")));
        List<Map<String, Object>> rows2 = list(ok(f.call("adj2", "claim", "myQueue")).get("rows"));
        assertEquals(1, rows2.size());
        assertEquals(other, id(rows2.get(0).get("claimId")));
        assertTrue(list(ok(f.call("aud1", "claim", "myQueue")).get("rows")).isEmpty());
        assertFalse(rows.get(0).containsKey("rowVersion"));
    }
}
