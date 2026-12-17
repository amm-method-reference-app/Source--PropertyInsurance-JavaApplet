package com.pinsure.server.reins;

import static com.pinsure.server.claim.ClaimFixture.fields;
import static com.pinsure.server.claim.ClaimFixture.httpStatus;
import static com.pinsure.server.claim.ClaimFixture.id;
import static com.pinsure.server.claim.ClaimFixture.list;
import static com.pinsure.server.claim.ClaimFixture.map;
import static com.pinsure.server.claim.ClaimFixture.message;
import static com.pinsure.server.claim.ClaimFixture.ok;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.pinsure.server.TestEnv;
import com.pinsure.server.claim.ClaimFixture;

/** The reins/* actions: treaty maintenance, listings, premium cession of one policy, the summary, permissions, audit. */
public class ReinsModuleTest {
    private ClaimFixture f;

    @Before
    public void setUp() throws Exception {
        f = ClaimFixture.create("reinsmodule");
    }

    private Map<String, Object> save(String user, String no, String type, String pct) {
        return f.call(user, "reins", "treatySave", "treatyNo", no, "treatyName", "Synthetic treaty " + no, "treatyType",
                type, "reinsurerName", "Sample Re (synthetic)", "effectiveDate", "2026-01-01", "expirationDate",
                "2027-12-31", "cessionPct", pct, "retentionAmt", "1000.00", "treatyLimit", "250000.00");
    }

