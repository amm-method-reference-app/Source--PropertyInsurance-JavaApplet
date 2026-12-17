package com.pinsure.server.customer;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Dates;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Module;
import com.pinsure.server.Params;
import com.pinsure.server.Sql;

/**
 * property/list, create, update. PROPERTY has no ROW_VERSION, so an update locks the owning customer row (the parent
 * row, as the contract asks for tables without a version) before it reads and writes.
 */
public final class PropertyModule implements Module {
    private static final Map<String, String> ACTIONS;

    static {
        Map<String, String> a = new LinkedHashMap<String, String>();
        a.put("list", "CUSTOMER_VIEW");
        a.put("create", "CUSTOMER_EDIT");
        a.put("update", "CUSTOMER_EDIT");
        ACTIONS = Collections.unmodifiableMap(a);
    }

    /** Fields the rating reads. Changing one while an ACTIVE or BOUND policy sits on the property is refused. */
    private static final String[] RATING_FIELDS = {"stateCode", "yearBuilt", "constructionType", "roofType", "roofYear",
        "protectionClass", "protectiveDevices", "territoryCode", "replacementValue", "priorClaims5yr"};

    private static final String[] PROPERTY_TYPES = {"SINGLE_FAMILY", "CONDO", "TOWNHOUSE", "MULTI_FAMILY", "MOBILE_HOME"};
    private static final String[] CONSTRUCTION = {"FRAME", "MASONRY", "SUPERIOR"};
    private static final String[] ROOFS = {"ASPHALT", "TILE", "METAL", "WOOD"};
    private static final String[] DEVICES = {"NONE", "SMOKE", "ALARM", "SPRINKLER"};

    public String name() {
        return "property";
    }

    public Map<String, String> actions() {
        return ACTIONS;
    }

    public Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception {
        if ("list".equals(action)) {
            return list(ctx, p);
        }
        if ("create".equals(action)) {
            return create(ctx, p);
        }
        if ("update".equals(action)) {
            return update(ctx, p);
        }
        throw ApiException.notFound("Operation property/" + action);
    }

    private Map<String, Object> list(Ctx ctx, Params p) throws Exception {
        Integer customerId = p.integer("customerId", true, 1, Integer.MAX_VALUE);
        p.check();
        Connection c = ctx.connection();
        requireCustomer(c, customerId.intValue());
        List<Map<String, Object>> rows = Sql.list(c, "SELECT * FROM PROPERTY WHERE CUSTOMER_ID = ? ORDER BY PROPERTY_ID",
                customerId);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rows", rows);
        out.put("count", Integer.valueOf(rows.size()));
        out.put("truncated", Boolean.FALSE);
        out.put("limit", Integer.valueOf(ctx.env().config().maxRows()));
        return out;
    }

    private static void requireCustomer(Connection c, int customerId) throws Exception {
        if (Sql.count(c, "SELECT COUNT(*) FROM CUSTOMER WHERE CUSTOMER_ID = ?", Integer.valueOf(customerId)) == 0) {
            throw ApiException.notFound("Customer");
        }
    }

    /** Parsed values. On update a value left out stays null here and is filled from the stored row. */
    private static final class Fields {
        String addressLine1;
        String city;
        String stateCode;
        String postalCode;
        String propertyType;
        Integer yearBuilt;
        Integer squareFeet;
        Integer stories;
        String constructionType;
        String roofType;
        Integer roofYear;
        Integer protectionClass;
        String protectiveDevices;
        String territoryCode;
        BigDecimal replacementValue;
        Integer priorClaims5yr;
    }

    private static Fields read(Params p, boolean required) {
        Fields f = new Fields();
        f.addressLine1 = p.str("addressLine1", required, 80);
        f.city = p.str("city", required, 50);
        f.stateCode = p.str("stateCode", required, 2);
        f.postalCode = p.str("postalCode", required, 10);
        f.propertyType = p.oneOf("propertyType", required, PROPERTY_TYPES);
        f.yearBuilt = p.integer("yearBuilt", required, 1800, 2100);
        f.squareFeet = p.integer("squareFeet", required, 1, 1000000);
        f.stories = p.integer("stories", required, 1, 6);
        f.constructionType = p.oneOf("constructionType", required, CONSTRUCTION);
        f.roofType = p.oneOf("roofType", required, ROOFS);
        f.roofYear = p.integer("roofYear", required, 1800, 2100);
        f.protectionClass = p.integer("protectionClass", required, 1, 10);
        f.protectiveDevices = p.oneOf("protectiveDevices", required, DEVICES);
        f.territoryCode = p.str("territoryCode", required, 10);
        f.replacementValue = p.money("replacementValue", required, new BigDecimal("0.01"),
                new BigDecimal("999999999999.99"));
        f.priorClaims5yr = p.integer("priorClaims5yr", required, 0, 99);
        return f;
    }

