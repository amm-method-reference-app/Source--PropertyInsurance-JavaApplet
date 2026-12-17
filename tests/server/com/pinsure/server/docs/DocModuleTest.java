package com.pinsure.server.docs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.pinsure.common.Base64Codec;
import com.pinsure.server.Config;
import com.pinsure.server.TestEnv;

public class DocModuleTest {
    private DocFixtures f;
    private String agentToken;
    private int customerId;
    private int policyId;
    private int claimId;

    @Before
    public void setUp() throws Exception {
        f = DocFixtures.create("doc");
        agentToken = f.login("agent1");
        customerId = f.customer("Pat", "Sample");
        policyId = f.policy(customerId, "ACTIVE", "1200.00");
        claimId = f.claim(policyId);
    }

    @After
    public void tearDown() {
        f.cleanUp();
    }

    private static byte[] bytes(String s) throws Exception {
        return s.getBytes("UTF-8");
    }

    private Map<String, Object> upload(String token, String entityType, int entityId, String fileName, byte[] data) {
        return f.call("doc", "upload", DocFixtures.body("entityType", entityType, "entityId", Integer.valueOf(entityId),
                "docType", "OTHER", "fileName", fileName, "contentType", "text/plain", "description", "synthetic note",
                "contentBase64", Base64Codec.encode(data)), token);
    }

    private Map<String, Object> uploadOk(String fileName, byte[] data) {
        Map<String, Object> e = upload(agentToken, "POLICY", policyId, fileName, data);
        assertEquals("OK", TestEnv.codeOf(e));
        return e;
    }

    private void assertNothingStored() throws Exception {
        assertEquals(0L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(0, f.files().length);
        assertEquals(0L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE OUTCOME = 'SUCCESS' AND ACTION_CODE LIKE 'doc/%'"));
    }

    private void assertFieldError(Map<String, Object> e, String field) {
        assertEquals("E_VALIDATION", TestEnv.codeOf(e));
        assertEquals(400, ((Number) e.get("httpStatus")).intValue());
        Map<String, Object> err = DocFixtures.map(e.get("error"));
        Map<String, Object> fields = DocFixtures.map(err.get("fields"));
        assertTrue("field " + field + " in " + fields, fields.containsKey(field));
    }

    // ------------------------------------------------------------------ upload, list, get

    @Test
    public void uploadStoresRowFileHashAndAudit() throws Exception {
        byte[] data = bytes("synthetic inspection note\n");
        Map<String, Object> e = uploadOk("Inspection Note.TXT", data);
        Map<String, Object> doc = DocFixtures.map(TestEnv.dataOf(e).get("document"));
        assertEquals("Inspection Note.TXT", doc.get("fileName"));
        assertEquals("POLICY", doc.get("entityType"));
        assertEquals(data.length, ((Number) doc.get("sizeBytes")).intValue());
        assertEquals(DocModule.sha1Hex(data), doc.get("sha1Hex"));
        assertEquals(40, ((String) doc.get("sha1Hex")).length());
        assertEquals("agent1", doc.get("uploadedBy"));
        assertFalse("the stored name never leaves the server", doc.containsKey("storedName"));

        String stored = (String) f.scalar("SELECT STORED_NAME FROM DOCUMENT WHERE DOCUMENT_ID = ?", doc.get("documentId"));
        assertTrue("generated name: " + stored, stored.matches("[0-9a-f]{32}\\.txt"));
        assertFalse(stored.toLowerCase().contains("inspection"));
        File file = new File(f.dir, stored);
        assertTrue(file.isFile());
        assertEquals(data.length, (int) file.length());
        assertEquals(1, f.files().length);

        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/upload' AND ENTITY_TYPE = 'DOCUMENT' "
                + "AND ENTITY_ID = ? AND OUTCOME = 'SUCCESS' AND USERNAME = 'agent1'", String.valueOf(doc.get("documentId"))));
        String detail = (String) f.scalar("SELECT DETAIL FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/upload'");
        assertTrue(detail, detail.indexOf("POLICY " + policyId) >= 0);
        assertFalse(detail, detail.indexOf("Inspection") >= 0);
    }

