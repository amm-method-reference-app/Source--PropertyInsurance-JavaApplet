package com.pinsure.server.billing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Sql;
import com.pinsure.server.policy.PolicyFixture;

/**
 * The invoice schedule written at bind (down payment rounding, the last installment absorbing the rest, due dates),
 * the new-business commission, the account summary and the overdue list, on a real Derby database. Totals are forced
 * with an UPDATE where a rounding case is needed, so the expected invoices are exact.
 */
public class BillingScheduleTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("billsched");
        f.t.user("adj1", PolicyFixture.PW, false, "ADJUSTER");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private List<String> amounts(int id) throws Exception {
        List<String> out = new ArrayList<String>();
        for (Map<String, Object> r : f.invoices(id)) {
            out.add(((BigDecimal) r.get("amountDue")).toPlainString());
        }
        return out;
    }

    private List<String> dues(int id) throws Exception {
        List<String> out = new ArrayList<String>();
        for (Map<String, Object> r : f.invoices(id)) {
            out.add(String.valueOf(r.get("dueDate")));
        }
        return out;
    }

    private static List<String> list(String... v) {
        return Arrays.asList(v);
    }

    private BigDecimal invoiceSum(int id) throws Exception {
        BigDecimal sum = new BigDecimal("0.00");
        for (Map<String, Object> r : f.invoices(id)) {
            sum = sum.add((BigDecimal) r.get("amountDue"));
        }
        return sum;
    }

    // ------------------------------------------------------------------ invoice schedule

    @Test
    public void theAnnualPlanMakesOneInvoiceForTheWholePremiumDueOnTheEffectiveDate() throws Exception {
        int id = f.billedPolicy("ANNUAL", "1234.57", 12);
        assertEquals(list("1234.57"), amounts(id));
        assertEquals(list("2026-06-01"), dues(id));
        Map<String, Object> inv = f.invoices(id).get(0);
        assertEquals("OPEN", inv.get("statusCode"));
        assertEquals(1, PolicyFixture.intOf(inv.get("installmentNo")));
        PolicyFixture.assertMoney("0.00", inv.get("amountPaid"));
        PolicyFixture.assertMoney("0.00", inv.get("lateFeeAmt"));
        assertTrue(String.valueOf(inv.get("invoiceNo")).startsWith("IN"));
    }

    @Test
    public void theDownPaymentRoundsHalfUpAndTheLastSemiAnnualInstallmentAbsorbsTheRest() throws Exception {
        // 1000.01 x 50 percent = 500.005, which rounds half up to 500.01 (half even would give 500.00).
        int id = f.billedPolicy("SEMI", "1000.01", 12);
        assertEquals(list("500.01", "500.00"), amounts(id));
        assertEquals(list("2026-06-01", "2026-12-01"), dues(id));
        PolicyFixture.assertMoney("1000.01", invoiceSum(id));
    }

    @Test
    public void theQuarterlyPlanSplitsTheRemainderEvenlyAndTheLastInstallmentAbsorbsTheRounding() throws Exception {
        // 1000.02 x 25 percent = 250.005 -> 250.01; the remainder 750.01 over 3 is 250.0033 -> 250.00 each, last 250.01.
        int id = f.billedPolicy("QUARTER", "1000.02", 12);
        assertEquals(list("250.01", "250.00", "250.00", "250.01"), amounts(id));
        assertEquals(list("2026-06-01", "2026-09-01", "2026-12-01", "2027-03-01"), dues(id));
        PolicyFixture.assertMoney("1000.02", invoiceSum(id));
    }

    @Test
    public void theTenInstallmentPlanLastInstallmentTakesTheRoundingAndTheDueDatesAreSpreadOverTheTerm() throws Exception {
        // 1000.00 x 20 percent = 200.00; 800.00 over 9 is 88.888 -> 88.89 for eight installments, 88.88 for the last.
        int id = f.billedPolicy("MONTH10", "1000.00", 12);
        assertEquals(list("200.00", "88.89", "88.89", "88.89", "88.89", "88.89", "88.89", "88.89", "88.89", "88.88"),
                amounts(id));
        assertEquals(list("2026-06-01", "2026-07-01", "2026-08-01", "2026-10-01", "2026-11-01", "2026-12-01",
                "2027-01-01", "2027-02-01", "2027-04-01", "2027-05-01"), dues(id));
        PolicyFixture.assertMoney("1000.00", invoiceSum(id));
    }

    @Test
    public void aSixMonthTermSpreadsTheInstallmentsOverSixMonths() throws Exception {
        int semi = f.billedPolicy("SEMI", "1000.00", 6);
        assertEquals(list("500.00", "500.00"), amounts(semi));
        assertEquals(list("2026-06-01", "2026-09-01"), dues(semi));
        int quarter = f.billedPolicy("QUARTER", "1000.00", 6);
        assertEquals(list("250.00", "250.00", "250.00", "250.00"), amounts(quarter));
        assertEquals(list("2026-06-01", "2026-08-01", "2026-09-01", "2026-11-01"), dues(quarter));
    }

    @Test
    public void everyPlanBillsExactlyTheRatedTotalInTheRightNumberOfOpenInstallments() throws Exception {
        String[] plans = { "ANNUAL", "SEMI", "QUARTER", "MONTH10" };
        int[] counts = { 1, 2, 4, 10 };
        int[] downPct = { 100, 50, 25, 20 };
        for (int i = 0; i < plans.length; i++) {
            int id = f.billedPolicy(plans[i], null, 12);
            BigDecimal total = (BigDecimal) f.scalar("SELECT TOTAL_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(id));
            List<Map<String, Object>> invoices = f.invoices(id);
            assertEquals(plans[i], counts[i], invoices.size());
            assertEquals(plans[i], 0, total.compareTo(invoiceSum(id)));
            BigDecimal expectedDown = total.multiply(new BigDecimal(downPct[i])).divide(new BigDecimal("100"), 2,
                    RoundingMode.HALF_UP);
            assertEquals(plans[i], 0, expectedDown.compareTo((BigDecimal) invoices.get(0).get("amountDue")));
            Set<Object> numbers = new HashSet<Object>();
            for (int k = 0; k < invoices.size(); k++) {
                Map<String, Object> inv = invoices.get(k);
                assertEquals(k + 1, PolicyFixture.intOf(inv.get("installmentNo")));
                assertEquals("OPEN", inv.get("statusCode"));
                assertEquals(0, ((BigDecimal) inv.get("amountPaid")).signum());
                assertEquals(0, ((BigDecimal) inv.get("lateFeeAmt")).signum());
                assertEquals(2, ((BigDecimal) inv.get("amountDue")).scale());
                assertTrue(((BigDecimal) inv.get("amountDue")).signum() > 0);
                numbers.add(inv.get("invoiceNo"));
            }
            assertEquals("invoice numbers are unique", invoices.size(), numbers.size());
        }
    }

    @Test
    public void aPlanWithNoDownPaymentStartsItsFirstInstallmentPaidAndPaymentsSkipIt() throws Exception {
        f.ok("bill1", "billing", "planSave", "planCode", "NODOWN3", "planName", "No down payment", "installments",
                n(3), "downPaymentPct", "0.00", "lateFeeAmt", "5.00");
        int id = f.billedPolicy("NODOWN3", "1000.00", 12);
        assertEquals(list("0.00", "500.00", "500.00"), amounts(id));
        assertEquals(list("2026-06-01", "2026-10-01", "2027-02-01"), dues(id));
        assertEquals("PAID", f.invoices(id).get(0).get("statusCode"));
        assertEquals("OPEN", f.invoices(id).get(1).get("statusCode"));

        Map<String, Object> paid = f.pay(id, "300.00");
        List<Object> allocations = PolicyFixture.list(paid.get("allocations"));
        assertEquals(1, allocations.size());
        assertEquals(2, PolicyFixture.intOf(f.invoices(id).get(1).get("installmentNo")));
        PolicyFixture.assertMoney("300.00", f.invoices(id).get(1).get("amountPaid"));
        assertEquals("PARTIAL", f.invoices(id).get(1).get("statusCode"));
        PolicyFixture.assertMoney("0.00", f.invoices(id).get(0).get("amountPaid"));
    }

    @Test
    public void theScheduleWritesOneAuditRowWithTheInstallmentCount() throws Exception {
        int id = f.billedPolicy("QUARTER", "800.00", 12);
        assertEquals(1, f.auditFor("billing/schedule", "SUCCESS", id));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/schedule' AND ENTITY_TYPE = "
                + "'POLICY' AND ENTITY_ID = ? AND DETAIL = '4 installments'", String.valueOf(id)));
    }

    @Test
    public void theScheduleOfAnUnknownPolicyIsRefusedAndWritesNothing() throws Exception {
        long before = f.count("SELECT COUNT(*) FROM INVOICE");
        Connection c = f.open();
        try {
            Ctx ctx = f.ctx(c, "bill1");
            try {
                BillingService.generateInvoices(ctx, 987654);
                fail("an unknown policy must be refused");
            } catch (ApiException ex) {
                assertEquals("E_NOT_FOUND", ex.getCode());
                assertEquals("Policy was not found.", ex.getMessage());
            }
        } finally {
            Db.rollbackQuietly(c);
            Db.closeQuietly(c);
        }
        assertEquals(before, f.count("SELECT COUNT(*) FROM INVOICE"));
    }

    // ------------------------------------------------------------------ commission

    @Test
    public void newBusinessCommissionIsTheScheduledRateOnTheBasePremiumAndIsAudited() throws Exception {
        int id = f.freshActivePolicy();
        List<Map<String, Object>> rows = f.rows("SELECT * FROM COMMISSION_TXN WHERE POLICY_ID = ?", n(id));
        assertEquals(1, rows.size());
        Map<String, Object> row = rows.get(0);
        BigDecimal base = (BigDecimal) f.scalar("SELECT BASE_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(id));
        BigDecimal expected = base.multiply(new BigDecimal("0.12")).setScale(2, RoundingMode.HALF_UP);
        assertEquals("NEW", row.get("txnType"));
        assertEquals(f.agentId, PolicyFixture.intOf(row.get("agentId")));
        PolicyFixture.assertMoney(base.toPlainString(), row.get("basisAmt"));
        PolicyFixture.assertMoney(expected.toPlainString(), row.get("commissionAmt"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'comm/record' AND ENTITY_ID = ? AND "
                + "DETAIL = ?", String.valueOf(id), "NEW commission " + expected.toPlainString()));
    }

    @Test
    public void everyPolicyTypeAndTransactionUsesItsOwnScheduledRate() throws Exception {
        String[][] matrix = { { "HO3", "NEW", "0.12" }, { "HO3", "RENEWAL", "0.08" }, { "HO5", "NEW", "0.13" },
                { "HO5", "RENEWAL", "0.09" }, { "HO6", "NEW", "0.10" }, { "HO6", "RENEWAL", "0.07" },
                { "DP3", "NEW", "0.11" }, { "DP3", "RENEWAL", "0.08" } };
        int id = f.freshActivePolicy();
        BigDecimal base = (BigDecimal) f.scalar("SELECT BASE_PREMIUM FROM POLICY WHERE POLICY_ID = ?", n(id));
        Connection c = f.open();
        try {
            Ctx ctx = f.ctx(c, "bill1");
            for (int i = 0; i < matrix.length; i++) {
                Sql.update(c, "UPDATE POLICY SET POLICY_TYPE = ? WHERE POLICY_ID = ?", matrix[i][0], n(id));
                BillingService.recordCommission(ctx, id, matrix[i][1]);
            }
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        List<Map<String, Object>> rows = f.rows("SELECT * FROM COMMISSION_TXN WHERE POLICY_ID = ? ORDER BY COMMISSION_ID",
                n(id));
        assertEquals(1 + matrix.length, rows.size());
        for (int i = 0; i < matrix.length; i++) {
            Map<String, Object> row = rows.get(i + 1);
            String label = matrix[i][0] + " " + matrix[i][1];
            assertEquals(label, matrix[i][1], row.get("txnType"));
            BigDecimal expected = base.multiply(new BigDecimal(matrix[i][2])).setScale(2, RoundingMode.HALF_UP);
            PolicyFixture.assertMoney(expected.toPlainString(), row.get("commissionAmt"));
        }
    }

    @Test
    public void commissionRoundsHalfUpToTwoDecimals() throws Exception {
        int id = f.freshActivePolicy();
        Connection c = f.open();
        try {
            Ctx ctx = f.ctx(c, "bill1");
            Sql.update(c, "UPDATE POLICY SET POLICY_TYPE = 'HO6', BASE_PREMIUM = ? WHERE POLICY_ID = ?",
                    new BigDecimal("1000.25"), n(id));
            BillingService.recordCommission(ctx, id, "NEW");
            Sql.update(c, "UPDATE POLICY SET BASE_PREMIUM = ? WHERE POLICY_ID = ?", new BigDecimal("1000.24"), n(id));
            BillingService.recordCommission(ctx, id, "NEW");
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
        List<Map<String, Object>> rows = f.rows("SELECT * FROM COMMISSION_TXN WHERE POLICY_ID = ? ORDER BY COMMISSION_ID",
                n(id));
        // 1000.25 x 0.10 = 100.025 rounds half up to 100.03; 1000.24 x 0.10 = 100.024 rounds to 100.02.
        PolicyFixture.assertMoney("100.03", rows.get(1).get("commissionAmt"));
        PolicyFixture.assertMoney("100.02", rows.get(2).get("commissionAmt"));
    }

    @Test
    public void aMissingCommissionScheduleOrPolicyIsRefusedAndWritesNothing() throws Exception {
        int id = f.freshActivePolicy();
        f.exec("DELETE FROM COMMISSION_SCHEDULE WHERE POLICY_TYPE = 'DP3' AND TXN_TYPE = 'RENEWAL'");
        try {
            f.exec("UPDATE POLICY SET POLICY_TYPE = 'DP3' WHERE POLICY_ID = ?", n(id));
            Connection c = f.open();
            try {
                Ctx ctx = f.ctx(c, "bill1");
                try {
                    BillingService.recordCommission(ctx, id, "RENEWAL");
                    fail("a policy type without a scheduled rate must be refused");
                } catch (ApiException ex) {
                    assertEquals("E_VALIDATION", ex.getCode());
                    assertEquals("No commission is scheduled for this policy type and transaction.", ex.getMessage());
                }
                try {
                    BillingService.recordCommission(ctx, 987654, "NEW");
                    fail("an unknown policy must be refused");
                } catch (ApiException ex) {
                    assertEquals("E_NOT_FOUND", ex.getCode());
                }
            } finally {
                Db.rollbackQuietly(c);
                Db.closeQuietly(c);
            }
            assertEquals(1, f.count("SELECT COUNT(*) FROM COMMISSION_TXN WHERE POLICY_ID = ?", n(id)));
        } finally {
            f.exec("INSERT INTO COMMISSION_SCHEDULE (POLICY_TYPE, TXN_TYPE, RATE_PCT) VALUES ('DP3', 'RENEWAL', 0.0800)");
        }
    }

    // ------------------------------------------------------------------ account summary

    @Test
    public void theAccountOfAnUnpaidPolicyShowsBilledBalanceAndNextDue() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        Map<String, Object> d = f.ok("bill1", "billing", "account", "policyId", n(id));
        PolicyFixture.assertMoney("1000.00", d.get("billed"));
        PolicyFixture.assertMoney("0.00", d.get("paid"));
        PolicyFixture.assertMoney("1000.00", d.get("balance"));
        assertEquals("2026-06-01", d.get("nextDue"));
        assertEquals(2, PolicyFixture.list(d.get("invoices")).size());
        assertEquals(0, PolicyFixture.list(d.get("payments")).size());
        assertEquals(0, PolicyFixture.list(d.get("refunds")).size());
        Map<String, Object> policy = PolicyFixture.map(d.get("policy"));
        assertEquals(f.policyNo(id), policy.get("policyNo"));
        assertEquals("ACTIVE", policy.get("statusCode"));
        assertEquals("SEMI", policy.get("paymentPlanCode"));
        PolicyFixture.assertMoney("1000.00", policy.get("totalPremium"));
    }

    @Test
    public void theNextDueMovesOnAsInvoicesArePaidAndIsEmptyWhenNothingIsOpen() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        f.pay(id, "500.00");
        Map<String, Object> d = f.ok("agent1", "billing", "account", "policyId", n(id));
        assertEquals("2026-12-01", d.get("nextDue"));
        PolicyFixture.assertMoney("500.00", d.get("paid"));
        PolicyFixture.assertMoney("500.00", d.get("balance"));
        f.pay(id, "500.00");
        Map<String, Object> done = f.ok("aud1", "billing", "account", "policyId", n(id));
        assertNull(done.get("nextDue"));
        PolicyFixture.assertMoney("0.00", done.get("balance"));
        PolicyFixture.assertMoney("1000.00", done.get("paid"));
    }

    @Test
    public void theAccountCountsLateFeesAndSkipsVoidInvoices() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        f.exec("UPDATE INVOICE SET LATE_FEE_AMT = 15.00 WHERE POLICY_ID = ? AND INSTALLMENT_NO = 1", n(id));
        Map<String, Object> withFee = f.ok("bill1", "billing", "account", "policyId", n(id));
        PolicyFixture.assertMoney("1015.00", withFee.get("billed"));
        PolicyFixture.assertMoney("1015.00", withFee.get("balance"));
        f.exec("UPDATE INVOICE SET STATUS_CODE = 'VOID' WHERE POLICY_ID = ? AND INSTALLMENT_NO = 2", n(id));
        Map<String, Object> voided = f.ok("bill1", "billing", "account", "policyId", n(id));
        PolicyFixture.assertMoney("515.00", voided.get("billed"));
        assertEquals("2026-06-01", voided.get("nextDue"));
    }

    @Test
    public void theAccountNeedsAPolicyAndTheViewPermission() throws Exception {
        int id = f.billedPolicy("ANNUAL", "500.00", 12);
        Map<String, Object> unknown = f.call("bill1", "billing", "account", "policyId", n(987654));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(unknown));
        assertEquals("Policy was not found.", PolicyFixture.message(unknown));
        assertTrue(PolicyFixture.fieldsOf(f.call("bill1", "billing", "account")).containsKey("policyId"));
        assertTrue(PolicyFixture.fieldsOf(f.call("bill1", "billing", "account", "policyId", n(0))).containsKey("policyId"));
        Map<String, Object> denied = f.call("adj1", "billing", "account", "policyId", n(id));
        assertEquals("E_DENIED", PolicyFixture.code(denied));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/account' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'adj1' AND DETAIL = 'missing permission BILLING_VIEW'") >= 1);
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("billing", "account", "{\"policyId\":" + id + "}", null)));
    }

    // ------------------------------------------------------------------ overdue invoices

    private Map<String, Object> overdueRowOf(int policyId) throws Exception {
        Connection c = f.open();
        try {
            Ctx ctx = f.ctx(c, "bill1");
            for (Map<String, Object> r : BillingService.overdueInvoices(ctx)) {
                if (((Number) r.get("policyId")).intValue() == policyId) {
                    return r;
                }
            }
            return null;
        } finally {
            Db.closeQuietly(c);
        }
    }

    @Test
    public void anInvoiceDueTodayIsNotOverdueButTheNextDayItIs() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        f.setDate(2026, 6, 1);
        assertNull("due today is not overdue", overdueRowOf(id));
        f.setDate(2026, 6, 2);
        Map<String, Object> row = overdueRowOf(id);
        assertNotNull(row);
        assertEquals(1, PolicyFixture.intOf(row.get("installmentNo")));
        assertEquals(1, PolicyFixture.intOf(row.get("daysPastDue")));
        PolicyFixture.assertMoney("500.00", row.get("balance"));
        assertEquals(f.policyNo(id), row.get("policyNo"));
    }

    @Test
    public void theOverdueBalanceFallsWithPaymentsAndTheInvoiceLeavesTheListWhenPaid() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        f.setDate(2026, 6, 11);
        f.pay(id, "200.00");
        Map<String, Object> row = overdueRowOf(id);
        assertNotNull(row);
        assertEquals("PARTIAL", row.get("statusCode"));
        assertEquals(10, PolicyFixture.intOf(row.get("daysPastDue")));
        PolicyFixture.assertMoney("300.00", row.get("balance"));
        f.pay(id, "300.00");
        assertNull(overdueRowOf(id));
    }

    @Test
    public void aVoidOrFullyPaidInvoiceIsNeverOverdue() throws Exception {
        int voided = f.billedPolicy("ANNUAL", "700.00", 12);
        int paid = f.billedPolicy("ANNUAL", "700.00", 12);
        f.pay(paid, "700.00");
        f.exec("UPDATE INVOICE SET STATUS_CODE = 'VOID' WHERE POLICY_ID = ?", n(voided));
        f.setDate(2026, 8, 1);
        assertNull(overdueRowOf(voided));
        assertNull(overdueRowOf(paid));
    }
}