    private static void checkRules(Ctx ctx, Params p, Fields f) throws Exception {
        Connection c = ctx.connection();
        if (f.stateCode != null && Sql.count(c, "SELECT COUNT(*) FROM LOOKUP_VALUE WHERE CATEGORY = 'STATE' AND "
                + "LOOKUP_CODE = ? AND ACTIVE_FLAG = 1", f.stateCode) == 0) {
            p.error("stateCode", "Not a supported state");
        }
        if (f.territoryCode != null && Sql.count(c, "SELECT COUNT(*) FROM RATE_FACTOR WHERE "
                + "FACTOR_TYPE = 'TERRITORY' AND FACTOR_CODE = ?", f.territoryCode) == 0) {
            p.error("territoryCode", "Not a known territory");
        }
        if (f.yearBuilt != null && f.roofYear != null && f.roofYear.intValue() < f.yearBuilt.intValue()) {
            p.error("roofYear", "The roof cannot be older than the building");
        }
        int thisYear = Dates.year(ctx.today());
        if (f.yearBuilt != null && f.yearBuilt.intValue() > thisYear) {
            p.error("yearBuilt", "Cannot be in the future");
        }
        if (f.roofYear != null && f.roofYear.intValue() > thisYear) {
            p.error("roofYear", "Cannot be in the future");
        }
    }

    private Map<String, Object> create(Ctx ctx, Params p) throws Exception {
        Integer customerId = p.integer("customerId", true, 1, Integer.MAX_VALUE);
        Fields f = read(p, true);
        p.check();
        checkRules(ctx, p, f);
        p.check();
        Connection c = ctx.connection();
        requireCustomer(c, customerId.intValue());
        int id = Sql.insert(c, "INSERT INTO PROPERTY (CUSTOMER_ID, ADDRESS_LINE1, CITY, STATE_CODE, POSTAL_CODE, "
                + "PROPERTY_TYPE, YEAR_BUILT, SQUARE_FEET, STORIES, CONSTRUCTION_TYPE, ROOF_TYPE, ROOF_YEAR, "
                + "PROTECTION_CLASS, PROTECTIVE_DEVICES, TERRITORY_CODE, REPLACEMENT_VALUE, PRIOR_CLAIMS_5YR, "
                + "CREATED_AT, CREATED_BY) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", customerId, f.addressLine1,
                f.city, f.stateCode, f.postalCode, f.propertyType, f.yearBuilt, f.squareFeet, f.stories,
                f.constructionType, f.roofType, f.roofYear, f.protectionClass, f.protectiveDevices, f.territoryCode,
                f.replacementValue, f.priorClaims5yr, ctx.now(), ctx.username());
        ctx.audit("property/create", "PROPERTY", Integer.valueOf(id), "customer " + customerId);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("property", load(c, id));
        return out;
    }

    private static Map<String, Object> load(Connection c, int id) throws Exception {
        Map<String, Object> row = Sql.one(c, "SELECT * FROM PROPERTY WHERE PROPERTY_ID = ?", Integer.valueOf(id));
        if (row == null) {
            throw ApiException.notFound("Property");
        }
        return row;
    }

