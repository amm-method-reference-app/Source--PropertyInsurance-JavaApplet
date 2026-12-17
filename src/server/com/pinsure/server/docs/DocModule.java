package com.pinsure.server.docs;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Base64Codec;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Config;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * doc/list, doc/upload, doc/get. A file is stored under {@code files.dir} with a generated name (32 random hex
 * characters plus an allow-listed extension); the name the user gave is only a label in the DOCUMENT row and never
 * becomes part of a path. The size, the SHA-1 and the extension are checked on the way in, the SHA-1 and the size on
 * the way out. There is no delete: the contract does not list one.
 */
public final class DocModule implements Module {
    static final String[] ENTITY_TYPES = {"CUSTOMER", "POLICY", "CLAIM"};

    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("list", "DOC_VIEW");
        a.put("upload", "DOC_EDIT");
        a.put("get", "DOC_VIEW");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    /** DOCUMENT columns sent to clients. STORED_NAME stays on the server. */
    static final String PUBLIC_COLUMNS = "DOCUMENT_ID, ENTITY_TYPE, ENTITY_ID, DOC_TYPE, FILE_NAME, CONTENT_TYPE, "
            + "SIZE_BYTES, SHA1_HEX, DESCRIPTION, UPLOADED_BY, UPLOADED_AT";

    private static final Pattern STORED_NAME = Pattern.compile("[0-9a-f]{32}\\.[a-z0-9]{1,10}");
    private static final Pattern CONTENT_TYPE = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*");
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_READ_BYTES = 64 * 1024 * 1024;

    public String name() {
        return "doc";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        if ("upload".equals(action)) {
            return upload(ctx, p);
        }
        if ("get".equals(action)) {
            return get(ctx, p);
        }
        throw ApiException.notFound("Operation doc/" + action);
    }

    // ------------------------------------------------------------------ list

    private Map<String, Object> list(Ctx ctx, Params p) throws SQLException {
        String type = p.oneOf("entityType", true, ENTITY_TYPES);
        Integer id = p.integer("entityId", true, 1, Integer.MAX_VALUE);
        int limit = p.limit(ctx.env().config());
        p.check();
        return listResponse(ctx.connection(), "SELECT " + PUBLIC_COLUMNS + " FROM DOCUMENT WHERE ENTITY_TYPE = ? "
                + "AND ENTITY_ID = ? ORDER BY UPLOADED_AT DESC, DOCUMENT_ID DESC", limit, type, id);
    }

    /** The contract's list shape {rows, count, truncated, limit}; reads one row more than the limit. */
    static Map<String, Object> listResponse(Connection c, String sql, int limit, Object... args)
            throws SQLException {
        List<Map<String, Object>> rows = Sql.listMax(c, sql, limit + 1, args);
        boolean truncated = rows.size() > limit;
        if (truncated) {
            rows = new ArrayList<Map<String, Object>>(rows.subList(0, limit));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", rows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("limit", Integer.valueOf(limit));
        return out;
    }

    // ------------------------------------------------------------------ upload

    private Map<String, Object> upload(Ctx ctx, Params p) throws Exception {
        Config config = ctx.env().config();
        String type = p.oneOf("entityType", true, ENTITY_TYPES);
        Integer entityId = p.integer("entityId", true, 1, Integer.MAX_VALUE);
        String docType = p.str("docType", true, 20);
        String fileName = p.str("fileName", true, 100);
        String contentType = p.str("contentType", true, 60);
        String description = p.str("description", false, 200);
        String ext = null;
        if (fileName != null) {
            String problem = fileNameProblem(fileName);
            if (problem != null) {
                p.error("fileName", problem);
            } else {
                ext = extensionOf(fileName);
                if (!allowedExtensions(config).contains(ext)) {
                    p.error("fileName", "This file type is not allowed. Allowed: "
                            + config.get("files.allowedExtensions") + ".");
                    ext = null;
                }
            }
        }
        if (contentType != null && !CONTENT_TYPE.matcher(contentType).matches()) {
            p.error("contentType", "A content type such as text/plain is expected");
        }
        byte[] content = decodeContent(p, config);
        p.check();
        Connection c = ctx.connection();
        if (Sql.count(c, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'DOC_TYPE' AND LOOKUP_CODE = ? "
                + "AND ACTIVE_FLAG = 1", docType) == 0) {
            p.error("docType", "Not an allowed value");
            p.check();
        }
        if (!entityExists(c, type, entityId.intValue())) {
            throw ApiException.notFound(type.substring(0, 1) + type.substring(1).toLowerCase() + " " + entityId);
        }
        Map<String, Object> document = store(ctx, "doc/upload", type, entityId.intValue(), docType, fileName,
                contentType, description, content, ext);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("document", document);
        return out;
    }

    /**
     * Decodes {@code contentBase64} and enforces {@code files.maxBytes}. The length is checked before decoding so
     * an oversized body is never expanded in memory. The text is read from the raw map because Params.str trims and
     * limits the text to a size that does not fit a file.
     */
    private static byte[] decodeContent(Params p, Config config) {
        Object v = p.raw().get("contentBase64");
        if (v == null || (v instanceof String && ((String) v).trim().length() == 0)) {
            p.error("contentBase64", "Required");
            return null;
        }
        if (!(v instanceof String)) {
            p.error("contentBase64", "Text expected");
            return null;
        }
        long max = config.getInt("files.maxBytes", 1048576);
        String text = (String) v;
        long encodedMax = ((max + 2) / 3) * 4;
        // whitespace is ignored by the decoder; allow line breaks every 64 characters
        if (text.length() > encodedMax + encodedMax / 32 + 16) {
            p.error("contentBase64", "The file is larger than " + max + " bytes");
            return null;
        }
        byte[] data;
        try {
            data = Base64Codec.decode(text);
        } catch (IllegalArgumentException ex) {
            p.error("contentBase64", "The file content is not valid Base64");
            return null;
        }
        if (data.length == 0) {
            p.error("contentBase64", "The file is empty");
            return null;
        }
        if (data.length > max) {
            p.error("contentBase64", "The file is larger than " + max + " bytes");
            return null;
        }
        return data;
    }

    /** Null when the name is a plain file name; otherwise the reason. Path parts and special characters are refused. */
    static String fileNameProblem(String name) {
        if (name.length() == 0) {
            return "Required";
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < 32 || ch == 127 || ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' || ch == '"'
                    || ch == '<' || ch == '>' || ch == '|') {
                return "The file name must be a plain name without a folder, drive or special characters";
            }
        }
        if (name.indexOf("..") >= 0 || name.startsWith(".") || name.endsWith(".") || name.endsWith(" ")) {
            return "The file name is not valid";
        }
        int dot = name.lastIndexOf('.');
        if (dot < 1 || dot == name.length() - 1) {
            return "The file name needs an extension";
        }
        return null;
    }

