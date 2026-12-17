package com.pinsure.server.customer;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Dates;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;
import com.pinsure.server.policy.PolicyService;

/** customer/search, get, create, update, deactivate. */
public final class CustomerModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("search", "CUSTOMER_VIEW");
        a.put("get", "CUSTOMER_VIEW");
        a.put("create", "CUSTOMER_EDIT");
        a.put("update", "CUSTOMER_EDIT");
        a.put("deactivate", "CUSTOMER_EDIT");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    private static final String COLUMNS = "CUSTOMER_ID, CUSTOMER_NO, FIRST_NAME, LAST_NAME, DATE_OF_BIRTH, EMAIL, PHONE, "
            + "ADDRESS_LINE1, ADDRESS_LINE2, CITY, STATE_CODE, POSTAL_CODE, CREDIT_SCORE, RISK_TIER, STATUS_CODE, "
            + "ROW_VERSION, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY";

    public String name() {
        return "customer";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("search".equals(action)) {
            return search(ctx, p);
        }
        if ("get".equals(action)) {
            return get(ctx, p);
        }
        if ("create".equals(action)) {
            return create(ctx, p);
        }
        if ("update".equals(action)) {
            return update(ctx, p);
        }
        if ("deactivate".equals(action)) {
            return deactivate(ctx, p);
        }
        throw ApiException.notFound("Operation customer/" + action);
    }

    /** Risk tier from the credit score: 750 and above PREFERRED, 650 and above STANDARD, else SUBSTANDARD. */
    public static String riskTier(int creditScore) {
        if (creditScore >= 750) {
            return "PREFERRED";
        }
        return creditScore >= 650 ? "STANDARD" : "SUBSTANDARD";
    }

    private Map<String, Object> search(Ctx ctx, Params p) throws Exception {
        String last = p.str("lastName", false, 60);
        String first = p.str("firstName", false, 40);
        String no = p.str("customerNo", false, 20);
        String postal = p.str("postalCode", false, 10);
        String email = p.str("email", false, 100);
        int limit = p.limit(ctx.env().config());
        if (last == null && first == null && no == null && postal == null && email == null) {
            p.error("lastName", "Enter at least one search field");
        }
        p.check();
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM CUSTOMER WHERE 1 = 1");
        List<Object> args = new ArrayList<Object>();
        like(sql, args, "LAST_NAME", last);
        like(sql, args, "FIRST_NAME", first);
        like(sql, args, "CUSTOMER_NO", no);
        like(sql, args, "POSTAL_CODE", postal);
        like(sql, args, "EMAIL", email);
        sql.append(" ORDER BY LAST_NAME, FIRST_NAME, CUSTOMER_ID");
        return PolicyService.listResponse(ctx.connection(), sql.toString(), limit, args);
    }

    private static void like(StringBuilder sql, List<Object> args, String column, String value) {
        if (value != null) {
            sql.append(" AND UPPER(").append(column).append(") LIKE ? ESCAPE '\\'");
            args.add(Sql.likePrefix(value));
        }
    }

    private Map<String, Object> get(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("customerId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> cust = load(c, id.intValue());
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("customer", cust);
        out.put("properties", Sql.list(c, "SELECT * FROM PROPERTY WHERE CUSTOMER_ID = ? ORDER BY PROPERTY_ID", id));
        out.put("policies", Sql.list(c, "SELECT POLICY_ID, POLICY_NO, POLICY_TYPE, STATUS_CODE, EFFECTIVE_DATE, "
                + "EXPIRATION_DATE, TOTAL_PREMIUM, RENEWAL_STATUS FROM POLICY WHERE CUSTOMER_ID = ? "
                + "ORDER BY EFFECTIVE_DATE DESC, POLICY_ID DESC", id));
        out.put("history", Sql.listMax(c, "SELECT AUDIT_ID, EVENT_TIME, USERNAME, ACTION_CODE, OUTCOME, DETAIL "
                + "FROM AUDIT_LOG WHERE ENTITY_TYPE = 'CUSTOMER' AND ENTITY_ID = ? ORDER BY EVENT_TIME DESC, AUDIT_ID DESC",
                50, id.toString()));
        return out;
    }

    static Map<String, Object> load(Connection c, int id) throws Exception {
        Map<String, Object> cust = Sql.one(c, "SELECT " + COLUMNS + " FROM CUSTOMER WHERE CUSTOMER_ID = ?",
                Integer.valueOf(id));
        if (cust == null) {
            throw ApiException.notFound("Customer");
        }
        return cust;
    }

    /** Field values shared by create and update; on update a field left out keeps its stored value. */
    private static final class Fields {
        String firstName;
        String lastName;
        java.sql.Date dateOfBirth;
        String email;
        String phone;
        String addressLine1;
        String addressLine2;
        String city;
        String stateCode;
        String postalCode;
        Integer creditScore;
    }

    private static Fields read(Params p, boolean required) {
        Fields f = new Fields();
        f.firstName = p.str("firstName", required, 40);
        f.lastName = p.str("lastName", required, 60);
        f.dateOfBirth = p.date("dateOfBirth", required);
        f.email = p.str("email", false, 100);
        f.phone = p.str("phone", false, 20);
        f.addressLine1 = p.str("addressLine1", required, 80);
        f.addressLine2 = p.str("addressLine2", false, 80);
        f.city = p.str("city", required, 50);
        f.stateCode = p.str("stateCode", required, 2);
        f.postalCode = p.str("postalCode", required, 10);
        f.creditScore = p.integer("creditScore", required, 300, 850);
        if (f.email != null && (f.email.indexOf('@') < 1 || f.email.indexOf('@') == f.email.length() - 1)) {
            p.error("email", "Not a valid e-mail address");
        }
        return f;
    }

    private static void checkRules(Ctx ctx, Params p, Fields f) throws Exception {
        if (f.stateCode != null && Sql.count(ctx.connection(), "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'STATE' "
                + "AND LOOKUP_CODE = ? AND ACTIVE_FLAG = 1", f.stateCode) == 0) {
            p.error("stateCode", "Not a supported state");
        }
        if (f.dateOfBirth != null) {
            // Whole days: today() is at noon while a parsed date is at midnight, so before() is not safe here.
            if (Dates.daysBetween(f.dateOfBirth, ctx.today()) <= 0) {
                p.error("dateOfBirth", "Must be in the past");
            } else if (age(f.dateOfBirth, ctx.today()) < 18) {
                p.error("dateOfBirth", "Customer must be at least 18 years old");
            }
        }
    }

    static int age(java.sql.Date dob, java.sql.Date today) {
        Calendar b = Calendar.getInstance();
        b.setTime(dob);
        Calendar t = Calendar.getInstance();
        t.setTime(today);
        int years = t.get(Calendar.YEAR) - b.get(Calendar.YEAR);
        if (t.get(Calendar.MONTH) < b.get(Calendar.MONTH)
                || (t.get(Calendar.MONTH) == b.get(Calendar.MONTH)
                        && t.get(Calendar.DAY_OF_MONTH) < b.get(Calendar.DAY_OF_MONTH))) {
            years--;
        }
        return years;
    }

    private Map<String, Object> create(Ctx ctx, Params p) throws Exception {
        Fields f = read(p, true);
        boolean force = p.bool("force");
        p.check();
        checkRules(ctx, p, f);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> dup = Sql.one(c, "SELECT CUSTOMER_NO FROM CUSTOMER WHERE UPPER(LAST_NAME) = ? AND "
                + "UPPER(FIRST_NAME) = ? AND DATE_OF_BIRTH = ? AND POSTAL_CODE = ? ORDER BY CUSTOMER_ID",
                f.lastName.toUpperCase(), f.firstName.toUpperCase(), f.dateOfBirth, f.postalCode);
        if (dup != null && !force) {
            throw new ApiException(ApiProtocol.E_DUPLICATE, "A customer with the same name, date of birth and postal "
                    + "code already exists: " + dup.get("customerNo") + ".");
        }
        String no = ctx.nextNumber("CUSTOMER");
        int id = Sql.insert(c, "INSERT INTO CUSTOMER (CUSTOMER_NO, FIRST_NAME, LAST_NAME, DATE_OF_BIRTH, EMAIL, PHONE, "
                + "ADDRESS_LINE1, ADDRESS_LINE2, CITY, STATE_CODE, POSTAL_CODE, CREDIT_SCORE, RISK_TIER, STATUS_CODE, "
                + "ROW_VERSION, CREATED_AT, CREATED_BY, UPDATED_AT, UPDATED_BY) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'ACTIVE',1,?,?,?,?)", no, f.firstName, f.lastName, f.dateOfBirth,
                f.email, f.phone, f.addressLine1, f.addressLine2, f.city, f.stateCode, f.postalCode, f.creditScore,
                riskTier(f.creditScore.intValue()), ctx.now(), ctx.username(), ctx.now(), ctx.username());
        ctx.audit("customer/create", "CUSTOMER", Integer.valueOf(id), "created " + no + (dup != null ? " (forced)" : ""));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("customer", load(c, id));
        return out;
    }

    private Map<String, Object> update(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("customerId", true, 1, Integer.MAX_VALUE);
        Integer version = p.integer("rowVersion", true, 0, Integer.MAX_VALUE);
        Fields f = read(p, false);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> cur = lockVersion(c, id.intValue(), version.intValue());
        Fields m = merge(cur, f);
        checkRules(ctx, p, m);
        p.check();
        Sql.update(c, "UPDATE CUSTOMER SET FIRST_NAME = ?, LAST_NAME = ?, DATE_OF_BIRTH = ?, EMAIL = ?, PHONE = ?, "
                + "ADDRESS_LINE1 = ?, ADDRESS_LINE2 = ?, CITY = ?, STATE_CODE = ?, POSTAL_CODE = ?, CREDIT_SCORE = ?, "
                + "RISK_TIER = ?, UPDATED_AT = ?, UPDATED_BY = ? WHERE CUSTOMER_ID = ?", m.firstName, m.lastName,
                m.dateOfBirth, m.email, m.phone, m.addressLine1, m.addressLine2, m.city, m.stateCode, m.postalCode,
                m.creditScore, riskTier(m.creditScore.intValue()), ctx.now(), ctx.username(), id);
        ctx.audit("customer/update", "CUSTOMER", id, "updated " + cur.get("customerNo"));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("customer", load(c, id.intValue()));
        return out;
    }

    private static Fields merge(Map<String, Object> cur, Fields f) {
        Fields m = new Fields();
        m.firstName = f.firstName != null ? f.firstName : (String) cur.get("firstName");
        m.lastName = f.lastName != null ? f.lastName : (String) cur.get("lastName");
        m.dateOfBirth = f.dateOfBirth != null ? f.dateOfBirth : (java.sql.Date) cur.get("dateOfBirth");
        m.email = f.email != null ? f.email : (String) cur.get("email");
        m.phone = f.phone != null ? f.phone : (String) cur.get("phone");
        m.addressLine1 = f.addressLine1 != null ? f.addressLine1 : (String) cur.get("addressLine1");
        m.addressLine2 = f.addressLine2 != null ? f.addressLine2 : (String) cur.get("addressLine2");
        m.city = f.city != null ? f.city : (String) cur.get("city");
        m.stateCode = f.stateCode != null ? f.stateCode : ((String) cur.get("stateCode")).trim();
        m.postalCode = f.postalCode != null ? f.postalCode : (String) cur.get("postalCode");
        m.creditScore = f.creditScore != null ? f.creditScore : (Integer) cur.get("creditScore");
        return m;
    }

    /** Takes the row lock at the expected version: E_CONFLICT when stale, E_NOT_FOUND when missing. */
    private static Map<String, Object> lockVersion(Connection c, int id, int version) throws Exception {
        int n = Sql.update(c, "UPDATE CUSTOMER SET ROW_VERSION = ROW_VERSION + 1 WHERE CUSTOMER_ID = ? AND ROW_VERSION = ?",
                Integer.valueOf(id), Integer.valueOf(version));
        if (n == 0) {
            load(c, id);
            throw ApiException.conflict("This customer was changed by someone else. Reload it and try again.");
        }
        return load(c, id);
    }

    private Map<String, Object> deactivate(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("customerId", true, 1, Integer.MAX_VALUE);
        Integer version = p.integer("rowVersion", true, 0, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> cur = lockVersion(c, id.intValue(), version.intValue());
        if (!"ACTIVE".equals(cur.get("statusCode"))) {
            throw ApiException.state("This customer is already inactive.");
        }
        long open = Sql.count(c, "SELECT COUNT(*) FROM POLICY WHERE CUSTOMER_ID = ? AND STATUS_CODE IN "
                + "('QUOTE','REFERRED','BOUND','ACTIVE')", id);
        if (open > 0) {
            throw ApiException.state("The customer still has " + open + " open or in-force policies.");
        }
        Sql.update(c, "UPDATE CUSTOMER SET STATUS_CODE = 'INACTIVE', UPDATED_AT = ?, UPDATED_BY = ? WHERE CUSTOMER_ID = ?",
                ctx.now(), ctx.username(), id);
        ctx.audit("customer/deactivate", "CUSTOMER", id, "deactivated " + cur.get("customerNo"));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("customer", load(c, id.intValue()));
        return out;
    }
}
