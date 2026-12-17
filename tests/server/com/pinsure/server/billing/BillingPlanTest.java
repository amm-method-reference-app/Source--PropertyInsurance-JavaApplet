package com.pinsure.server.billing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.pinsure.server.policy.PolicyFixture;

/**
 * billing/planSave (create and change a payment plan, its validation, audit and permission), the use of a new or
 * inactive plan when quoting, and the billing/invoices list with its filters.
 */
public class BillingPlanTest {
    private static PolicyFixture f;

    @BeforeClass
    public static void setUp() throws Exception {
        f = PolicyFixture.create("billplan");
        f.t.user("adj1", PolicyFixture.PW, false, "ADJUSTER");
    }

    @Before
    public void resetClock() {
        f.setDate(2026, 6, 1);
    }

    private static Integer n(int v) {
        return Integer.valueOf(v);
    }

    private Map<String, Object> save(String code, String name, int installments, String pct, String fee) {
        return f.call("bill1", "billing", "planSave", "planCode", code, "planName", name, "installments",
                n(installments), "downPaymentPct", pct, "lateFeeAmt", fee);
    }

    private Map<String, Object> planRow(String code) throws Exception {
        return f.row("SELECT * FROM PAYMENT_PLAN WHERE PLAN_CODE = ?", code);
    }

