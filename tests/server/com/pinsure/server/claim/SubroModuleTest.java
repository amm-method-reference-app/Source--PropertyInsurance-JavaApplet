package com.pinsure.server.claim;

import static com.pinsure.server.claim.ClaimFixture.fields;
import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.list;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;

/** The subro/* actions: demand, status moves, recoveries, guards, permissions, audit and rollback. */
public class SubroModuleTest {
    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("subro");
        f.expireSeededTreaties();
    }

    /** A claim with an approved payment of 8000.00. */
    private int paidClaim() throws Exception {
        int claimId = f.reserved("20000.00", "20000.00");
        f.pay(claimId, "8000.00");
        return claimId;
    }

    private Map<String, Object> create(String user, int claimId, String demand) {
        return f.call(user, "subro", "create", "claimId", Integer.valueOf(claimId), "targetParty",
                "Acme Plumbing (synthetic)", "demandAmt", demand);
    }

    private int openSubro(int claimId, String demand) {
        return id(map(ok(create("adj1", claimId, demand)).get("subro")).get("subroId"));
    }

    private Map<String, Object> recover(String user, int subroId, String amount, String received, String reference) {
        return f.call(user, "subro", "recover", "subroId", Integer.valueOf(subroId), "amount", amount, "receivedDate",
                received, "referenceNo", reference);
    }

    private Map<String, Object> status(String user, int subroId, String status) {
        return f.call(user, "subro", "status", "subroId", Integer.valueOf(subroId), "status", status);
    }

    private String subroStatus(int subroId) throws Exception {
        return (String) f.scalar("SELECT STATUS_CODE FROM SUBROGATION WHERE SUBRO_ID = ?", Integer.valueOf(subroId));
    }

    private String recoveredAmt(int subroId) throws Exception {
        return ClaimFixture.money(f.scalar("SELECT RECOVERED_AMT FROM SUBROGATION WHERE SUBRO_ID = ?",
                Integer.valueOf(subroId)));
    }

    private long ledger(int claimId, String type) throws Exception {
        return f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE CLAIM_ID = ? AND ENTRY_TYPE = ?",
                Integer.valueOf(claimId), type);
    }

    // ------------------------------------------------------------------ create

    @Test
    public void aDemandIsOpenedOnAClaimWithAnApprovedPayment() throws Exception {
        int claimId = paidClaim();
        Map<String, Object> data = ok(create("adj1", claimId, "5000.00"));
        Map<String, Object> subro = map(data.get("subro"));
        assertEquals(claimId, id(subro.get("claimId")));
        assertEquals(f.claimNo(claimId), subro.get("claimNo"));
        assertEquals("Acme Plumbing (synthetic)", subro.get("targetParty"));
        assertEquals("5000.00", subro.get("demandAmt"));
        assertEquals("0.00", subro.get("recoveredAmt"));
        assertEquals("OPEN", subro.get("statusCode"));
        assertEquals("adj1", subro.get("openedBy"));
        assertNotNull(subro.get("openedAt"));
        assertNull(subro.get("closedAt"));
        int subroId = id(subro.get("subroId"));
        assertEquals(1, f.auditCount("subro/create", "SUCCESS", "SUBRO", Integer.valueOf(subroId)));
        String detail = (String) f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'subro/create'");
        assertTrue(detail, detail.contains(f.claimNo(claimId)));
        assertTrue(detail, detail.contains("5000.00"));
    }

    @Test
    public void theDemandMayEqualButNotPassWhatTheClaimPaid() throws Exception {
        int claimId = paidClaim();
        Map<String, Object> over = create("adj1", claimId, "8000.01");
        assertEquals("E_LIMIT", TestEnv.codeOf(over));
        assertEquals(409, httpStatus(over));
        assertTrue(message(over), message(over).contains("8000.01"));
        assertTrue(message(over), message(over).contains("8000.00"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM SUBROGATION"));
        assertEquals(1, f.auditCount("subro/create", "FAILURE"));
        ok(create("adj1", claimId, "8000.00"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM SUBROGATION"));
    }

    @Test
    public void aClaimWithoutAnApprovedPaymentCannotBePursued() throws Exception {
        int claimId = f.reserved("20000.00", "20000.00");
        Map<String, Object> none = create("adj1", claimId, "100.00");
        assertEquals("E_STATE", TestEnv.codeOf(none));
        assertTrue(message(none), message(none).contains(f.claimNo(claimId)));
        // a payment that is only pending does not count either
        f.payCall("adj1", claimId, "15000.00", "INSURED", "INDEMNITY");
        assertEquals("E_STATE", TestEnv.codeOf(create("adj1", claimId, "100.00")));
        assertEquals(0, f.count("SELECT COUNT(*) FROM SUBROGATION"));
    }

    @Test
    public void aVoidedPaymentAloneDoesNotSupportADemand() throws Exception {
        int claimId = f.reserved("20000.00", "20000.00");
        int paymentId = f.pay(claimId, "3000.00");
        ok(f.call("mgr1", "claim", "paymentVoid", "paymentId", Integer.valueOf(paymentId), "reason", "Wrong payee"));
        assertEquals("E_STATE", TestEnv.codeOf(create("adj1", claimId, "100.00")));
    }

    @Test
    public void createValidatesItsFields() throws Exception {
        int claimId = paidClaim();
        Map<String, Object> empty = f.call("adj1", "subro", "create");
        assertEquals("E_VALIDATION", TestEnv.codeOf(empty));
        assertEquals(400, httpStatus(empty));
        assertEquals("Required", fields(empty).get("claimId"));
        assertEquals("Required", fields(empty).get("targetParty"));
        assertEquals("Required", fields(empty).get("demandAmt"));
        assertEquals(3, fields(empty).size());

        Map<String, Object> small = f.call("adj1", "subro", "create", "claimId", Integer.valueOf(claimId), "targetParty",
                "X", "demandAmt", "0.00");
        assertEquals("Must be at least 0.01", fields(small).get("demandAmt"));
        Map<String, Object> decimals = f.call("adj1", "subro", "create", "claimId", Integer.valueOf(claimId),
                "targetParty", "X", "demandAmt", "10.005");
        assertEquals("Amount with at most 2 decimals expected", fields(decimals).get("demandAmt"));
        Map<String, Object> text = f.call("adj1", "subro", "create", "claimId", Integer.valueOf(claimId), "targetParty",
                "X", "demandAmt", "lots");
        assertEquals("Amount with at most 2 decimals expected", fields(text).get("demandAmt"));
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 81; i++) {
            longName.append('A');
        }
        Map<String, Object> longTarget = f.call("adj1", "subro", "create", "claimId", Integer.valueOf(claimId),
                "targetParty", longName.toString(), "demandAmt", "10.00");
        assertEquals("At most 80 characters", fields(longTarget).get("targetParty"));
        Map<String, Object> badClaim = f.call("adj1", "subro", "create", "claimId", "abc", "targetParty", "X",
                "demandAmt", "10.00");
        assertEquals("Whole number expected", fields(badClaim).get("claimId"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM SUBROGATION"));
        assertEquals(0, f.auditCount("subro/create", "FAILURE"));
    }

    @Test
    public void createOnAnUnknownClaimIsNotFound() throws Exception {
        Map<String, Object> e = create("adj1", 777777, "10.00");
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals(404, httpStatus(e));
    }

    // ------------------------------------------------------------------ list

    @Test
    public void listShowsNewestFirstAndFiltersByClaim() throws Exception {
        int one = paidClaim();
        int two = paidClaim();
        int first = openSubro(one, "1000.00");
        int second = openSubro(two, "2000.00");
        int third = openSubro(one, "3000.00");
        Map<String, Object> all = ok(f.call("aud1", "subro", "list"));
        assertEquals(3, id(all.get("count")));
        List<Map<String, Object>> rows = list(all.get("rows"));
        assertEquals(third, id(rows.get(0).get("subroId")));
        assertEquals(second, id(rows.get(1).get("subroId")));
        assertEquals(first, id(rows.get(2).get("subroId")));
        assertEquals(f.claimNo(one), rows.get(0).get("claimNo"));
        assertEquals("3000.00", rows.get(0).get("demandAmt"));
        assertEquals(Boolean.FALSE, all.get("truncated"));
        Map<String, Object> filtered = ok(f.call("aud1", "subro", "list", "claimId", Integer.valueOf(one)));
        assertEquals(2, id(filtered.get("count")));
        assertEquals(0, id(ok(f.call("aud1", "subro", "list", "claimId", Integer.valueOf(999999))).get("count")));
        Map<String, Object> page = ok(f.call("aud1", "subro", "list", "limit", Integer.valueOf(2)));
        assertEquals(2, list(page.get("rows")).size());
        assertEquals(Boolean.TRUE, page.get("truncated"));
    }

    // ------------------------------------------------------------------ status

    @Test
    public void aDemandMovesFromOpenToDemandSentToClosed() throws Exception {
        int subroId = openSubro(paidClaim(), "2000.00");
        Map<String, Object> sent = map(ok(status("adj1", subroId, "DEMAND_SENT")).get("subro"));
        assertEquals("DEMAND_SENT", sent.get("statusCode"));
        assertNull(sent.get("closedAt"));
        Map<String, Object> closed = map(ok(status("adj1", subroId, "CLOSED")).get("subro"));
        assertEquals("CLOSED", closed.get("statusCode"));
        assertNotNull(closed.get("closedAt"));
        assertEquals(2, f.auditCount("subro/status", "SUCCESS", "SUBRO", Integer.valueOf(subroId)));
    }

    @Test
    public void anOpenDemandCanBeClosedDirectly() throws Exception {
        int subroId = openSubro(paidClaim(), "2000.00");
        assertEquals("CLOSED", map(ok(status("adj1", subroId, "CLOSED")).get("subro")).get("statusCode"));
    }

    @Test
    public void invalidStatusMovesAreRefused() throws Exception {
        int subroId = openSubro(paidClaim(), "2000.00");
        ok(status("adj1", subroId, "DEMAND_SENT"));
        Map<String, Object> again = status("adj1", subroId, "DEMAND_SENT");
        assertEquals("E_STATE", TestEnv.codeOf(again));
        assertEquals(409, httpStatus(again));
        assertTrue(message(again), message(again).contains("DEMAND_SENT"));
        ok(status("adj1", subroId, "CLOSED"));
        assertEquals("E_STATE", TestEnv.codeOf(status("adj1", subroId, "CLOSED")));
        assertEquals("E_STATE", TestEnv.codeOf(status("adj1", subroId, "DEMAND_SENT")));
        assertEquals("CLOSED", subroStatus(subroId));
        assertEquals(3, f.auditCount("subro/status", "FAILURE"));
    }

    @Test
    public void aRecoveredDemandCanOnlyBeClosed() throws Exception {
        int subroId = openSubro(paidClaim(), "1000.00");
        ok(recover("adj1", subroId, "1000.00", "2026-05-30", "CHK-1"));
        assertEquals("RECOVERED", subroStatus(subroId));
        assertEquals("E_STATE", TestEnv.codeOf(status("adj1", subroId, "DEMAND_SENT")));
        assertEquals("CLOSED", map(ok(status("adj1", subroId, "CLOSED")).get("subro")).get("statusCode"));
    }

    @Test
    public void statusValidatesItsFields() throws Exception {
        int subroId = openSubro(paidClaim(), "1000.00");
        Map<String, Object> empty = f.call("adj1", "subro", "status");
        assertEquals("Required", fields(empty).get("subroId"));
        assertEquals("Required", fields(empty).get("status"));
        Map<String, Object> bad = status("adj1", subroId, "RECOVERED");
        assertEquals("E_VALIDATION", TestEnv.codeOf(bad));
        assertEquals("Not an allowed value", fields(bad).get("status"));
        assertEquals("OPEN", subroStatus(subroId));
        Map<String, Object> unknown = status("adj1", 424242, "CLOSED");
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(unknown));
        assertEquals(404, httpStatus(unknown));
    }

    // ------------------------------------------------------------------ recover

    @Test
    public void partialRecoveriesAddUpAndTheLastOneMarksTheDemandRecovered() throws Exception {
        int claimId = paidClaim();
        int subroId = openSubro(claimId, "5000.00");
        Map<String, Object> first = ok(recover("adj1", subroId, "1500.00", "2026-05-25", "CHK-100"));
        assertEquals("1500.00", map(first.get("subro")).get("recoveredAmt"));
        assertEquals("OPEN", map(first.get("subro")).get("statusCode"));
        assertEquals("1500.00", map(first.get("claim")).get("totalRecovered"));
        assertEquals("1500.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
        assertEquals(1, ledger(claimId, "RECOVERY"));

        ok(status("adj1", subroId, "DEMAND_SENT"));
        Map<String, Object> second = ok(recover("adj1", subroId, "2000.50", "2026-05-28", "CHK-101"));
        assertEquals("3500.50", map(second.get("subro")).get("recoveredAmt"));
        assertEquals("DEMAND_SENT", map(second.get("subro")).get("statusCode"));

        Map<String, Object> last = ok(recover("adj1", subroId, "1499.50", "2026-06-01", "CHK-102"));
        assertEquals("5000.00", map(last.get("subro")).get("recoveredAmt"));
        assertEquals("RECOVERED", map(last.get("subro")).get("statusCode"));
        assertEquals("5000.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
        assertEquals(3, f.count("SELECT COUNT(*) FROM SUBRO_RECOVERY WHERE SUBRO_ID = ?", Integer.valueOf(subroId)));
        assertEquals(3, ledger(claimId, "RECOVERY"));
        List<Map<String, Object>> entries = f.rows("SELECT AMOUNT, REF_NO, CREATED_BY, POLICY_ID FROM LEDGER_ENTRY "
                + "WHERE CLAIM_ID = ? AND ENTRY_TYPE = 'RECOVERY' ORDER BY LEDGER_ID", Integer.valueOf(claimId));
        assertEquals("1500.00", ClaimFixture.money(entries.get(0).get("amount")));
        assertEquals("CHK-100", entries.get(0).get("refNo"));
        assertEquals("2000.50", ClaimFixture.money(entries.get(1).get("amount")));
        assertEquals("1499.50", ClaimFixture.money(entries.get(2).get("amount")));
        assertEquals("adj1", entries.get(0).get("createdBy"));
        assertEquals(f.policyId, id(entries.get(0).get("policyId")));
        assertEquals(3, f.auditCount("subro/recover", "SUCCESS", "SUBRO", Integer.valueOf(subroId)));
        // the claim paid total is not touched by recoveries
        assertEquals("8000.00", f.claimMoney(claimId, "TOTAL_PAID"));
    }

    @Test
    public void aRecoveryNeverPassesTheDemand() throws Exception {
        int claimId = paidClaim();
        int subroId = openSubro(claimId, "1000.00");
        ok(recover("adj1", subroId, "600.00", "2026-05-30", "CHK-1"));
        Map<String, Object> over = recover("adj1", subroId, "400.01", "2026-05-31", "CHK-2");
        assertEquals("E_LIMIT", TestEnv.codeOf(over));
        assertEquals(409, httpStatus(over));
        assertTrue(message(over), message(over).contains("400.00"));
        assertEquals("600.00", recoveredAmt(subroId));
        assertEquals("600.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM SUBRO_RECOVERY WHERE SUBRO_ID = ?", Integer.valueOf(subroId)));
        assertEquals(1, ledger(claimId, "RECOVERY"));
        assertEquals(1, f.auditCount("subro/recover", "FAILURE"));
        ok(recover("adj1", subroId, "400.00", "2026-05-31", "CHK-3"));
        assertEquals("RECOVERED", subroStatus(subroId));
    }

    @Test
    public void nothingMoreCanBeRecoveredOnceRecoveredOrClosed() throws Exception {
        int claimId = paidClaim();
        int subroId = openSubro(claimId, "500.00");
        ok(recover("adj1", subroId, "500.00", "2026-05-30", "CHK-1"));
        Map<String, Object> after = recover("adj1", subroId, "0.01", "2026-05-31", "CHK-2");
        assertEquals("E_STATE", TestEnv.codeOf(after));
        assertTrue(message(after), message(after).contains("RECOVERED"));
        int closedId = openSubro(claimId, "500.00");
        ok(status("adj1", closedId, "CLOSED"));
        Map<String, Object> closed = recover("adj1", closedId, "10.00", "2026-05-31", "CHK-3");
        assertEquals("E_STATE", TestEnv.codeOf(closed));
        assertTrue(message(closed), message(closed).contains("CLOSED"));
        assertEquals("500.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
    }

    @Test
    public void recoverValidatesItsFields() throws Exception {
        int subroId = openSubro(paidClaim(), "1000.00");
        Map<String, Object> empty = f.call("adj1", "subro", "recover");
        assertEquals("E_VALIDATION", TestEnv.codeOf(empty));
        assertEquals("Required", fields(empty).get("subroId"));
        assertEquals("Required", fields(empty).get("amount"));
        assertEquals("Required", fields(empty).get("receivedDate"));
        assertEquals(3, fields(empty).size());
        assertEquals("Must be at least 0.01", fields(recover("adj1", subroId, "0.00", "2026-05-30", "R")).get("amount"));
        assertEquals("Amount with at most 2 decimals expected",
                fields(recover("adj1", subroId, "1.001", "2026-05-30", "R")).get("amount"));
        assertEquals("Date as yyyy-MM-dd expected",
                fields(recover("adj1", subroId, "1.00", "30/05/2026", "R")).get("receivedDate"));
        Map<String, Object> future = recover("adj1", subroId, "1.00", "2026-06-02", "R");
        assertEquals("Must not be in the future", fields(future).get("receivedDate"));
        ok(recover("adj1", subroId, "1.00", "2026-06-01", "R")); // today is allowed
        StringBuilder longRef = new StringBuilder();
        for (int i = 0; i < 31; i++) {
            longRef.append('R');
        }
        assertEquals("At most 30 characters",
                fields(recover("adj1", subroId, "1.00", "2026-05-30", longRef.toString())).get("referenceNo"));
        assertEquals("1.00", recoveredAmt(subroId));
        assertEquals(1, f.count("SELECT COUNT(*) FROM SUBRO_RECOVERY"));
        Map<String, Object> unknown = recover("adj1", 424242, "1.00", "2026-05-30", "R");
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(unknown));
    }

    @Test
    public void theReferenceIsOptional() throws Exception {
        int subroId = openSubro(paidClaim(), "1000.00");
        Map<String, Object> e = f.call("adj1", "subro", "recover", "subroId", Integer.valueOf(subroId), "amount",
                "10.00", "receivedDate", "2026-05-30");
        ok(e);
        assertNull(f.scalar("SELECT REFERENCE_NO FROM SUBRO_RECOVERY WHERE SUBRO_ID = ?", Integer.valueOf(subroId)));
    }

    // ------------------------------------------------------------------ rollback

    @Test
    public void aFailureAfterTheTotalsLeavesNoPartialRecovery() throws Exception {
        int claimId = paidClaim();
        int subroId = openSubro(claimId, "1000.00");
        f.t.env.injectFailure("subro.recover.afterTotals");
        try {
            Map<String, Object> e = recover("adj1", subroId, "250.00", "2026-05-30", "CHK-9");
            assertEquals("E_INTERNAL", TestEnv.codeOf(e));
            assertEquals(500, httpStatus(e));
        } finally {
            f.t.env.clearFailures();
        }
        assertEquals("0.00", recoveredAmt(subroId));
        assertEquals("OPEN", subroStatus(subroId));
        assertEquals("0.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM SUBRO_RECOVERY"));
        assertEquals(0, ledger(claimId, "RECOVERY"));
        assertEquals(0, f.auditCount("subro/recover", "SUCCESS"));
        assertEquals(1, f.auditCount("subro/recover", "FAILURE"));
        assertEquals("internal error", f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'subro/recover' "
                + "AND OUTCOME = 'FAILURE'"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'subro/recover'"));
        // once the failure is cleared the same request succeeds
        ok(recover("adj1", subroId, "250.00", "2026-05-30", "CHK-9"));
        assertEquals("250.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
    }

    // ------------------------------------------------------------------ permissions

    @Test
    public void subrogationEditsNeedClaimEditAndRecoveriesNeedClaimPay() throws Exception {
        int claimId = paidClaim();
        int subroId = openSubro(claimId, "1000.00");
        String[] noEdit = {"agent1", "aud1", "uw1"};
        for (int i = 0; i < noEdit.length; i++) {
            String user = noEdit[i];
            Map<String, Object> c = create(user, claimId, "10.00");
            assertEquals(user, "E_DENIED", TestEnv.codeOf(c));
            assertEquals(user, 403, httpStatus(c));
            assertTrue(message(c), message(c).contains("CLAIM_EDIT"));
            assertEquals(user, "E_DENIED", TestEnv.codeOf(status(user, subroId, "CLOSED")));
            Map<String, Object> r = recover(user, subroId, "10.00", "2026-05-30", "R");
            assertEquals(user, "E_DENIED", TestEnv.codeOf(r));
            assertTrue(message(r), message(r).contains("CLAIM_PAY"));
            assertEquals(user, 3, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'DENIED' AND USERNAME = ? "
                    + "AND ACTION_CODE LIKE 'subro/%'", user));
        }
        assertEquals(1, f.count("SELECT COUNT(*) FROM SUBROGATION"));
        assertEquals("OPEN", subroStatus(subroId));
        assertEquals("0.00", recoveredAmt(subroId));
        assertEquals(0, f.count("SELECT COUNT(*) FROM SUBRO_RECOVERY"));
    }

    @Test
    public void managersAndAdjustersCanWorkTheWholeCycle() throws Exception {
        int claimId = paidClaim();
        int subroId = id(map(ok(create("mgr1", claimId, "900.00")).get("subro")).get("subroId"));
        ok(status("mgr1", subroId, "DEMAND_SENT"));
        ok(recover("mgr1", subroId, "400.00", "2026-05-30", "M-1"));
        ok(recover("adj2", subroId, "500.00", "2026-05-31", "A-1"));
        assertEquals("RECOVERED", subroStatus(subroId));
        ok(status("adj2", subroId, "CLOSED"));
        assertEquals("CLOSED", subroStatus(subroId));
        assertEquals("900.00", f.claimMoney(claimId, "TOTAL_RECOVERED"));
    }

    @Test
    public void withoutASessionAndForUnknownActionsTheCallIsRefused() throws Exception {
        assertEquals("E_AUTH", TestEnv.codeOf(f.call(null, "subro", "list")));
        assertEquals("E_AUTH", TestEnv.codeOf(f.call(null, "subro", "create")));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("adj1", "subro", "delete")));
    }
}