    private Map<String, Object> update(Ctx ctx, Params p) throws Exception {
        Integer id = p.integer("propertyId", true, 1, Integer.MAX_VALUE);
        Fields f = read(p, false);
        p.check();
        Connection c = ctx.connection();
        Map<String, Object> cur = load(c, id.intValue());
        // Lock the owning customer row first, then read the property again under the lock.
        Sql.update(c, "UPDATE CUSTOMER SET ROW_VERSION = ROW_VERSION + 1 WHERE CUSTOMER_ID = ?", cur.get("customerId"));
        cur = load(c, id.intValue());
        Fields m = merge(cur, f);
        checkRules(ctx, p, m);
        p.check();
        if (changesRating(cur, m) && Sql.count(c, "SELECT COUNT(*) FROM POLICY WHERE PROPERTY_ID = ? AND STATUS_CODE IN "
                + "('ACTIVE','BOUND')", id) > 0) {
            throw ApiException.state("This property has an active or bound policy, so rating fields cannot change.");
        }
        Sql.update(c, "UPDATE PROPERTY SET ADDRESS_LINE1 = ?, CITY = ?, STATE_CODE = ?, POSTAL_CODE = ?, PROPERTY_TYPE = ?, "
                + "YEAR_BUILT = ?, SQUARE_FEET = ?, STORIES = ?, CONSTRUCTION_TYPE = ?, ROOF_TYPE = ?, ROOF_YEAR = ?, "
                + "PROTECTION_CLASS = ?, PROTECTIVE_DEVICES = ?, TERRITORY_CODE = ?, REPLACEMENT_VALUE = ?, "
                + "PRIOR_CLAIMS_5YR = ? WHERE PROPERTY_ID = ?", m.addressLine1, m.city, m.stateCode, m.postalCode,
                m.propertyType, m.yearBuilt, m.squareFeet, m.stories, m.constructionType, m.roofType, m.roofYear,
                m.protectionClass, m.protectiveDevices, m.territoryCode, m.replacementValue, m.priorClaims5yr, id);
        ctx.audit("property/update", "PROPERTY", id, "updated");
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("property", load(c, id.intValue()));
        return out;
    }

    private static Fields merge(Map<String, Object> cur, Fields f) {
        Fields m = new Fields();
        m.addressLine1 = f.addressLine1 != null ? f.addressLine1 : (String) cur.get("addressLine1");
        m.city = f.city != null ? f.city : (String) cur.get("city");
        m.stateCode = f.stateCode != null ? f.stateCode : ((String) cur.get("stateCode")).trim();
        m.postalCode = f.postalCode != null ? f.postalCode : (String) cur.get("postalCode");
        m.propertyType = f.propertyType != null ? f.propertyType : (String) cur.get("propertyType");
        m.yearBuilt = f.yearBuilt != null ? f.yearBuilt : (Integer) cur.get("yearBuilt");
        m.squareFeet = f.squareFeet != null ? f.squareFeet : (Integer) cur.get("squareFeet");
        m.stories = f.stories != null ? f.stories : (Integer) cur.get("stories");
        m.constructionType = f.constructionType != null ? f.constructionType : (String) cur.get("constructionType");
        m.roofType = f.roofType != null ? f.roofType : (String) cur.get("roofType");
        m.roofYear = f.roofYear != null ? f.roofYear : (Integer) cur.get("roofYear");
        m.protectionClass = f.protectionClass != null ? f.protectionClass : (Integer) cur.get("protectionClass");
        m.protectiveDevices = f.protectiveDevices != null ? f.protectiveDevices : (String) cur.get("protectiveDevices");
        m.territoryCode = f.territoryCode != null ? f.territoryCode : (String) cur.get("territoryCode");
        m.replacementValue = f.replacementValue != null ? f.replacementValue : (BigDecimal) cur.get("replacementValue");
        m.priorClaims5yr = f.priorClaims5yr != null ? f.priorClaims5yr : (Integer) cur.get("priorClaims5yr");
        return m;
    }

    private static boolean changesRating(Map<String, Object> cur, Fields m) {
        Map<String, Object> next = new LinkedHashMap<String, Object>();
        next.put("stateCode", m.stateCode);
        next.put("yearBuilt", m.yearBuilt);
        next.put("constructionType", m.constructionType);
        next.put("roofType", m.roofType);
        next.put("roofYear", m.roofYear);
        next.put("protectionClass", m.protectionClass);
        next.put("protectiveDevices", m.protectiveDevices);
        next.put("territoryCode", m.territoryCode);
        next.put("replacementValue", m.replacementValue);
        next.put("priorClaims5yr", m.priorClaims5yr);
        for (int i = 0; i < RATING_FIELDS.length; i++) {
            Object a = cur.get(RATING_FIELDS[i]);
            Object b = next.get(RATING_FIELDS[i]);
            if (a instanceof String) {
                a = ((String) a).trim();
            }
            boolean same = a instanceof BigDecimal && b instanceof BigDecimal
                    ? ((BigDecimal) a).compareTo((BigDecimal) b) == 0 : (a == null ? b == null : a.equals(b));
            if (!same) {
                return true;
            }
        }
        return false;
    }
}
