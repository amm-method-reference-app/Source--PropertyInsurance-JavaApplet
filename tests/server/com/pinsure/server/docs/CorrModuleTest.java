package com.pinsure.server.docs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Base64Codec;
import com.pinsure.server.TestEnv;

public class CorrModuleTest {
    private DocFixtures f;
    private String agentToken;
    private int customerId;
    private int policyId;
    private int claimId;

    @Before
    public void setUp() throws Exception {
        f = DocFixtures.create("corr");
        agentToken = f.login("agent1");
        customerId = f.customer("Pat", "Sample");
        policyId = f.policy(customerId, "ACTIVE", "1200.00");
        claimId = f.claim(policyId);
    }

    @After
    public void tearDown() {
        f.cleanUp();
    }

    private Map<String, Object> preview(String token, String template, String type, int id) {
        return f.call("corr", "preview", DocFixtures.body("templateCode", template, "entityType", type, "entityId",
                Integer.valueOf(id)), token);
    }

    private Map<String, Object> generate(String token, String template, String type, int id) {
        return f.call("corr", "generate", DocFixtures.body("templateCode", template, "entityType", type, "entityId",
                Integer.valueOf(id)), token);
    }

    private static String text(Map<String, Object> envelope, String key) {
        return (String) TestEnv.dataOf(envelope).get(key);
    }

    // ------------------------------------------------------------------ templates

    @Test
    public void templatesListsTheActiveTemplates() throws Exception {
        Map<String, Object> e = f.call("corr", "templates", "{}", agentToken);
        assertEquals("OK", TestEnv.codeOf(e));
        List<Map<String, Object>> rows = DocFixtures.rows(e);
        assertEquals(5, rows.size());
        assertEquals("CANCEL_NOTICE", rows.get(0).get("templateCode"));
        assertNotNull(rows.get(0).get("templateName"));
        assertNotNull(rows.get(0).get("subjectText"));
        assertFalse("the body is not sent with the list", rows.get(0).containsKey("bodyText"));

        f.exec("UPDATE DOC_TEMPLATE SET ACTIVE_FLAG = 0 WHERE TEMPLATE_CODE = 'NONPAY'");
        assertEquals(4, DocFixtures.rows(f.call("corr", "templates", "{}", agentToken)).size());
    }

    // ------------------------------------------------------------------ preview

