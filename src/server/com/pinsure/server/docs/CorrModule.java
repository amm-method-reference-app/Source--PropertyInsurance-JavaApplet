package com.pinsure.server.docs;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pinsure.common.Dates;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * corr/templates, corr/preview, corr/generate, corr/list. A DOC_TEMPLATE is merged with the data of a customer,
 * policy or claim. The merge fields are {{customerName}} {{policyNo}} {{claimNo}} {{today}} {{amountDue}}
 * {{dueDate}}; the text is scanned once, so a value that itself contains "{{...}}" is never expanded again.
 * A template that needs a field the record cannot supply (for example {{claimNo}} on a policy) is refused, not
 * printed with a hole in it. generate stores a CORRESPONDENCE row and the same text as a LETTER document of the
 * record, and audits both.
 */
public final class CorrModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("templates", "DOC_VIEW");
        a.put("preview", "DOC_VIEW");
        a.put("generate", "DOC_EDIT");
        a.put("list", "DOC_VIEW");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final String[] MERGE_TYPES = {"CUSTOMER", "POLICY", "CLAIM"};
    private static final String[] LIST_TYPES = {"CUSTOMER", "POLICY", "CLAIM", "INVOICE"};
    private static final Pattern FIELD = Pattern.compile("\\{\\{([A-Za-z]{1,30})\\}\\}");
    private static final String NOT_APPLICABLE = "n/a";

    /** The merged text of one letter. */
    static final class Letter {
        String templateCode;
        String subject;
        String body;
        String recipient;
    }

    public String name() {
        return "corr";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("templates".equals(action)) {
            return templates(ctx, p);
        }
        if ("preview".equals(action)) {
            return preview(ctx, p);
        }
        if ("generate".equals(action)) {
            return generate(ctx, p);
        }
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        throw ApiException.notFound("Operation corr/" + action);
    }

    // ------------------------------------------------------------------ templates and list

    private Map<String, Object> templates(Ctx ctx, Params p) throws SQLException {
        int limit = p.limit(ctx.env().config());
        p.check();
        return DocModule.listResponse(ctx.connection(), "SELECT TEMPLATE_CODE, TEMPLATE_NAME, SUBJECT_TEXT FROM "
                + "DOC_TEMPLATE WHERE ACTIVE_FLAG = 1 ORDER BY TEMPLATE_CODE", limit);
    }

    private Map<String, Object> list(Ctx ctx, Params p) throws SQLException {
        String type = p.oneOf("entityType", true, LIST_TYPES);
        Integer id = p.integer("entityId", true, 1, Integer.MAX_VALUE);
        int limit = p.limit(ctx.env().config());
        p.check();
        return DocModule.listResponse(ctx.connection(), "SELECT CORR_ID, TEMPLATE_CODE, ENTITY_TYPE, ENTITY_ID, "
                + "RECIPIENT_NAME, SUBJECT_TEXT, BODY_TEXT, STATUS_CODE, CREATED_AT, CREATED_BY FROM CORRESPONDENCE "
                + "WHERE ENTITY_TYPE = ? AND ENTITY_ID = ? ORDER BY CREATED_AT DESC, CORR_ID DESC", limit, type, id);
    }

    // ------------------------------------------------------------------ preview and generate

    private Map<String, Object> preview(Ctx ctx, Params p) throws SQLException {
        String code = p.str("templateCode", true, 20);
        String type = p.oneOf("entityType", true, MERGE_TYPES);
        Integer id = p.integer("entityId", true, 1, Integer.MAX_VALUE);
        p.check();
        Letter letter = render(ctx, code, type, id.intValue());
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("subject", letter.subject);
        out.put("body", letter.body);
        out.put("recipient", letter.recipient);
        return out;
    }

    private Map<String, Object> generate(Ctx ctx, Params p) throws Exception {
        String code = p.str("templateCode", true, 20);
        String type = p.oneOf("entityType", true, MERGE_TYPES);
        Integer id = p.integer("entityId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Letter letter = render(ctx, code, type, id.intValue());
        int corrId = Sql.insert(c, "INSERT INTO CORRESPONDENCE (TEMPLATE_CODE, ENTITY_TYPE, ENTITY_ID, RECIPIENT_NAME, "
                + "SUBJECT_TEXT, BODY_TEXT, STATUS_CODE, CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,'GENERATED',?,?)",
                letter.templateCode, type, id, letter.recipient, letter.subject, letter.body, ctx.now(),
                ctx.username());
        ctx.audit("corr/generate", "CORRESPONDENCE", Integer.valueOf(corrId),
                letter.templateCode + " for " + type + " " + id);
        ctx.failPoint("corr.generate.afterInsert");
        String text = letter.subject + "\n\n" + letter.body + "\n";
        Map<String, Object> document = DocModule.store(ctx, "corr/document", type, id.intValue(), "LETTER",
                letter.templateCode + "-" + corrId + ".txt", "text/plain", Audit.trunc(letter.subject, 200),
                text.getBytes("UTF-8"), "txt");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("correspondence", Sql.one(c, "SELECT CORR_ID, TEMPLATE_CODE, ENTITY_TYPE, ENTITY_ID, RECIPIENT_NAME, "
                + "SUBJECT_TEXT, BODY_TEXT, STATUS_CODE, CREATED_AT, CREATED_BY FROM CORRESPONDENCE WHERE CORR_ID = ?",
                Integer.valueOf(corrId)));
        out.put("document", document);
        return out;
    }

    /** Loads the template and the record and merges them. Throws the contract errors; writes nothing. */
    private Letter render(Ctx ctx, String code, String type, int entityId) throws SQLException {
        Connection c = ctx.connection();
        Map<String, Object> template = Sql.one(c, "SELECT TEMPLATE_CODE, SUBJECT_TEXT, BODY_TEXT, ACTIVE_FLAG "
                + "FROM DOC_TEMPLATE WHERE TEMPLATE_CODE = ?", code);
        if (template == null) {
            throw ApiException.notFound("Template " + code);
        }
        if (((Number) template.get("activeFlag")).intValue() != 1) {
            throw ApiException.state("Template " + code + " is not active.");
        }
        Map<String, String> values = mergeValues(ctx, type, entityId);
        Letter letter = new Letter();
        letter.templateCode = (String) template.get("templateCode");
        // The seeded templates hold a backslash and an n for a line break: turn those into real line breaks first,
        // so a backslash-n inside a merged value is left alone.
        letter.subject = merge(lineBreaks((String) template.get("subjectText")), values, code);
        letter.body = merge(lineBreaks((String) template.get("bodyText")), values, code);
        if (letter.subject.length() > 120 || letter.body.length() > 3000) {
            throw ApiException.limit("The merged letter is longer than the allowed 120 characters for the subject "
                    + "or 3000 for the body.");
        }
        letter.recipient = values.get("customerName");
        return letter;
    }

    static String lineBreaks(String text) {
        return text.replace("\\r\\n", "\n").replace("\\n", "\n");
    }

    /** One pass over the text: each {{field}} is replaced by its value or the call is refused. */
    static String merge(String text, Map<String, String> values, String templateCode) {
        Matcher m = FIELD.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String field = m.group(1);
            if (!"customerName".equals(field) && !"policyNo".equals(field) && !"claimNo".equals(field)
                    && !"today".equals(field) && !"amountDue".equals(field) && !"dueDate".equals(field)) {
                throw ApiException.state("Template " + templateCode + " uses the unknown merge field " + field + ".");
            }
            String v = values.get(field);
            if (v == null) {
                throw ApiException.validation("Template " + templateCode + " needs " + field
                        + ", which this record does not have. Choose a policy or claim.");
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * The merge values for a customer, policy or claim. A key that is absent means the record cannot supply that
     * field. amountDue and dueDate come from the policy's earliest unpaid invoice (balance = amount due + late fee
     * - amount paid); a policy still at QUOTE or REFERRED has no invoices, so its total premium and effective date
     * are used; otherwise nothing is due and the amount is 0.00.
     */
    private Map<String, String> mergeValues(Ctx ctx, String type, int id) throws SQLException {
        Connection c = ctx.connection();
        Map<String, String> v = new LinkedHashMap<String, String>();
        v.put("today", Dates.format(ctx.today()));
        Integer policyId = null;
        if ("CUSTOMER".equals(type)) {
            Map<String, Object> row = Sql.one(c, "SELECT FIRST_NAME, LAST_NAME FROM CUSTOMER WHERE CUSTOMER_ID = ?",
                    Integer.valueOf(id));
            if (row == null) {
                throw ApiException.notFound("Customer " + id);
            }
            v.put("customerName", fullName(row));
            return v;
        }
        if ("POLICY".equals(type)) {
            Map<String, Object> row = Sql.one(c, "SELECT P.POLICY_ID, P.POLICY_NO, C.FIRST_NAME, C.LAST_NAME "
                    + "FROM POLICY P JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID WHERE P.POLICY_ID = ?",
                    Integer.valueOf(id));
            if (row == null) {
                throw ApiException.notFound("Policy " + id);
            }
            v.put("customerName", fullName(row));
            v.put("policyNo", (String) row.get("policyNo"));
            policyId = (Integer) row.get("policyId");
        } else {
            Map<String, Object> row = Sql.one(c, "SELECT CL.CLAIM_NO, P.POLICY_ID, P.POLICY_NO, C.FIRST_NAME, "
                    + "C.LAST_NAME FROM CLAIM CL JOIN POLICY P ON P.POLICY_ID = CL.POLICY_ID "
                    + "JOIN CUSTOMER C ON C.CUSTOMER_ID = P.CUSTOMER_ID WHERE CL.CLAIM_ID = ?", Integer.valueOf(id));
            if (row == null) {
                throw ApiException.notFound("Claim " + id);
            }
            v.put("customerName", fullName(row));
            v.put("policyNo", (String) row.get("policyNo"));
            v.put("claimNo", (String) row.get("claimNo"));
            policyId = (Integer) row.get("policyId");
        }
        addAmountDue(c, v, policyId);
        return v;
    }

    private static void addAmountDue(Connection c, Map<String, String> v, Integer policyId) throws SQLException {
        Map<String, Object> inv = Sql.one(c, "SELECT AMOUNT_DUE, LATE_FEE_AMT, AMOUNT_PAID, DUE_DATE FROM INVOICE "
                + "WHERE POLICY_ID = ? AND STATUS_CODE IN ('OPEN','PARTIAL') ORDER BY DUE_DATE, INSTALLMENT_NO",
                policyId);
        if (inv != null) {
            BigDecimal balance = Money.round(((BigDecimal) inv.get("amountDue")).add((BigDecimal) inv.get("lateFeeAmt"))
                    .subtract((BigDecimal) inv.get("amountPaid")));
            if (balance.signum() < 0) {
                balance = Money.ZERO;
            }
            v.put("amountDue", Money.format(balance));
            v.put("dueDate", Dates.format((java.util.Date) inv.get("dueDate")));
            return;
        }
        Map<String, Object> pol = Sql.one(c, "SELECT STATUS_CODE, TOTAL_PREMIUM, EFFECTIVE_DATE FROM POLICY "
                + "WHERE POLICY_ID = ?", policyId);
        String status = (String) pol.get("statusCode");
        if ("QUOTE".equals(status) || "REFERRED".equals(status)) {
            v.put("amountDue", Money.format((BigDecimal) pol.get("totalPremium")));
            v.put("dueDate", Dates.format((java.util.Date) pol.get("effectiveDate")));
        } else {
            v.put("amountDue", Money.format(Money.ZERO));
            v.put("dueDate", NOT_APPLICABLE);
        }
    }

    private static String fullName(Map<String, Object> row) {
        return Audit.trunc(row.get("firstName") + " " + row.get("lastName"), 100);
    }
}