    private void assertDenied(String user, String module, String action, String permission, Object... kv)
            throws Exception {
        String label = module + "/" + action;
        long before = f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' AND "
                + "USERNAME = ? AND DETAIL = ?", label, user, "missing permission " + permission);
        Map<String, Object> env = f.call(user, module, action, kv);
        assertEquals(user + " " + label + ": " + env, "E_DENIED", PolicyFixture.code(env));
        assertEquals(before + 1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = ? AND OUTCOME = 'DENIED' "
                + "AND USERNAME = ? AND DETAIL = ?", label, user, "missing permission " + permission));
    }

    // ------------------------------------------------------------------ planSave

    @Test
    public void aNewPlanIsStoredActiveAndAudited() throws Exception {
        Map<String, Object> env = save("BIMONTH", "Every other month", 6, "25", "12.50");
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        Map<String, Object> row = PolicyFixture.data(env);
        assertEquals("BIMONTH", row.get("planCode"));
        assertEquals("Every other month", row.get("planName"));
        assertEquals(6, PolicyFixture.intOf(row.get("installments")));
        assertEquals("25.00", row.get("downPaymentPct"));
        assertEquals("12.50", row.get("lateFeeAmt"));
        assertEquals(1, PolicyFixture.intOf(row.get("activeFlag")));
        PolicyFixture.assertMoney("25.00", planRow("BIMONTH").get("downPaymentPct"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/planSave' AND OUTCOME = "
                + "'SUCCESS' AND ENTITY_TYPE = 'PAYMENT_PLAN' AND ENTITY_ID = 'BIMONTH' AND USERNAME = 'bill1' AND DETAIL = "
                + "'new plan 6 installments, down 25.00%, late fee 12.50'"));
    }

    @Test
    public void anExistingPlanIsChangedInPlaceAndCanBeSwitchedOff() throws Exception {
        save("CHANGEME", "Original", 4, "25.00", "10.00");
        Map<String, Object> env = f.call("bill2", "billing", "planSave", "planCode", "CHANGEME", "planName", "Renamed",
                "installments", n(3), "downPaymentPct", "30.5", "lateFeeAmt", "0", "activeFlag", Boolean.FALSE);
        assertEquals(String.valueOf(env), "OK", PolicyFixture.code(env));
        Map<String, Object> row = planRow("CHANGEME");
        assertEquals("Renamed", row.get("planName"));
        assertEquals(3, PolicyFixture.intOf(row.get("installments")));
        PolicyFixture.assertMoney("30.50", row.get("downPaymentPct"));
        PolicyFixture.assertMoney("0.00", row.get("lateFeeAmt"));
        assertEquals(0, PolicyFixture.intOf(row.get("activeFlag")));
        assertEquals(1, f.count("SELECT COUNT(*) FROM PAYMENT_PLAN WHERE PLAN_CODE = 'CHANGEME'"));
        assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/planSave' AND ENTITY_ID = "
                + "'CHANGEME' AND USERNAME = 'bill2' AND DETAIL = 'plan changed to 3 installments, down 30.50%, late fee "
                + "0.00, active 0'"));
        assertEquals(2, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'billing/planSave' AND ENTITY_ID = "
                + "'CHANGEME'"));
        Map<String, Object> back = f.call("bill1", "billing", "planSave", "planCode", "CHANGEME", "planName", "Renamed",
                "installments", n(3), "downPaymentPct", "30.50", "lateFeeAmt", "0.00");
        assertEquals(1, PolicyFixture.intOf(PolicyFixture.data(back).get("activeFlag")));
    }

    @Test
    public void aNewPlanCanBeQuotedAndBilledByItsInstallments() throws Exception {
        save("MONTH12", "Twelve payments", 12, "10.00", "8.00");
        int id = f.billedPolicy("MONTH12", "1000.00", 12);
        List<Map<String, Object>> invoices = f.invoices(id);
        assertEquals(12, invoices.size());
        assertEquals("100.00", ((BigDecimal) invoices.get(0).get("amountDue")).toPlainString());
        assertEquals("81.82", ((BigDecimal) invoices.get(1).get("amountDue")).toPlainString());
        assertEquals("81.82", ((BigDecimal) invoices.get(10).get("amountDue")).toPlainString());
        assertEquals("81.80", ((BigDecimal) invoices.get(11).get("amountDue")).toPlainString());
        BigDecimal sum = new BigDecimal("0.00");
        for (int i = 0; i < invoices.size(); i++) {
            sum = sum.add((BigDecimal) invoices.get(i).get("amountDue"));
            assertEquals(i, f.count("SELECT COUNT(*) FROM INVOICE WHERE POLICY_ID = ? AND DUE_DATE < ?", n(id),
                    invoices.get(i).get("dueDate")));
        }
        assertEquals("1000.00", sum.toPlainString());
        assertEquals("2027-05-01", String.valueOf(invoices.get(11).get("dueDate")));
    }

    @Test
    public void aPlanSwitchedOffCannotBeQuotedButOtherPlansStillCan() throws Exception {
        save("RETIRED", "Retired plan", 2, "50.00", "5.00");
        assertEquals("OK", PolicyFixture.code(f.call("bill1", "billing", "planSave", "planCode", "RETIRED", "planName",
                "Retired plan", "installments", n(2), "downPaymentPct", "50.00", "lateFeeAmt", "5.00", "activeFlag",
                Boolean.FALSE)));
        Map<String, Object> body = f.freshQuoteBody();
        body.put("paymentPlanCode", "RETIRED");
        Map<String, Object> env = f.callMap("agent1", "policy", "quote", body);
        assertEquals("E_VALIDATION", PolicyFixture.code(env));
        assertEquals("Payment plan is not available.", PolicyFixture.fieldsOf(env).get("paymentPlanCode"));
        body.put("paymentPlanCode", "SEMI");
        assertEquals("OK", PolicyFixture.code(f.callMap("agent1", "policy", "quote", body)));
    }

    @Test
    public void everyRequiredPlanFieldIsNamedWhenMissing() throws Exception {
        Map<String, Object> fields = PolicyFixture.fieldsOf(f.call("bill1", "billing", "planSave"));
        assertEquals("Required", fields.get("planCode"));
        assertEquals("Required", fields.get("planName"));
        assertEquals("Required", fields.get("installments"));
        assertEquals("Required", fields.get("downPaymentPct"));
        assertEquals("Required", fields.get("lateFeeAmt"));
    }

    @Test
    public void thePlanCodeAndNameFollowTheirFormatAndLength() throws Exception {
        assertEquals("Use capital letters, digits and underscore only",
                PolicyFixture.fieldsOf(save("lower", "Plan", 2, "50", "1")).get("planCode"));
        assertEquals("Use capital letters, digits and underscore only",
                PolicyFixture.fieldsOf(save("A B", "Plan", 2, "50", "1")).get("planCode"));
        assertEquals("Use capital letters, digits and underscore only",
                PolicyFixture.fieldsOf(save("A;DROP", "Plan", 2, "50", "1")).get("planCode"));
        assertEquals("At most 10 characters", PolicyFixture.fieldsOf(save("ABCDEFGHIJK", "Plan", 2, "50", "1")).get("planCode"));
        assertEquals("At most 60 characters",
                PolicyFixture.fieldsOf(save("LONGNAME", PolicyFixture.repeat('n', 61), 2, "50", "1")).get("planName"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM PAYMENT_PLAN WHERE PLAN_CODE IN ('lower', 'A B', 'A;DROP', 'LONGNAME')"));
        assertEquals("OK", PolicyFixture.code(save("ABCDEFGHIJ", PolicyFixture.repeat('n', 60), 2, "50", "1")));
        assertEquals("OK", PolicyFixture.code(save("UNDER_9", "Underscore and digit", 2, "50", "1")));
    }

    @Test
    public void theInstallmentCountAndAmountsStayInsideTheirRanges() throws Exception {
        assertEquals("Must be between 1 and 12", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 0, "100", "1")).get("installments"));
        assertEquals("Must be between 1 and 12", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 13, "50", "1")).get("installments"));
        assertEquals("Must be at most 100.00", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 2, "100.01", "1")).get("downPaymentPct"));
        assertEquals("Must be at least 0", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 2, "-0.01", "1")).get("downPaymentPct"));
        assertEquals("Amount with at most 2 decimals expected",
                PolicyFixture.fieldsOf(save("RANGE1", "Plan", 2, "33.333", "1")).get("downPaymentPct"));
        assertEquals("Must be at most 1000.00", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 2, "50", "1000.01")).get("lateFeeAmt"));
        assertEquals("Must be at least 0", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 2, "50", "-1")).get("lateFeeAmt"));
        assertEquals("Amount with at most 2 decimals expected", PolicyFixture.fieldsOf(save("RANGE1", "Plan", 2, "50", "x")).get("lateFeeAmt"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM PAYMENT_PLAN WHERE PLAN_CODE = 'RANGE1'"));
        assertEquals("OK", PolicyFixture.code(save("RANGE1", "Plan", 12, "0", "1000.00")));
        assertEquals("OK", PolicyFixture.code(save("RANGE2", "Plan", 1, "100", "0")));
    }

    @Test
    public void aOneInstallmentPlanNeedsAFullDownPaymentAndAnInstallmentPlanDoesNot() throws Exception {
        assertEquals("A one-installment plan needs a 100 percent down payment",
                PolicyFixture.fieldsOf(save("ONEPART", "Plan", 1, "99.99", "0")).get("downPaymentPct"));
        assertEquals("Must be less than 100 when there is more than one installment",
                PolicyFixture.fieldsOf(save("MANYFULL", "Plan", 2, "100", "0")).get("downPaymentPct"));
        assertEquals("Must be less than 100 when there is more than one installment",
                PolicyFixture.fieldsOf(save("MANYFULL", "Plan", 12, "100.00", "0")).get("downPaymentPct"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM PAYMENT_PLAN WHERE PLAN_CODE IN ('ONEPART', 'MANYFULL')"));
        assertEquals("OK", PolicyFixture.code(save("MANYFULL", "Plan", 2, "99.99", "0")));
    }

    @Test
    public void aRefusedPlanSaveLeavesTheExistingPlanAndTheAuditTrailAlone() throws Exception {
        save("KEEPME", "Keep me", 4, "25.00", "10.00");
        long audits = f.auditCount("billing/planSave", "SUCCESS");
        assertEquals("E_VALIDATION", PolicyFixture.code(save("KEEPME", "Broken", 4, "100", "10.00")));
        assertEquals("Keep me", planRow("KEEPME").get("planName"));
        assertEquals(4, PolicyFixture.intOf(planRow("KEEPME").get("installments")));
        assertEquals(audits, f.auditCount("billing/planSave", "SUCCESS"));
    }

    @Test
    public void onlyAUserWithTheApprovePermissionMaySaveAPlan() throws Exception {
        String[] users = { "agent1", "uw1", "aud1", "adj1" };
        for (int i = 0; i < users.length; i++) {
            assertDenied(users[i], "billing", "planSave", "BILLING_APPROVE", "planCode", "DENIED1", "planName", "Plan",
                    "installments", n(2), "downPaymentPct", "50", "lateFeeAmt", "1");
        }
        assertEquals(0, f.count("SELECT COUNT(*) FROM PAYMENT_PLAN WHERE PLAN_CODE = 'DENIED1'"));
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("billing", "planSave", "{\"planCode\":\"DENIED1\"}", null)));
    }

    // ------------------------------------------------------------------ invoices list

    private List<Object> invoiceRows(Object... kv) {
        return PolicyFixture.list(f.ok("bill1", "billing", "invoices", kv).get("rows"));
    }

    @Test
    public void theInvoiceListShowsThePolicyCustomerAndAmountsInDueOrder() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        List<Object> rows = invoiceRows("policyNo", f.policyNo(id));
        assertEquals(2, rows.size());
        Map<String, Object> first = PolicyFixture.map(rows.get(0));
        Map<String, Object> second = PolicyFixture.map(rows.get(1));
        assertEquals(f.policyNo(id), first.get("policyNo"));
        assertEquals(id, PolicyFixture.intOf(first.get("policyId")));
        assertEquals(1, PolicyFixture.intOf(first.get("installmentNo")));
        assertEquals(2, PolicyFixture.intOf(second.get("installmentNo")));
        assertEquals("2026-06-01", first.get("dueDate"));
        assertEquals("2026-12-01", second.get("dueDate"));
        assertEquals("500.00", first.get("amountDue"));
        assertEquals("0.00", first.get("amountPaid"));
        assertEquals("0.00", first.get("lateFeeAmt"));
        assertEquals("OPEN", first.get("statusCode"));
        assertTrue(String.valueOf(first.get("customerName")).startsWith("Pat Fresh"));
        assertTrue(String.valueOf(first.get("invoiceNo")).startsWith("IN"));
    }

    @Test
    public void theInvoiceListFiltersByStatusAndPolicyNumberPrefixIgnoringCase() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        f.pay(id, "500.00");
        String no = f.policyNo(id);
        assertEquals(1, invoiceRows("policyNo", no, "status", "PAID").size());
        assertEquals(1, invoiceRows("policyNo", no, "status", "OPEN").size());
        assertEquals(0, invoiceRows("policyNo", no, "status", "PARTIAL").size());
        assertEquals(0, invoiceRows("policyNo", no, "status", "VOID").size());
        assertEquals(2, invoiceRows("policyNo", no.toLowerCase()).size());
        assertTrue(invoiceRows("policyNo", no.substring(0, no.length() - 1)).size() >= 2);
        List<Object> paid = invoiceRows("policyNo", no, "status", "PAID");
        assertEquals(1, PolicyFixture.intOf(PolicyFixture.map(paid.get(0)).get("installmentNo")));
    }

    @Test
    public void thePolicyNumberFilterIsAPrefixAndWildcardCharactersAreTakenLiterally() throws Exception {
        f.billedPolicy("ANNUAL", "700.00", 12);
        assertEquals(0, invoiceRows("policyNo", "%").size());
        assertEquals(0, invoiceRows("policyNo", "_").size());
        assertEquals(0, invoiceRows("policyNo", "PL%' OR '1'='1").size());
        assertEquals(0, invoiceRows("policyNo", "ZZ").size());
        assertTrue(invoiceRows("policyNo", "PL").size() >= 1);
        assertEquals("At most 20 characters", PolicyFixture.fieldsOf(f.call("bill1", "billing", "invoices", "policyNo",
                PolicyFixture.repeat('P', 21))).get("policyNo"));
    }

    @Test
    public void overdueOnlyListsOpenInvoicesPastDueAndNotThoseDueToday() throws Exception {
        int id = f.billedPolicy("SEMI", "1000.00", 12);
        String no = f.policyNo(id);
        f.setDate(2026, 6, 1);
        assertEquals(0, invoiceRows("policyNo", no, "overdueOnly", Boolean.TRUE).size());
        f.setDate(2026, 6, 2);
        List<Object> late = invoiceRows("policyNo", no, "overdueOnly", Boolean.TRUE);
        assertEquals(1, late.size());
        assertEquals(1, PolicyFixture.intOf(PolicyFixture.map(late.get(0)).get("installmentNo")));
        f.pay(id, "500.00");
        assertEquals(0, invoiceRows("policyNo", no, "overdueOnly", Boolean.TRUE).size());
        f.setDate(2026, 12, 2);
        List<Object> later = invoiceRows("policyNo", no, "overdueOnly", Boolean.TRUE);
        assertEquals(1, later.size());
        assertEquals(2, PolicyFixture.intOf(PolicyFixture.map(later.get(0)).get("installmentNo")));
        assertEquals(2, invoiceRows("policyNo", no).size());
    }

    @Test
    public void theInvoiceListHonoursTheLimitAndRefusesABadStatus() throws Exception {
        int id = f.billedPolicy("QUARTER", "1000.00", 12);
        Map<String, Object> d = f.ok("bill1", "billing", "invoices", "policyNo", f.policyNo(id), "limit", n(3));
        assertEquals(3, PolicyFixture.list(d.get("rows")).size());
        assertEquals(Boolean.TRUE, d.get("truncated"));
        assertEquals(3, PolicyFixture.intOf(d.get("count")));
        Map<String, Object> all = f.ok("bill1", "billing", "invoices", "policyNo", f.policyNo(id), "limit", n(4));
        assertEquals(Boolean.FALSE, all.get("truncated"));
        assertEquals("Not an allowed value",
                PolicyFixture.fieldsOf(f.call("bill1", "billing", "invoices", "status", "LATE")).get("status"));
    }

    @Test
    public void theInvoiceListNeedsTheViewPermissionAndASession() throws Exception {
        assertEquals("OK", PolicyFixture.code(f.call("agent1", "billing", "invoices")));
        assertEquals("OK", PolicyFixture.code(f.call("aud1", "billing", "invoices")));
        assertEquals("OK", PolicyFixture.code(f.call("uw1", "billing", "invoices")));
        assertDenied("adj1", "billing", "invoices", "BILLING_VIEW");
        assertEquals("E_AUTH", PolicyFixture.code(f.t.call("billing", "invoices", "{}", null)));
    }

    @Test
    public void anUnknownBillingActionIsNotFound() throws Exception {
        Map<String, Object> env = f.call("bill1", "billing", "writeOff", "policyId", n(1));
        assertEquals("E_NOT_FOUND", PolicyFixture.code(env));
        Map<String, Object> comm = f.call("bill1", "comm", "pay");
        assertEquals("E_NOT_FOUND", PolicyFixture.code(comm));
    }
}