    /** A valid save with one field replaced by a bad value; returns the failed envelope. */
    private Map<String, Object> saveWith(String field, Object value) {
        Object[] kv = {"treatyNo", "TR-OK-01", "treatyName", "Synthetic treaty", "treatyType", "QUOTA_SHARE",
            "reinsurerName", "Sample Re (synthetic)", "effectiveDate", "2026-01-01", "expirationDate", "2027-12-31",
            "cessionPct", "0.2500", "retentionAmt", "1000.00", "treatyLimit", "250000.00"};
        boolean replaced = false;
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i].equals(field)) {
                kv[i + 1] = value;
                replaced = true;
            }
        }
        if (!replaced) { // an optional field such as statusCode is added to the body
            Object[] more = new Object[kv.length + 2];
            System.arraycopy(kv, 0, more, 0, kv.length);
            more[kv.length] = field;
            more[kv.length + 1] = value;
            kv = more;
        }
        return f.call("uw1", "reins", "treatySave", kv);
    }

    private void assertFieldError(String field, Object value, String expected) throws Exception {
        long treaties = f.count("SELECT COUNT(*) FROM TREATY");
        Map<String, Object> e = saveWith(field, value);
        String label = field + "=" + value;
        assertEquals(label, "E_VALIDATION", TestEnv.codeOf(e));
        assertEquals(label, 400, httpStatus(e));
        assertEquals(label, "Please correct the highlighted fields.", message(e));
        assertEquals(label, expected, fields(e).get(field));
        assertEquals(label, 1, fields(e).size());
        assertEquals(label, treaties, f.count("SELECT COUNT(*) FROM TREATY"));
    }

    // ------------------------------------------------------------------ treatySave

    @Test
    public void aNewTreatyIsSavedAndReturned() throws Exception {
        Map<String, Object> data = ok(save("uw1", "TR-QS-NEW", "QUOTA_SHARE", "0.2500"));
        assertEquals("TR-QS-NEW", data.get("treatyNo"));
        assertEquals("Synthetic treaty TR-QS-NEW", data.get("treatyName"));
        assertEquals("QUOTA_SHARE", data.get("treatyType"));
        assertEquals("Sample Re (synthetic)", data.get("reinsurerName"));
        assertEquals("2026-01-01", data.get("effectiveDate"));
        assertEquals("2027-12-31", data.get("expirationDate"));
        assertEquals("0.2500", data.get("cessionPct"));
        assertEquals("1000.00", data.get("retentionAmt"));
        assertEquals("250000.00", data.get("treatyLimit"));
        assertEquals("ACTIVE", data.get("statusCode"));
        assertEquals(4, f.count("SELECT COUNT(*) FROM TREATY"));
        // the audit row names the treaty and holds no secrets
        int treatyId = id(data.get("treatyId"));
        assertEquals(1, f.auditCount("reins/treatySave", "SUCCESS", "TREATY", Integer.valueOf(treatyId)));
        Map<String, Object> audit = f.row("SELECT USERNAME, DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'reins/treatySave'");
        assertEquals("uw1", audit.get("username"));
        assertTrue((String) audit.get("detail"), ((String) audit.get("detail")).contains("TR-QS-NEW"));
    }

    @Test
    public void theCessionPercentKeepsFourDecimalsAndAcceptsTheBounds() throws Exception {
        assertEquals("0.3333", ok(save("uw1", "TR-P-1", "QUOTA_SHARE", "0.3333")).get("cessionPct"));
        assertEquals("0.0000", ok(save("uw1", "TR-P-2", "QUOTA_SHARE", "0")).get("cessionPct"));
        assertEquals("1.0000", ok(save("uw1", "TR-P-3", "SURPLUS", "1")).get("cessionPct"));
        assertEquals("0.5000", ok(save("uw1", "TR-P-4", "XOL", "0.5")).get("cessionPct"));
        assertEquals("0.0200", ok(save("uw1", "TR-P-5", "XOL", "0.02")).get("cessionPct"));
        assertEquals("0.1200", ok(save("uw1", "TR-P-6", "XOL", "0.120000")).get("cessionPct"));
    }

    @Test
    public void savingAnExistingTreatyNumberUpdatesItInPlace() throws Exception {
        Map<String, Object> first = ok(save("uw1", "TR-UPS-01", "QUOTA_SHARE", "0.2000"));
        long treaties = f.count("SELECT COUNT(*) FROM TREATY");
        Map<String, Object> second = ok(f.call("uw1", "reins", "treatySave", "treatyNo", "TR-UPS-01", "treatyName",
                "Renamed treaty", "treatyType", "XOL", "reinsurerName", "Other Re (synthetic)", "effectiveDate",
                "2026-02-01", "expirationDate", "2028-01-31", "cessionPct", "0.0500", "retentionAmt", "5000.00",
                "treatyLimit", "900000.00", "statusCode", "EXPIRED"));
        assertEquals(first.get("treatyId"), second.get("treatyId"));
        assertEquals(treaties, f.count("SELECT COUNT(*) FROM TREATY"));
        assertEquals("Renamed treaty", second.get("treatyName"));
        assertEquals("XOL", second.get("treatyType"));
        assertEquals("0.0500", second.get("cessionPct"));
        assertEquals("5000.00", second.get("retentionAmt"));
        assertEquals("900000.00", second.get("treatyLimit"));
        assertEquals("2026-02-01", second.get("effectiveDate"));
        assertEquals("EXPIRED", second.get("statusCode"));
        assertEquals(2, f.auditCount("reins/treatySave", "SUCCESS", "TREATY", first.get("treatyId")));
    }

    @Test
    public void everyRequiredFieldIsNamedWhenTheBodyIsEmpty() throws Exception {
        Map<String, Object> e = f.call("uw1", "reins", "treatySave");
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        String[] required = {"treatyNo", "treatyName", "treatyType", "reinsurerName", "effectiveDate", "expirationDate",
            "cessionPct", "retentionAmt", "treatyLimit"};
        for (int i = 0; i < required.length; i++) {
            assertEquals(required[i], "Required", fields(e).get(required[i]));
        }
        assertEquals(required.length, fields(e).size());
        assertEquals(3, f.count("SELECT COUNT(*) FROM TREATY"));
    }

    @Test
    public void invalidValuesGiveFieldMessages() throws Exception {
        assertFieldError("treatyNo", "tr-lower", "Use capital letters, digits and hyphen only");
        assertFieldError("treatyNo", "TR 01", "Use capital letters, digits and hyphen only");
        assertFieldError("treatyNo", "TR_01", "Use capital letters, digits and hyphen only");
        assertFieldError("treatyNo", "TR-ABCDEFGHIJKLMNOPQR", "At most 20 characters"); // 21 characters
        assertFieldError("treatyName", "N123456789012345678901234567890123456789012345678901234567890123456789012345678901",
                "At most 80 characters");
        assertFieldError("treatyType", "BOGUS", "Not an allowed value");
        assertFieldError("treatyType", "quota_share", "Not an allowed value");
        assertFieldError("reinsurerName", "", "Required");
        assertFieldError("effectiveDate", "01/02/2026", "Date as yyyy-MM-dd expected");
        assertFieldError("expirationDate", "tomorrow", "Date as yyyy-MM-dd expected");
        assertFieldError("expirationDate", "2026-01-01", "Must be after the effective date");
        assertFieldError("expirationDate", "2025-12-31", "Must be after the effective date");
        assertFieldError("cessionPct", "1.0001", "Must be between 0 and 1");
        assertFieldError("cessionPct", "-0.1", "Must be between 0 and 1");
        assertFieldError("cessionPct", "30", "Must be between 0 and 1");
        assertFieldError("cessionPct", "0.12345", "At most 4 decimals");
        assertFieldError("cessionPct", "abc", "Decimal between 0 and 1 expected");
        assertFieldError("retentionAmt", "-1.00", "Must be at least 0.00");
        assertFieldError("retentionAmt", "1.234", "Amount with at most 2 decimals expected");
        assertFieldError("retentionAmt", "1000000000000.00", "Must be at most 999999999999.99");
        assertFieldError("treatyLimit", "-0.01", "Must be at least 0.00");
        assertFieldError("treatyLimit", "ten", "Amount with at most 2 decimals expected");
        assertFieldError("statusCode", "PENDING", "Not an allowed value");
    }

    @Test
    public void aRejectedSaveWritesNoAuditRowAndChangesNothing() throws Exception {
        ok(save("uw1", "TR-KEEP-01", "QUOTA_SHARE", "0.2000"));
        long audits = f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'reins/treatySave'");
        Map<String, Object> e = saveWith("treatyNo", "TR-KEEP-01");
        assertEquals("OK", TestEnv.codeOf(e)); // same number, valid values: this is an update, not an error
        assertEquals(audits + 1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'reins/treatySave'"));
        Map<String, Object> bad = saveWith("cessionPct", "9");
        assertEquals("E_VALIDATION", TestEnv.codeOf(bad));
        assertEquals(audits + 1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'reins/treatySave'"));
        assertEquals("0.2500", f.row("SELECT CESSION_PCT FROM TREATY WHERE TREATY_NO = 'TR-KEEP-01'").get("cessionPct")
                .toString());
    }

    // ------------------------------------------------------------------ treaties

    @Test
    public void treatiesListsTheSeededTreatiesInOrder() throws Exception {
        Map<String, Object> data = ok(f.call("uw1", "reins", "treaties"));
        List<Map<String, Object>> rows = list(data.get("rows"));
        assertEquals(3, rows.size());
        assertEquals(3, id(data.get("count")));
        assertEquals(Boolean.FALSE, data.get("truncated"));
        assertEquals("TR-QS-01", rows.get(0).get("treatyNo"));
        assertEquals("QUOTA_SHARE", rows.get(0).get("treatyType"));
        assertEquals("0.3000", rows.get(0).get("cessionPct"));
        assertEquals("0.00", rows.get(0).get("retentionAmt"));
        assertEquals("5000000.00", rows.get(0).get("treatyLimit"));
        assertEquals("2020-01-01", rows.get(0).get("effectiveDate"));
        assertEquals("ACTIVE", rows.get(0).get("statusCode"));
        assertEquals("TR-SP-01", rows.get(1).get("treatyNo"));
        assertEquals("500000.00", rows.get(1).get("retentionAmt"));
        assertEquals("TR-XL-01", rows.get(2).get("treatyNo"));
        assertEquals("250000.00", rows.get(2).get("retentionAmt"));
    }

    @Test
    public void treatiesHonoursTheLimitAndSaysWhenItTruncated() throws Exception {
        Map<String, Object> data = ok(f.call("uw1", "reins", "treaties", "limit", Integer.valueOf(2)));
        assertEquals(2, list(data.get("rows")).size());
        assertEquals(Boolean.TRUE, data.get("truncated"));
        assertEquals(2, id(data.get("limit")));
        Map<String, Object> exact = ok(f.call("uw1", "reins", "treaties", "limit", Integer.valueOf(3)));
        assertEquals(3, list(exact.get("rows")).size());
        assertEquals(Boolean.FALSE, exact.get("truncated"));
        // Params.limit() ignores an unusable limit and falls back to the configured maximum (search.maxRows)
        Map<String, Object> bad = ok(f.call("uw1", "reins", "treaties", "limit", "many"));
        assertEquals(3, list(bad.get("rows")).size());
        assertEquals(Boolean.FALSE, bad.get("truncated"));
        assertEquals(200, id(bad.get("limit")));
    }

    // ------------------------------------------------------------------ cedePolicy

    @Test
    public void cedePolicyCreatesOnePremiumCessionPerTreatyAndAuditsIt() throws Exception {
        Map<String, Object> data = ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        List<Map<String, Object>> created = list(data.get("cessions"));
        assertEquals(3, created.size());
        assertEquals("300.00", created.get(0).get("cededAmt"));
        assertEquals("1000.00", created.get(0).get("basisAmt"));
        assertEquals("PREMIUM", created.get(0).get("cessionType"));
        assertEquals("74.07", created.get(1).get("cededAmt"));
        assertEquals("20.00", created.get(2).get("cededAmt"));
        assertEquals(1, f.auditCount("reins/cedePolicy", "SUCCESS", "POLICY", Integer.valueOf(f.policyId)));
        String detail = (String) f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'reins/cedePolicy'");
        assertEquals("3 premium cessions, 394.07 ceded", detail);
        assertEquals(3, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CESSION' AND POLICY_ID = ?",
                Integer.valueOf(f.policyId)));
    }

    @Test
    public void cedingAgainCreatesNothingNew() throws Exception {
        ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        Map<String, Object> again = ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        assertEquals(0, list(again.get("cessions")).size());
        assertEquals(3, f.count("SELECT COUNT(*) FROM CESSION"));
        assertEquals(3, f.count("SELECT COUNT(*) FROM LEDGER_ENTRY WHERE ENTRY_TYPE = 'CESSION'"));
        assertEquals(2, f.auditCount("reins/cedePolicy", "SUCCESS"));
    }

    @Test
    public void aBoundPolicyCanBeCededButOtherStatusesCannot() throws Exception {
        int bound = f.addPolicy("PL-T-0002", "BOUND", "2026-01-01", "2027-01-01", "500.00");
        assertEquals(3, list(ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(bound)))
                .get("cessions")).size());
        String[] statuses = {"QUOTE", "REFERRED", "DECLINED", "CANCELLED", "EXPIRED"};
        for (int i = 0; i < statuses.length; i++) {
            int policy = f.addPolicy("PL-S-000" + i, statuses[i], "2026-01-01", "2027-01-01", "500.00");
            Map<String, Object> e = f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(policy));
            assertEquals(statuses[i], "E_STATE", TestEnv.codeOf(e));
            assertEquals(statuses[i], 409, httpStatus(e));
            assertTrue(message(e), message(e).contains(statuses[i]));
            assertEquals(statuses[i], 0, f.count("SELECT COUNT(*) FROM CESSION WHERE POLICY_ID = ?",
                    Integer.valueOf(policy)));
        }
        assertEquals(5, f.auditCount("reins/cedePolicy", "FAILURE"));
    }

    @Test
    public void cedePolicyValidatesThePolicyId() throws Exception {
        Map<String, Object> missing = f.call("uw1", "reins", "cedePolicy");
        assertEquals("E_VALIDATION", TestEnv.codeOf(missing));
        assertEquals("Required", fields(missing).get("policyId"));
        Map<String, Object> zero = f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(0));
        assertEquals("E_VALIDATION", TestEnv.codeOf(zero));
        assertTrue(fields(zero).containsKey("policyId"));
        Map<String, Object> text = f.call("uw1", "reins", "cedePolicy", "policyId", "abc");
        assertEquals("Whole number expected", fields(text).get("policyId"));
        Map<String, Object> unknown = f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(424242));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(unknown));
        assertEquals(404, httpStatus(unknown));
        assertEquals("Policy was not found.", message(unknown));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION"));
    }

    // ------------------------------------------------------------------ cessions

    @Test
    public void cessionsListsNewestFirstWithTheTreatyNumber() throws Exception {
        ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        Map<String, Object> data = ok(f.call("aud1", "reins", "cessions"));
        List<Map<String, Object>> rows = list(data.get("rows"));
        assertEquals(3, rows.size());
        assertEquals(3, id(data.get("count")));
        assertEquals("TR-XL-01", rows.get(0).get("treatyNo"));
        assertEquals("TR-SP-01", rows.get(1).get("treatyNo"));
        assertEquals("TR-QS-01", rows.get(2).get("treatyNo"));
        String[] keys = {"cessionId", "treatyId", "treatyNo", "policyId", "claimId", "cessionType", "basisAmt", "cededAmt",
            "createdAt"};
        for (int i = 0; i < keys.length; i++) {
            assertTrue(keys[i], rows.get(0).containsKey(keys[i]));
        }
        assertEquals("PREMIUM", rows.get(0).get("cessionType"));
        assertEquals("20.00", rows.get(0).get("cededAmt"));
        assertEquals(f.policyId, id(rows.get(0).get("policyId")));
        assertEquals(null, rows.get(0).get("claimId"));
        assertTrue(id(rows.get(0).get("cessionId")) > id(rows.get(1).get("cessionId")));
    }

    @Test
    public void cessionsCanBeFilteredByTreatyAndType() throws Exception {
        ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        int claimId = f.reserved("20000.00", "20000.00");
        f.pay(claimId, "10000.00");
        assertEquals(6, id(ok(f.call("uw1", "reins", "cessions")).get("count")));
        assertEquals(3, id(ok(f.call("uw1", "reins", "cessions", "cessionType", "PREMIUM")).get("count")));
        Map<String, Object> loss = ok(f.call("uw1", "reins", "cessions", "cessionType", "LOSS"));
        assertEquals(3, id(loss.get("count")));
        List<Map<String, Object>> lossRows = list(loss.get("rows"));
        for (int i = 0; i < lossRows.size(); i++) {
            assertEquals(claimId, id(lossRows.get(i).get("claimId")));
            assertEquals("10000.00", lossRows.get(i).get("basisAmt"));
        }
        assertEquals("0.00", lossRows.get(0).get("cededAmt")); // XOL: 10000 is below the 250000 retention
        assertEquals("740.74", lossRows.get(1).get("cededAmt"));
        assertEquals("3000.00", lossRows.get(2).get("cededAmt"));
        int qs = id(f.scalar("SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = 'TR-QS-01'"));
        Map<String, Object> one = ok(f.call("uw1", "reins", "cessions", "treatyId", Integer.valueOf(qs)));
        assertEquals(2, id(one.get("count")));
        Map<String, Object> both = ok(f.call("uw1", "reins", "cessions", "treatyId", Integer.valueOf(qs), "cessionType",
                "LOSS"));
        assertEquals(1, id(both.get("count")));
        assertEquals("3000.00", list(both.get("rows")).get(0).get("cededAmt"));
        assertEquals(0, id(ok(f.call("uw1", "reins", "cessions", "treatyId", Integer.valueOf(987654))).get("count")));
        Map<String, Object> bad = f.call("uw1", "reins", "cessions", "cessionType", "OTHER");
        assertEquals("E_VALIDATION", TestEnv.codeOf(bad));
        assertEquals("Not an allowed value", fields(bad).get("cessionType"));
    }

    @Test
    public void cessionsHonoursTheLimit() throws Exception {
        ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        Map<String, Object> data = ok(f.call("uw1", "reins", "cessions", "limit", Integer.valueOf(2)));
        assertEquals(2, list(data.get("rows")).size());
        assertEquals(Boolean.TRUE, data.get("truncated"));
    }

    // ------------------------------------------------------------------ summary

    @Test
    public void summaryTotalsPremiumAndLossForOneTreaty() throws Exception {
        ok(f.call("uw1", "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId)));
        int claimId = f.reserved("20000.00", "20000.00");
        f.pay(claimId, "10000.00");
        f.pay(claimId, "2000.00");
        int qs = id(f.scalar("SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = 'TR-QS-01'"));
        Map<String, Object> data = ok(f.call("aud1", "reins", "summary", "treatyId", Integer.valueOf(qs)));
        assertEquals("TR-QS-01", map(data.get("treaty")).get("treatyNo"));
        assertEquals("300.00", data.get("premiumCeded"));
        assertEquals("3600.00", data.get("lossRecoverable")); // the latest snapshot only: 12000.00 x 0.30
        assertEquals(3, id(data.get("count"))); // one premium and two loss snapshots
        int sp = id(f.scalar("SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = 'TR-SP-01'"));
        Map<String, Object> surplus = ok(f.call("aud1", "reins", "summary", "treatyId", Integer.valueOf(sp)));
        assertEquals("74.07", surplus.get("premiumCeded"));
        assertEquals("888.89", surplus.get("lossRecoverable"));
    }

    @Test
    public void summaryOfATreatyWithNoCessionsIsZero() throws Exception {
        int xol = id(f.scalar("SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = 'TR-XL-01'"));
        Map<String, Object> data = ok(f.call("aud1", "reins", "summary", "treatyId", Integer.valueOf(xol)));
        assertEquals("0.00", data.get("premiumCeded"));
        assertEquals("0.00", data.get("lossRecoverable"));
        assertEquals(0, id(data.get("count")));
    }

    @Test
    public void summaryValidatesTheTreatyId() throws Exception {
        Map<String, Object> missing = f.call("uw1", "reins", "summary");
        assertEquals("E_VALIDATION", TestEnv.codeOf(missing));
        assertEquals("Required", fields(missing).get("treatyId"));
        Map<String, Object> unknown = f.call("uw1", "reins", "summary", "treatyId", Integer.valueOf(31337));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(unknown));
        assertEquals(404, httpStatus(unknown));
        assertEquals("Treaty was not found.", message(unknown));
    }

    // ------------------------------------------------------------------ permissions

    @Test
    public void onlyReinsuranceEditorsMaintainTreatiesAndCedePolicies() throws Exception {
        String[] denied = {"mgr1", "aud1", "adj1", "agent1"};
        for (int i = 0; i < denied.length; i++) {
            Map<String, Object> e = save(denied[i], "TR-DENY-01", "QUOTA_SHARE", "0.1000");
            assertEquals(denied[i], "E_DENIED", TestEnv.codeOf(e));
            assertEquals(denied[i], 403, httpStatus(e));
            assertTrue(message(e), message(e).contains("REINS_EDIT"));
            Map<String, Object> cede = f.call(denied[i], "reins", "cedePolicy", "policyId", Integer.valueOf(f.policyId));
            assertEquals(denied[i], "E_DENIED", TestEnv.codeOf(cede));
            assertEquals(denied[i], 2, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'DENIED' AND USERNAME = ? "
                    + "AND ACTION_CODE LIKE 'reins/%'", denied[i]));
        }
        assertEquals(3, f.count("SELECT COUNT(*) FROM TREATY"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM CESSION"));
        assertEquals(0, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE IN ('reins/treatySave', "
                + "'reins/cedePolicy') AND OUTCOME = 'SUCCESS'"));
    }

    @Test
    public void viewActionsNeedReinsView() throws Exception {
        String[] viewers = {"uw1", "mgr1", "aud1"};
        int treaty = id(f.scalar("SELECT TREATY_ID FROM TREATY WHERE TREATY_NO = 'TR-QS-01'"));
        for (int i = 0; i < viewers.length; i++) {
            ok(f.call(viewers[i], "reins", "treaties"));
            ok(f.call(viewers[i], "reins", "cessions"));
            ok(f.call(viewers[i], "reins", "summary", "treatyId", Integer.valueOf(treaty)));
        }
        String[] actions = {"treaties", "cessions", "summary"};
        String[] blocked = {"adj1", "agent1"};
        for (int i = 0; i < blocked.length; i++) {
            for (int j = 0; j < actions.length; j++) {
                Map<String, Object> e = f.call(blocked[i], "reins", actions[j], "treatyId", Integer.valueOf(treaty));
                assertEquals(blocked[i] + " " + actions[j], "E_DENIED", TestEnv.codeOf(e));
                assertTrue(message(e), message(e).contains("REINS_VIEW"));
                assertEquals(1, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'DENIED' AND USERNAME = ? "
                        + "AND ACTION_CODE = ?", blocked[i], "reins/" + actions[j]));
            }
        }
    }

    @Test
    public void callsWithoutASessionAreRefusedAndUnknownActionsAreNotFound() throws Exception {
        Map<String, Object> e = f.call(null, "reins", "treaties");
        assertEquals("E_AUTH", TestEnv.codeOf(e));
        assertEquals(401, httpStatus(e));
        assertEquals("E_AUTH", TestEnv.codeOf(f.call(null, "reins", "treatySave")));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(f.call("uw1", "reins", "explode")));
        assertFalse(f.count("SELECT COUNT(*) FROM TREATY") != 3);
    }
}