    @Test
    public void twoUploadsOfTheSameNameGetDifferentStoredNames() throws Exception {
        uploadOk("same.txt", bytes("one"));
        uploadOk("same.txt", bytes("two"));
        assertEquals(2, f.files().length);
        assertEquals(2L, f.count("SELECT COUNT(DISTINCT STORED_NAME) FROM DOCUMENT"));
    }

    @Test
    public void downloadReturnsTheUploadedBytes() throws Exception {
        byte[] data = new byte[300];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 7);
        }
        Map<String, Object> up = uploadOk("scan.png", data);
        Object id = DocFixtures.map(TestEnv.dataOf(up).get("document")).get("documentId");
        Map<String, Object> e = f.call("doc", "get", DocFixtures.body("documentId", id), agentToken);
        assertEquals("OK", TestEnv.codeOf(e));
        Map<String, Object> data2 = TestEnv.dataOf(e);
        byte[] back = Base64Codec.decode((String) data2.get("contentBase64"));
        assertEquals(data.length, back.length);
        for (int i = 0; i < data.length; i++) {
            assertEquals(data[i], back[i]);
        }
        Map<String, Object> doc = DocFixtures.map(data2.get("document"));
        assertEquals("scan.png", doc.get("fileName"));
        assertFalse(doc.containsKey("storedName"));
        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/get' AND OUTCOME = 'SUCCESS'"));
    }

    @Test
    public void listShowsDocumentsOfOneEntityNewestFirst() throws Exception {
        uploadOk("first.txt", bytes("1"));
        f.t.clock.advanceMinutes(5);
        uploadOk("second.txt", bytes("2"));
        assertEquals("OK", TestEnv.codeOf(upload(agentToken, "CLAIM", claimId, "claim.txt", bytes("3"))));

        Map<String, Object> e = f.call("doc", "list", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId)), agentToken);
        assertEquals("OK", TestEnv.codeOf(e));
        List<Map<String, Object>> rows = DocFixtures.rows(e);
        assertEquals(2, rows.size());
        assertEquals("second.txt", rows.get(0).get("fileName"));
        assertEquals("first.txt", rows.get(1).get("fileName"));
        assertEquals(2, ((Number) TestEnv.dataOf(e).get("count")).intValue());
        assertEquals(Boolean.FALSE, TestEnv.dataOf(e).get("truncated"));
        assertNull(rows.get(0).get("storedName"));
        assertNotNull(rows.get(0).get("uploadedAt"));
    }

    @Test
    public void listIsTruncatedAtTheLimit() throws Exception {
        uploadOk("a.txt", bytes("1"));
        uploadOk("b.txt", bytes("2"));
        uploadOk("c.txt", bytes("3"));
        Map<String, Object> e = f.call("doc", "list", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId), "limit", Integer.valueOf(2)), agentToken);
        assertEquals("OK", TestEnv.codeOf(e));
        assertEquals(2, DocFixtures.rows(e).size());
        assertEquals(Boolean.TRUE, TestEnv.dataOf(e).get("truncated"));
        assertEquals(2, ((Number) TestEnv.dataOf(e).get("limit")).intValue());
    }

    @Test
    public void listRejectsAnUnknownEntityType() throws Exception {
        Map<String, Object> e = f.call("doc", "list", DocFixtures.body("entityType", "INVOICE", "entityId",
                Integer.valueOf(1)), agentToken);
        assertFieldError(e, "entityType");
    }

    @Test
    public void thereIsNoDeleteAction() throws Exception {
        uploadOk("keep.txt", bytes("keep"));
        Map<String, Object> e = f.call("doc", "delete", DocFixtures.body("documentId", Integer.valueOf(1)), agentToken);
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals(404, ((Number) e.get("httpStatus")).intValue());
        assertEquals(1L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
    }

    // ------------------------------------------------------------------ validation

    @Test
    public void extensionOutsideTheAllowListIsRefused() throws Exception {
        String[] bad = {"run.exe", "page.jsp", "x.jar", "noextension", "trailingdot.", "script.txt.exe", ".htaccess"};
        for (int i = 0; i < bad.length; i++) {
            assertFieldError(upload(agentToken, "POLICY", policyId, bad[i], bytes("x")), "fileName");
        }
        assertNothingStored();
    }

    @Test
    public void extensionCheckIgnoresCase() throws Exception {
        uploadOk("REPORT.PDF", bytes("%PDF synthetic"));
        assertEquals(1, f.files().length);
        assertTrue(f.files()[0].endsWith(".pdf"));
    }

    @Test
    public void pathLikeFileNamesAreRefusedAndNothingIsWritten() throws Exception {
        String[] bad = {"../evil.txt", "..\\evil.txt", "..", "a/../../evil.txt", "/etc/passwd.txt", "C:\\evil.txt",
                "C:/evil.txt", "\\\\server\\share\\x.txt", "sub/dir.txt", "sub\\dir.txt", "evil..txt", "nul\u0000.txt",
                "line\nbreak.txt", "tab\t.txt", "star*.txt", "q?.txt", "pipe|.txt", "lt<.txt", "quote\".txt",
                "name.txt\u00a0.", "%2e%2e%2fx.txt"};
        for (int i = 0; i < bad.length; i++) {
            Map<String, Object> e = upload(agentToken, "POLICY", policyId, bad[i], bytes("x"));
            if (bad[i].equals("%2e%2e%2fx.txt")) {
                // percent signs are not special to the file system: stored under a generated name, label only
                assertEquals("OK", TestEnv.codeOf(e));
                continue;
            }
            assertEquals("name " + i, "E_VALIDATION", TestEnv.codeOf(e));
        }
        // the one accepted label produced exactly one document, and every file sits directly in the folder
        assertEquals(1L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(1, f.files().length);
        assertFalse(new File(f.dir.getParentFile(), "evil.txt").exists());
        assertFalse(new File(f.dir, "evil.txt").exists());
    }

    @Test
    public void clientFileNameNeverBecomesThePath() throws Exception {
        uploadOk("harmless.txt", bytes("x"));
        String stored = f.files()[0];
        assertFalse(stored.contains("harmless"));
        assertEquals(1, f.files().length);
        for (File child : f.dir.listFiles()) {
            assertEquals(f.dir.getCanonicalFile(), child.getCanonicalFile().getParentFile());
        }
    }

    @Test
    public void emptyFileIsRefused() throws Exception {
        Map<String, Object> e = f.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId), "docType", "OTHER", "fileName", "empty.txt", "contentType", "text/plain",
                "contentBase64", ""), agentToken);
        assertFieldError(e, "contentBase64");
        assertNothingStored();
    }

    @Test
    public void missingContentIsRefused() throws Exception {
        Map<String, Object> e = f.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId), "docType", "OTHER", "fileName", "x.txt", "contentType", "text/plain"),
                agentToken);
        assertFieldError(e, "contentBase64");
    }

    @Test
    public void invalidBase64IsRefused() throws Exception {
        String[] bad = {"not base64!!", "QUJD=", "QUJDRA", "QU*D", "====", "QUJD\u00e9"};
        for (int i = 0; i < bad.length; i++) {
            Map<String, Object> e = f.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                    Integer.valueOf(policyId), "docType", "OTHER", "fileName", "x.txt", "contentType", "text/plain",
                    "contentBase64", bad[i]), agentToken);
            assertFieldError(e, "contentBase64");
        }
        assertNothingStored();
    }

    @Test
    public void contentThatIsNotTextIsRefused() throws Exception {
        Map<String, Object> e = f.call("doc", "upload", "{\"entityType\":\"POLICY\",\"entityId\":" + policyId
                + ",\"docType\":\"OTHER\",\"fileName\":\"x.txt\",\"contentType\":\"text/plain\",\"contentBase64\":12345}",
                agentToken);
        assertFieldError(e, "contentBase64");
    }

    @Test
    public void fileAtTheLimitIsAcceptedAndOneByteMoreIsRefused() throws Exception {
        DocFixtures small = DocFixtures.create("docsmall", "files.maxBytes", "10");
        try {
            String token = small.login("agent1");
            int cust = small.customer("Lee", "Small");
            int pol = small.policy(cust, "ACTIVE", "900.00");
            Map<String, Object> ok = small.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                    Integer.valueOf(pol), "docType", "OTHER", "fileName", "ten.txt", "contentType", "text/plain",
                    "contentBase64", Base64Codec.encode(bytes("0123456789"))), token);
            assertEquals("OK", TestEnv.codeOf(ok));
            Map<String, Object> big = small.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                    Integer.valueOf(pol), "docType", "OTHER", "fileName", "eleven.txt", "contentType", "text/plain",
                    "contentBase64", Base64Codec.encode(bytes("0123456789A"))), token);
            assertEquals("E_VALIDATION", TestEnv.codeOf(big));
            Map<String, Object> err = DocFixtures.map(big.get("error"));
            assertTrue(String.valueOf(DocFixtures.map(err.get("fields")).get("contentBase64")).indexOf("10 bytes") >= 0);
            assertEquals(1L, small.count("SELECT COUNT(*) FROM DOCUMENT"));
            assertEquals(1, small.files().length);
            // a very long text is refused from its length alone
            StringBuilder huge = new StringBuilder();
            for (int i = 0; i < 5000; i++) {
                huge.append("QUJD");
            }
            Map<String, Object> huge2 = small.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                    Integer.valueOf(pol), "docType", "OTHER", "fileName", "huge.txt", "contentType", "text/plain",
                    "contentBase64", huge.toString()), token);
            assertEquals("E_VALIDATION", TestEnv.codeOf(huge2));
        } finally {
            small.cleanUp();
        }
    }

    @Test
    public void unknownDocTypeAndBadContentTypeAreFieldErrors() throws Exception {
        Map<String, Object> e = f.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId), "docType", "SECRET", "fileName", "x.txt", "contentType", "text/plain",
                "contentBase64", Base64Codec.encode(bytes("x"))), agentToken);
        assertFieldError(e, "docType");
        Map<String, Object> e2 = f.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId), "docType", "OTHER", "fileName", "x.txt", "contentType", "text plain;<x>",
                "contentBase64", Base64Codec.encode(bytes("x"))), agentToken);
        assertFieldError(e2, "contentType");
        Map<String, Object> e3 = f.call("doc", "upload", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId), "docType", "OTHER", "fileName", "x.txt", "contentType", "text/plain",
                "description", new String(new char[201]).replace('\0', 'd'), "contentBase64",
                Base64Codec.encode(bytes("x"))), agentToken);
        assertFieldError(e3, "description");
        assertNothingStored();
    }

    @Test
    public void badEntityTypeAndIdAreFieldErrors() throws Exception {
        Map<String, Object> e = f.call("doc", "upload", DocFixtures.body("entityType", "INVOICE", "entityId",
                Integer.valueOf(0), "docType", "OTHER", "fileName", "x.txt", "contentType", "text/plain",
                "contentBase64", Base64Codec.encode(bytes("x"))), agentToken);
        assertFieldError(e, "entityType");
        assertFieldError(e, "entityId");
    }

    @Test
    public void uploadForAMissingEntityIsNotFound() throws Exception {
        Map<String, Object> e = upload(agentToken, "POLICY", policyId + 1000, "x.txt", bytes("x"));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals(404, ((Number) e.get("httpStatus")).intValue());
        assertNothingStored();
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(upload(agentToken, "CLAIM", claimId + 1000, "x.txt", bytes("x"))));
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(upload(agentToken, "CUSTOMER", customerId + 1000, "x.txt", bytes("x"))));
    }

    @Test
    public void uploadsToCustomerAndClaimWork() throws Exception {
        assertEquals("OK", TestEnv.codeOf(upload(agentToken, "CUSTOMER", customerId, "id.jpg", bytes("jpg"))));
        assertEquals("OK", TestEnv.codeOf(upload(agentToken, "CLAIM", claimId, "photo.png", bytes("png"))));
        assertEquals(2L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
    }

    // ------------------------------------------------------------------ authorization

    @Test
    public void auditorCanReadButNotUpload() throws Exception {
        Map<String, Object> up = uploadOk("a.txt", bytes("a"));
        Object id = DocFixtures.map(TestEnv.dataOf(up).get("document")).get("documentId");
        String auditor = f.login("auditor1");

        Map<String, Object> denied = upload(auditor, "POLICY", policyId, "b.txt", bytes("b"));
        assertEquals("E_DENIED", TestEnv.codeOf(denied));
        assertEquals(403, ((Number) denied.get("httpStatus")).intValue());
        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/upload' AND OUTCOME = 'DENIED' "
                + "AND USERNAME = 'auditor1'"));
        assertEquals(1L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
        assertEquals(1, f.files().length);

        assertEquals("OK", TestEnv.codeOf(f.call("doc", "list", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId)), auditor)));
        assertEquals("OK", TestEnv.codeOf(f.call("doc", "get", DocFixtures.body("documentId", id), auditor)));
    }

    @Test
    public void adminCanReadButNotUpload() throws Exception {
        String admin = f.login("admin1");
        assertEquals("E_DENIED", TestEnv.codeOf(upload(admin, "POLICY", policyId, "b.txt", bytes("b"))));
    }

    @Test
    public void callsWithoutASessionAreRefused() throws Exception {
        Map<String, Object> e = upload(null, "POLICY", policyId, "x.txt", bytes("x"));
        assertEquals("E_AUTH", TestEnv.codeOf(e));
        assertEquals(401, ((Number) e.get("httpStatus")).intValue());
        assertEquals("E_AUTH", TestEnv.codeOf(f.call("doc", "get", DocFixtures.body("documentId", Integer.valueOf(1)),
                "no-such-token")));
        assertEquals("E_AUTH", TestEnv.codeOf(f.call("doc", "list", DocFixtures.body("entityType", "POLICY", "entityId",
                Integer.valueOf(policyId)), null)));
        assertNothingStored();
    }

    // ------------------------------------------------------------------ failure injection and integrity

    @Test
    public void failureAfterTheInsertRollsEverythingBack() throws Exception {
        f.env.injectFailure("doc.upload.afterInsert");
        Map<String, Object> e = upload(agentToken, "POLICY", policyId, "x.txt", bytes("x"));
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        assertEquals(500, ((Number) e.get("httpStatus")).intValue());
        assertNothingStored();
        assertEquals(1L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/upload' AND OUTCOME = 'FAILURE'"));
        f.env.clearFailures();
        uploadOk("x.txt", bytes("x"));
        assertEquals(1L, f.count("SELECT COUNT(*) FROM DOCUMENT"));
    }

    @Test
    public void failureAfterTheFileIsWrittenDeletesTheFileAndRollsBack() throws Exception {
        f.env.injectFailure("doc.upload.afterFile");
        Map<String, Object> e = upload(agentToken, "POLICY", policyId, "x.txt", bytes("some content"));
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        assertNothingStored();
        assertEquals(1L, f.count("SELECT COUNT(*) FROM ERROR_LOG"));
    }

    @Test
    public void tamperedFileFailsTheIntegrityCheckAndIsLogged() throws Exception {
        Map<String, Object> up = uploadOk("note.txt", bytes("original content"));
        Object id = DocFixtures.map(TestEnv.dataOf(up).get("document")).get("documentId");
        String stored = f.files()[0];
        FileOutputStream out = new FileOutputStream(new File(f.dir, stored));
        try {
            out.write(bytes("tampered content"));
        } finally {
            out.close();
        }
        Map<String, Object> e = f.call("doc", "get", DocFixtures.body("documentId", id), agentToken);
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        assertEquals(500, ((Number) e.get("httpStatus")).intValue());
        String message = String.valueOf(DocFixtures.map(e.get("error")).get("message"));
        assertTrue(message, message.indexOf("integrity") >= 0);
        assertFalse("no path in the message", message.indexOf(f.dir.getName()) >= 0);
        assertFalse(message.indexOf(stored) >= 0);
        assertNull(TestEnv.dataOf(e));
        assertTrue(f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/get' AND OUTCOME = 'FAILURE' "
                + "AND ENTITY_ID = ?", String.valueOf(id)) >= 1);
        assertTrue(f.count("SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'doc/get'") >= 1);
        assertEquals(0L, f.count("SELECT COUNT(*) FROM AUDIT_LOG WHERE ACTION_CODE = 'doc/get' AND OUTCOME = 'SUCCESS'"));
    }

    @Test
    public void sameSizeTamperingIsAlsoCaughtByTheHash() throws Exception {
        Map<String, Object> up = uploadOk("note.txt", bytes("abcdef"));
        Object id = DocFixtures.map(TestEnv.dataOf(up).get("document")).get("documentId");
        FileOutputStream out = new FileOutputStream(new File(f.dir, f.files()[0]));
        try {
            out.write(bytes("abcdeg"));
        } finally {
            out.close();
        }
        assertEquals("E_INTERNAL", TestEnv.codeOf(f.call("doc", "get", DocFixtures.body("documentId", id), agentToken)));
    }

    @Test
    public void missingFileIsReportedWithoutAPath() throws Exception {
        Map<String, Object> up = uploadOk("note.txt", bytes("content"));
        Object id = DocFixtures.map(TestEnv.dataOf(up).get("document")).get("documentId");
        assertTrue(new File(f.dir, f.files()[0]).delete());
        Map<String, Object> e = f.call("doc", "get", DocFixtures.body("documentId", id), agentToken);
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        String message = String.valueOf(DocFixtures.map(e.get("error")).get("message"));
        assertFalse(message, message.indexOf(f.dir.getName()) >= 0);
        assertTrue(f.count("SELECT COUNT(*) FROM ERROR_LOG WHERE SOURCE_NAME = 'doc/get'") >= 1);
    }

    @Test
    public void getForUnknownDocumentIsNotFound() throws Exception {
        Map<String, Object> e = f.call("doc", "get", DocFixtures.body("documentId", Integer.valueOf(9999)), agentToken);
        assertEquals("E_NOT_FOUND", TestEnv.codeOf(e));
        assertEquals("E_VALIDATION", TestEnv.codeOf(f.call("doc", "get", "{}", agentToken)));
        assertEquals("E_VALIDATION", TestEnv.codeOf(f.call("doc", "get", DocFixtures.body("documentId", "abc"),
                agentToken)));
    }

    @Test
    public void aStoredNameThatPointsOutsideTheFolderIsNeverRead() throws Exception {
        // a row whose stored name was altered in the database must not lead outside the document folder
        Map<String, Object> up = uploadOk("note.txt", bytes("content"));
        Object id = DocFixtures.map(TestEnv.dataOf(up).get("document")).get("documentId");
        f.exec("UPDATE DOCUMENT SET STORED_NAME = ? WHERE DOCUMENT_ID = ?", "../../database/schema.sql", id);
        Map<String, Object> e = f.call("doc", "get", DocFixtures.body("documentId", id), agentToken);
        assertEquals("E_INTERNAL", TestEnv.codeOf(e));
        assertNull(TestEnv.dataOf(e));
        String text = String.valueOf(e);
        assertFalse(text, text.indexOf("CREATE TABLE") >= 0);
    }

    // ------------------------------------------------------------------ resolve()

    @Test
    public void resolveAcceptsOnlyGeneratedNamesInsideTheFolder() throws Exception {
        File dir = DocModule.storageDir(f.env.config());
        String good = DocModule.newStoredName("txt");
        File file = DocModule.resolve(dir, good);
        assertEquals(dir, file.getParentFile());
        assertEquals(good, file.getName());

        String[] bad = {"../x.txt", "..\\x.txt", "/etc/passwd", "C:\\Windows\\win.ini", "a/b.txt", "x.txt", "",
                "0123456789abcdef0123456789abcdef.txt/../../x", "0123456789ABCDEF0123456789ABCDEF.txt",
                "0123456789abcdef0123456789abcdef", "0123456789abcdef0123456789abcdef.", "..", ".",
                "0123456789abcdef0123456789abcdef.txt\u0000", "0123456789abcdef0123456789abcdef.t xt"};
        for (int i = 0; i < bad.length; i++) {
            try {
                DocModule.resolve(dir, bad[i]);
                fail("accepted: " + bad[i]);
            } catch (IOException expected) {
                assertNotNull(expected.getMessage());
            }
        }
        try {
            DocModule.resolve(dir, null);
            fail("null accepted");
        } catch (IOException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void resolveRefusesAFolderGivenInANonCanonicalForm() throws Exception {
        File dir = DocModule.storageDir(f.env.config());
        File nested = new File(dir, "nested");
        assertTrue(nested.mkdirs());
        try {
            // "<dir>/nested/.." is the same place, but not the canonical path the check compares against
            File roundAbout = new File(nested, "..");
            try {
                DocModule.resolve(roundAbout, DocModule.newStoredName("txt"));
                fail("a folder that is not in canonical form must be refused");
            } catch (IOException expected) {
                assertNotNull(expected.getMessage());
            }
            assertEquals(dir, DocModule.resolve(dir, DocModule.newStoredName("txt")).getParentFile());
        } finally {
            nested.delete();
        }
    }

    @Test
    public void fileNameProblemCoversTheSpecialCases() {
        assertNull(DocModule.fileNameProblem("plain.txt"));
        assertNull(DocModule.fileNameProblem("two words.csv"));
        assertNull(DocModule.fileNameProblem("a.b.pdf"));
        assertNotNull(DocModule.fileNameProblem(""));
        assertNotNull(DocModule.fileNameProblem("a/b.txt"));
        assertNotNull(DocModule.fileNameProblem("a\\b.txt"));
        assertNotNull(DocModule.fileNameProblem("a..b.txt"));
        assertNotNull(DocModule.fileNameProblem(".hidden.txt"));
        assertNotNull(DocModule.fileNameProblem("noext"));
        assertNotNull(DocModule.fileNameProblem("end."));
        assertNotNull(DocModule.fileNameProblem("end.txt "));
        assertNotNull(DocModule.fileNameProblem("c:name.txt"));
        assertNotNull(DocModule.fileNameProblem("a\u0001.txt"));
        assertNotNull(DocModule.fileNameProblem("a\u007f.txt"));
    }

    @Test
    public void allowedExtensionsComeFromTheConfiguration() {
        Config c = Config.defaults().with("files.allowedExtensions", " TXT, .Pdf ,, csv ");
        assertTrue(DocModule.allowedExtensions(c).contains("txt"));
        assertTrue(DocModule.allowedExtensions(c).contains("pdf"));
        assertTrue(DocModule.allowedExtensions(c).contains("csv"));
        assertEquals(3, DocModule.allowedExtensions(c).size());
        assertEquals("pdf", DocModule.extensionOf("Name.PDF"));
    }

    @Test
    public void sha1HexMatchesAKnownVector() {
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", DocModule.sha1Hex(new byte[] {'a', 'b', 'c'}));
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", DocModule.sha1Hex(new byte[0]));
    }

    @Test
    public void storageFolderIsCreatedOnDemand() throws Exception {
        assertFalse(f.dir.exists());
        uploadOk("x.txt", bytes("x"));
        assertTrue(f.dir.isDirectory());
    }
}