    @Test
    public void previewMergesAPolicyTemplateAndWritesNothing() throws Exception {
        Map<String, Object> e = preview(agentToken, "WELCOME", "POLICY", policyId);
        assertEquals("OK", TestEnv.codeOf(e));
        String policyNo = (String) f.scalar("SELECT POLICY_NO FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        String body = text(e, "body");
        assertTrue(body, body.indexOf("Pat Sample") >= 0);
        assertTrue(body, body.indexOf(policyNo) >= 0);
        assertTrue(body, body.indexOf("2026-06-01") >= 0);
        assertFalse(body, body.indexOf("{{") >= 0);
        assertFalse("line breaks are real, not backslash-n", body.indexOf("\\n") >= 0);
        assertEquals("Pat Sample", text(e, "recipient"));
        assertFalse(text(e, "subject").indexOf("{{") >= 0);
        assertEquals(0L, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(0L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE LIKE 'corr/%'"));
    }

    @Test
    public void bodyHasRealLineBreaks() throws Exception {
        String body = text(preview(agentToken, "WELCOME", "POLICY", policyId), "body");
        assertTrue(body, body.indexOf('\n') >= 0);
    }

    @Test
    public void previewUsesTheUnpaidInvoiceForAmountAndDueDate() throws Exception {
        f.invoice(policyId, 1, "2026-05-01", "300.00", "300.00", "0.00", "PAID");
        f.invoice(policyId, 2, "2026-06-10", "300.00", "100.00", "15.00", "PARTIAL");
        f.invoice(policyId, 3, "2026-07-10", "300.00", "0.00", "0.00", "OPEN");
        Map<String, Object> e = preview(agentToken, "NONPAY", "POLICY", policyId);
        assertEquals("OK", TestEnv.codeOf(e));
        String body = text(e, "body");
        assertTrue(body, body.indexOf("215.00") >= 0);
        assertTrue(body, body.indexOf("2026-06-10") >= 0);
        assertFalse(body, body.indexOf("2026-07-10") >= 0);
    }

    @Test
    public void quotedPolicyUsesItsTotalPremiumAndEffectiveDate() throws Exception {
        int quote = f.policy(customerId, "QUOTE", "845.50");
        String body = text(preview(agentToken, "NONPAY", "POLICY", quote), "body");
        assertTrue(body, body.indexOf("845.50") >= 0);
        assertTrue(body, body.indexOf("2026-06-15") >= 0);
    }

    @Test
    public void activePolicyWithNothingDueShowsZero() throws Exception {
        String body = text(preview(agentToken, "NONPAY", "POLICY", policyId), "body");
        assertTrue(body, body.indexOf("0.00") >= 0);
        assertTrue(body, body.indexOf("n/a") >= 0);
    }

    @Test
    public void claimTemplateGetsClaimAndPolicyNumbers() throws Exception {
        String claimNo = (String) f.scalar("SELECT CLAIM_NO FROM CLAIM WHERE CLAIM_ID = ?", Integer.valueOf(claimId));
        String policyNo = (String) f.scalar("SELECT POLICY_NO FROM POLICY WHERE POLICY_ID = ?", Integer.valueOf(policyId));
        Map<String, Object> e = preview(agentToken, "CLAIM_ACK", "CLAIM", claimId);
        assertEquals("OK", TestEnv.codeOf(e));
        String all = text(e, "subject") + "\n" + text(e, "body");
        assertTrue(all, all.indexOf(claimNo) >= 0);
        assertTrue(all, all.indexOf(policyNo) >= 0);
        assertTrue(all, all.indexOf("Pat Sample") >= 0);
    }

    @Test
    public void customerRecordCannotSupplyPolicyFields() throws Exception {
        Map<String, Object> e = preview(agentToken, "WELCOME", "CUSTOMER", customerId);
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        assertEquals(400, ((Number) e.get("httpStatus")).intValue());
        String message = String.valueOf(DocFixtures.map(e.get("error")).get("message"));
        assertTrue(message, message.indexOf("policyNo") >= 0);
    }

    @Test
    public void policyCannotSupplyAClaimNumber() throws Exception {
        assertEquals("E_VALIDATION", TestEnv.codeOf(preview(agentToken, "CLAIM_ACK", "POLICY", policyId)));
    }

    @Test
    public void unknownTemplateAndMissingRecordsAreNotFound() throws Exception {
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(preview(agentToken, "NO_SUCH", "POLICY", policyId)));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(preview(agentToken, "WELCOME", "POLICY", policyId + 500)));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(preview(agentToken, "CLAIM_ACK", "CLAIM", claimId + 500)));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(preview(agentToken, "WELCOME", "CUSTOMER", customerId + 500)));
    }

    @Test
    public void inactiveTemplateIsAStateError() throws Exception {
        f.exec("UPDATE DOC_TEMPLATE SET ACTIVE_FLAG = 0 WHERE TEMPLATE_CODE = 'WELCOME'");
        Map<String, Object> e = preview(agentToken, "WELCOME", "POLICY", policyId);
        assertEquals("E_STATE", TestEnv.codeOf(e));
        assertEquals(409, ((Number) e.get("httpStatus")).intValue());
    }

    @Test
    public void templateWithAnUnknownMergeFieldIsRefused() throws Exception {
        f.exec("UPDATE DOC_TEMPLATE SET BODY_TEXT = ? WHERE TEMPLATE_CODE = 'WELCOME'", "Hello {{customerName}} {{ssn}}");
        Map<String, Object> e = preview(agentToken, "WELCOME", "POLICY", policyId);
        assertEquals("E_STATE", TestEnv.codeOf(e));
        String message = String.valueOf(DocFixtures.map(e.get("error")).get("message"));
        assertTrue(message, message.indexOf("ssn") >= 0);
    }

    @Test
    public void mergedValuesAreNotExpandedAgain() throws Exception {
        int tricky = f.customer("{{today}}", "$1 \\n {{policyNo}}");
        int pol = f.policy(tricky, "ACTIVE", "500.00");
        String body = text(preview(agentToken, "WELCOME", "POLICY", pol), "body");
        assertTrue(body, body.indexOf("{{today}}") >= 0);
        assertTrue(body, body.indexOf("$1 \\n {{policyNo}}") >= 0);
    }

    @Test
    public void tooLongMergedLetterIsAPolicyLimitError() throws Exception {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            big.append("{{customerName}} ");
        }
        // 40 x 82 characters is more than the 3000 the body column holds
        String longName = new String(new char[40]).replace('\0', 'N');
        int c2 = f.customer(longName, longName);
        int pol = f.policy(c2, "ACTIVE", "500.00");
        f.exec("UPDATE DOC_TEMPLATE SET BODY_TEXT = ? WHERE TEMPLATE_CODE = 'WELCOME'", big.toString());
        Map<String, Object> e = preview(agentToken, "WELCOME", "POLICY", pol);
        assertEquals("E_LIMIT", TestEnv.codeOf(e));
    }

    @Test
    public void validationErrorsListTheFields() throws Exception {
        Map<String, Object> e = f.call("corr", "preview", "{}", agentToken);
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        Map<String, Object> fields = DocFixtures.map(DocFixtures.map(e.get("error")).get("fields"));
        assertTrue(fields.containsKey("templateCode"));
        assertTrue(fields.containsKey("entityType"));
        assertTrue(fields.containsKey("entityId"));
        Map<String, Object> e2 = f.call("corr", "preview", DocFixtures.body("templateCode", "WELCOME", "entityType",
                "INVOICE", "entityId", Integer.valueOf(1)), agentToken);
        assertEquals("E_VALIDATION", TestEnv.codeOf(e2));
    }

    // ------------------------------------------------------------------ generate

    @Test
    public void generateStoresTheLetterAndAuditsIt() throws Exception {
        Map<String, Object> e = generate(agentToken, "WELCOME", "POLICY", policyId);
        assertEquals("OK", TestEnv.codeOf(e));
        Map<String, Object> corr = DocFixtures.map(TestEnv.dataOf(e).get("correspondence"));
        Map<String, Object> doc = DocFixtures.map(TestEnv.dataOf(e).get("document"));
        assertEquals("GENERATED", corr.get("statusCode"));
        assertEquals("WELCOME", corr.get("templateCode"));
        assertEquals("POLICY", corr.get("entityType"));
        assertEquals("Pat Sample", corr.get("recipientName"));
        assertEquals("agent1", corr.get("createdBy"));
        String preview = text(preview(agentToken, "WELCOME", "POLICY", policyId), "body");
        assertEquals(preview, corr.get("bodyText"));

        assertEquals("LETTER", doc.get("docType"));
        assertEquals("POLICY", doc.get("entityType"));
        assertEquals("text/plain", doc.get("contentType"));
        assertEquals("WELCOME-" + corr.get("corrId") + ".txt", doc.get("fileName"));
        assertEquals(1, f.files().length);

        Map<String, Object> dl = f.call("doc", "get", DocFixtures.body("documentId", doc.get("documentId")), agentToken);
        assertEquals("OK", TestEnv.codeOf(dl));
        String letter = new String(Base64Codec.decode(text(dl, "contentBase64")), "UTF-8");
        assertTrue(letter, letter.indexOf((String) corr.get("subjectText")) >= 0);
        assertTrue(letter, letter.indexOf(preview) >= 0);

        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'corr/generate' AND "
                + "ENTITY_TYPE = 'CORRESPONDENCE' AND ENTITY_ID = ? AND OUTCOME = 'SUCCESS' AND USERNAME = 'agent1'",
                String.valueOf(corr.get("corrId"))));
        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'corr/document' AND "
                + "ENTITY_TYPE = 'DOCUMENT' AND OUTCOME = 'SUCCESS'"));
        String detail = (String) f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'corr/generate'");
        assertTrue(detail, detail.indexOf("WELCOME") >= 0);
        assertFalse("no letter text in the audit trail", detail.indexOf("Pat") >= 0);
    }

    @Test
    public void generatedLettersAreListedPerEntity() throws Exception {
        generate(agentToken, "WELCOME", "POLICY", policyId);
        f.t.clock.advanceMinutes(1);
        generate(agentToken, "CANCEL_NOTICE", "POLICY", policyId);
        generate(agentToken, "CLAIM_ACK", "CLAIM", claimId);
        Map<String, Object> e = f.call("corr", "list", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId)), agentToken);
        assertEquals("OK", TestEnv.codeOf(e));
        List<Map<String, Object>> rows = DocFixtures.rows(e);
        assertEquals(2, rows.size());
        assertEquals("CANCEL_NOTICE", rows.get(0).get("templateCode"));
        assertEquals("WELCOME", rows.get(1).get("templateCode"));
        assertEquals(1, DocFixtures.rows(f.call("corr", "list", DocFixtures.body("entityType", "CLAIM", "entityId",
                Integer.valueOf(claimId)), agentToken)).size());
        assertEquals(0, DocFixtures.rows(f.call("corr", "list", DocFixtures.body("entityType", "INVOICE", "entityId",
                Integer.valueOf(1)), agentToken)).size());
        assertEquals("E_VALIDATION", TestEnv.codeOf(f.call("corr", "list", DocFixtures.body("entityType", "AGENT",
                "entityId", Integer.valueOf(1)), agentToken)));
    }

    @Test
    public void generateForTheCustomerWorksWhenTheTemplateOnlyNeedsCustomerFields() throws Exception {
        f.exec("UPDATE DOC_TEMPLATE SET BODY_TEXT = ? WHERE TEMPLATE_CODE = 'WELCOME'", "Dear {{customerName}}, on {{today}}.");
        f.exec("UPDATE DOC_TEMPLATE SET SUBJECT_TEXT = ? WHERE TEMPLATE_CODE = 'WELCOME'", "Hello");
        Map<String, Object> e = generate(agentToken, "WELCOME", "CUSTOMER", customerId);
        assertEquals("OK", TestEnv.codeOf(e));
        assertEquals("Dear Pat Sample, on 2026-06-01.", DocFixtures.map(TestEnv.dataOf(e).get("correspondence"))
                .get("bodyText"));
    }

    @Test
    public void generateIsDeniedForAnAuditor() throws Exception {
        String auditor = f.login("auditor1");
        Map<String, Object> e = generate(auditor, "WELCOME", "POLICY", policyId);
        assertEquals("E_DENIED", TestEnv.codeOf(e));
        assertEquals(403, ((Number) e.get("httpStatus")).intValue());
        assertEquals(0L, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'corr/generate' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'auditor1'"));
        // reading is allowed
        assertEquals("OK", TestEnv.codeOf(preview(auditor, "WELCOME", "POLICY", policyId)));
        assertEquals("OK", TestEnv.codeOf(f.call("corr", "templates", "{}", auditor)));
    }

    @Test
    public void callsWithoutASessionAreRefused() throws Exception {
        assertEquals("E_AUTH", TestEnv.codeOf(generate(null, "WELCOME", "POLICY", policyId)));
        assertEquals("E_AUTH", TestEnv.codeOf(f.call("corr", "templates", "{}", null)));
        assertEquals("E_AUTH", TestEnv.codeOf(preview("bad-token", "WELCOME", "POLICY", policyId)));
    }

    @Test
    public void failureAfterTheCorrespondenceInsertRollsEverythingBack() throws Exception {
        f.env.injectFailure("corr.generate.afterInsert");
        Map<String, Object> e = generate(agentToken, "WELCOME", "POLICY", policyId);
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        assertEquals(500, ((Number) e.get("httpStatus")).intValue());
        assertEquals(0L, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(0, f.files().length);
        assertEquals(0L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'SUCCESS' AND ACTION_CODE LIKE 'corr/%'"));
        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'corr/generate' AND OUTCOME = 'FAILURE'"));
    }

    @Test
    public void failureWhileStoringTheDocumentRollsTheLetterBackToo() throws Exception {
        f.env.injectFailure("doc.upload.afterFile");
        Map<String, Object> e = generate(agentToken, "WELCOME", "POLICY", policyId);
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        assertEquals(0L, f.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
        assertEquals(0L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(0, f.files().length);
    }

    @Test
    public void generateRefusesAnUnsafeStorageFolderFailure() throws Exception {
        // when the document folder cannot be created (a file is in the way) nothing is half-written
        File blocker = new File(DocFixtures.ROOT + "blocker-" + System.nanoTime());
        new File(DocFixtures.ROOT).mkdirs();
        assertTrue(blocker.createNewFile());
        try {
            DocFixtures broken = DocFixtures.create("corrblock", "files.dir", blocker.getPath() + "/inner");
            try {
                String token = broken.login("agent1");
                int cust = broken.customer("Ann", "Blocked");
                int pol = broken.policy(cust, "ACTIVE", "700.00");
                Map<String, Object> e = broken.call("corr", "generate", DocFixtures.body("templateCode", "WELCOME",
                        "entityType", "POLICY", "entityId", Integer.valueOf(pol)), token);
                assertEquals("E_INTERNAL", TestEnv.codeOf(e));
                assertEquals(0L, broken.count("SELECT COUNT(*) FROM CORRESPONDENCE"));
                assertEquals(0L, broken.count("SELECT COUNT(*) FROM DOCUMENT"));
            } finally {
                broken.cleanUp();
            }
        } finally {
            blocker.delete();
        }
    }

    @Test
    public void mergeHelperHandlesPlainTextAndRefusesUnknownFields() {
        Map<String, String> values = new HashMap<String, String>();
        values.put("customerName", "A $ B \\ C");
        assertEquals("Dear A $ B \\ C!", CorrModule.merge("Dear {{customerName}}!", values, "T"));
        assertEquals("no fields", CorrModule.merge("no fields", values, "T"));
        assertEquals("{single} {{ spaced }}", CorrModule.merge("{single} {{ spaced }}", values, "T"));
        assertEquals("a\nb\nc", CorrModule.lineBreaks("a\\nb\\r\\nc"));
    }
}