    /** Lower-case extension after the last dot (call only for names that passed {@link #fileNameProblem}). */
    static String extensionOf(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase();
    }

    static Set<String> allowedExtensions(Config config) {
        Set<String> out = new HashSet<String>();
        String[] parts = config.get("files.allowedExtensions").split(",");
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i].trim().toLowerCase();
            if (s.startsWith(".")) {
                s = s.substring(1);
            }
            if (s.length() > 0) {
                out.add(s);
            }
        }
        return out;
    }

    static boolean entityExists(Connection c, String type, int id) throws SQLException {
        String sql;
        if ("CUSTOMER".equals(type)) {
            sql = "SELECT COUNT(*) FROM CUSTOMER WHERE CUSTOMER_ID = ?";
        } else if ("POLICY".equals(type)) {
            sql = "SELECT COUNT(*) FROM POLICY WHERE POLICY_ID = ?";
        } else if ("CLAIM".equals(type)) {
            sql = "SELECT COUNT(*) FROM CLAIM WHERE CLAIM_ID = ?";
        } else {
            return false;
        }
        return Sql.count(c, sql, Integer.valueOf(id)) > 0;
    }

    /**
     * Records the document in DOCUMENT, audits it and writes the file. The database work comes first and the file is
     * written last, so a failure while writing leaves nothing behind: the file is deleted and the caller's
     * transaction rolls back. (If the final commit of the request itself fails, one unreferenced file with a random
     * name stays in the folder; it holds no link to any record.)
     */
    static Map<String, Object> store(Ctx ctx, String auditAction, String entityType, int entityId, String docType,
            String fileName, String contentType, String description, byte[] content, String ext) throws Exception {
        File dir = storageDir(ctx.env().config());
        String stored = newStoredName(ext);
        File target = resolve(dir, stored);
        String hash = sha1Hex(content);
        Connection c = ctx.connection();
        int id = Sql.insert(c, "INSERT INTO DOCUMENT (ENTITY_TYPE, ENTITY_ID, DOC_TYPE, FILE_NAME, STORED_NAME, "
                + "CONTENT_TYPE, SIZE_BYTES, SHA1_HEX, DESCRIPTION, UPLOADED_BY, UPLOADED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                entityType, Integer.valueOf(entityId), docType, fileName, stored, contentType,
                Integer.valueOf(content.length), hash, description, ctx.username(), ctx.now());
        ctx.audit(auditAction, "DOCUMENT", Integer.valueOf(id), entityType + " " + entityId + ", " + docType + ", "
                + content.length + " bytes");
        ctx.failPoint("doc.upload.afterInsert");
        boolean written = false;
        OutputStream out = null;
        try {
            if (!target.createNewFile()) {
                throw new IllegalStateException("generated file name already exists");
            }
            out = new FileOutputStream(target);
            out.write(content);
            out.close();
            out = null;
            ctx.failPoint("doc.upload.afterFile");
            written = true;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // the original failure is the one that matters
                }
            }
            if (!written && !target.delete() && target.exists()) {
                target.deleteOnExit();
            }
        }
        return Sql.one(c, "SELECT " + PUBLIC_COLUMNS + " FROM DOCUMENT WHERE DOCUMENT_ID = ?", Integer.valueOf(id));
    }

    // ------------------------------------------------------------------ get

    private Map<String, Object> get(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("documentId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> row = Sql.one(c, "SELECT " + PUBLIC_COLUMNS + ", STORED_NAME FROM DOCUMENT "
                + "WHERE DOCUMENT_ID = ?", id);
        if (row == null) {
            throw ApiException.notFound("Document " + id);
        }
        String stored = (String) row.remove("storedName");
        int size = ((Number) row.get("sizeBytes")).intValue();
        byte[] bytes;
        try {
            bytes = readStored(ctx.env().config(), stored, size);
        } catch (IOException ex) {
            throw integrityFailure(ctx, id.intValue(), "the stored file is missing or unreadable");
        }
        if (!sha1Hex(bytes).equalsIgnoreCase(String.valueOf(row.get("sha1Hex")))) {
            throw integrityFailure(ctx, id.intValue(), "the stored file does not match its SHA-1");
        }
        ctx.audit("doc/get", "DOCUMENT", id, "downloaded " + size + " bytes");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("document", row);
        out.put("contentBase64", Base64Codec.encode(bytes));
        return out;
    }

    private static byte[] readStored(Config config, String stored, int expectedSize) throws IOException {
        File dir = storageDir(config);
        File file = resolve(dir, stored);
        if (!file.isFile() || file.length() != expectedSize || expectedSize > MAX_READ_BYTES) {
            throw new IOException("stored file does not match the record");
        }
        InputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(expectedSize);
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    /**
     * The failure is recorded on a second connection (AUDIT_LOG and ERROR_LOG), because the request's own
     * transaction is rolled back. The client message carries a reference and no path.
     */
    private static ApiException integrityFailure(Ctx ctx, int documentId, String what) {
        String corr = ctx.correlationId();
        Connection c = null;
        try {
            c = ctx.env().db().open();
            Audit.write(c, ctx.now(), ctx.username(), "doc/get", "DOCUMENT", String.valueOf(documentId),
                    Audit.FAILURE, "integrity check failed: " + what, corr);
            Sql.update(c, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, STACK_TEXT, USERNAME, "
                    + "CORRELATION_ID) VALUES (?,?,?,?,?,?)", ctx.now(), "doc/get",
                    Audit.trunc("Document " + documentId + ": " + what, 500), null, Audit.trunc(ctx.username(), 30),
                    Audit.trunc(corr, 40));
            c.commit();
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
        } finally {
            Db.closeQuietly(c);
        }
        return new ApiException(ApiProtocol.E_INTERNAL,
                "The stored document failed its integrity check. Reference " + corr + ".");
    }

    // ------------------------------------------------------------------ storage

    /** The canonical storage folder from {@code files.dir}, created when missing. */
    static File storageDir(Config config) throws IOException {
        File dir = new File(config.get("files.dir", "data/documents")).getAbsoluteFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("the document folder cannot be created");
        }
        return dir.getCanonicalFile();
    }

    /**
     * The file for a stored name inside the storage folder. Anything that is not exactly a generated name, or that
     * resolves outside the folder, is refused.
     */
    static File resolve(File canonicalDir, String storedName) throws IOException {
        if (storedName == null || !STORED_NAME.matcher(storedName).matches()) {
            throw new IOException("not a generated file name");
        }
        File file = new File(canonicalDir, storedName).getCanonicalFile();
        if (!canonicalDir.equals(file.getParentFile())) {
            throw new IOException("path leaves the document folder");
        }
        return file;
    }

    static String newStoredName(String ext) {
        byte[] r = new byte[16];
        RANDOM.nextBytes(r);
        StringBuilder sb = new StringBuilder(40);
        for (int i = 0; i < r.length; i++) {
            sb.append(HEX[(r[i] >> 4) & 15]).append(HEX[r[i] & 15]);
        }
        return sb.append('.').append(ext).toString();
    }

    static String sha1Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(data);
            StringBuilder sb = new StringBuilder(40);
            for (int i = 0; i < d.length; i++) {
                sb.append(HEX[(d[i] >> 4) & 15]).append(HEX[d[i] & 15]);
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 is not available");
        }
    }
}
