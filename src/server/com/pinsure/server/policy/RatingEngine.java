package com.pinsure.server.policy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Dates;
import com.pinsure.common.Json;
import com.pinsure.common.Money;
import com.pinsure.server.ApiException;
import com.pinsure.server.Ctx;
import com.pinsure.server.Sql;

/**
 * Premium calculation and underwriting triggers for one quote. The class reads the rate tables and writes nothing.
 *
 * <p>Formula (money is scale 2, HALF_UP, each line rounded before the lines are summed):
 * <pre>
 *   line(c)  = limit(c) / 1000 x RATE_PER_1000(type, state, construction) x RATE_MULT(c) x F
 *   F        = product of the factors AGE_BAND, ROOF_AGE, ROOF_TYPE, PROTECTION, DEDUCTIBLE, CREDIT, CLAIMS,
 *              DEVICES, TERRITORY, MULTIPOLICY and TERM
 *   subtotal = sum of line(c)
 *   base     = max(subtotal, MIN_PREMIUM)              (minimum premium floor; the top-up is shown separately)
 *   tax      = base x TAX_RATE                          (APP_CONFIG)
 *   fee      = POLICY_FEE                               (APP_CONFIG)
 *   total    = base + tax + fee
 * </pre>
 * TIV is the sum of the four property coverages (DWELL, OTHSTR, PERSPROP, LOSSUSE); liability and medical payments
 * are not part of it.
 *
 * <p>Outcome: any decline reason gives DECLINED; otherwise any referral reason gives REFERRED; otherwise QUOTE.
 * A moratorium does not change the outcome here; it is reported in the worksheet and refused at bind.
 */
public final class RatingEngine {
    public static final String QUOTE = "QUOTE";
    public static final String REFERRED = "REFERRED";
    public static final String DECLINED = "DECLINED";

    /** Largest value stored in POLICY.RATING_DETAIL. */
    public static final int DETAIL_MAX = 2000;

    private static final BigDecimal THOUSAND = new BigDecimal("1000");
    private static final List<String> TIV_CODES = Arrays.asList("DWELL", "OTHSTR", "PERSPROP", "LOSSUSE");

    /** One requested coverage with its limit. */
    public static final class Coverage {
        public final String code;
        public final BigDecimal limit;

        public Coverage(String code, BigDecimal limit) {
            this.code = code;
            this.limit = limit;
        }
    }

    /** Everything the calculation needs, already validated for shape by the caller. */
    public static final class Input {
        public String policyType;
        public String stateCode;
        public String constructionType;
        public String roofType;
        public String protectiveDevices;
        public String territoryCode;
        public String riskTier;
        public int yearBuilt;
        public int roofYear;
        public int protectionClass;
        public int priorClaims5yr;
        public int creditScore;
        public int customerId;
        /** Null for a new quote; the policy's own id for a requote or renewal, so it does not count as another policy. */
        public Integer policyId;
        /** For a renewal, the expiring policy; it does not count as another policy either. */
        public Integer priorPolicyId;
        public int termMonths;
        public int deductible;
        public BigDecimal replacementValue;
        public java.sql.Date effectiveDate;
        public List<Coverage> coverages = new ArrayList<Coverage>();
    }

    private RatingEngine() {
    }

    /** A validation error on one named field. */
    public static ApiException fieldError(String field, String message) {
        Map<String, String> fields = new LinkedHashMap<String, String>();
        fields.put(field, message);
        return new ApiException(ApiProtocol.E_VALIDATION, "Please correct the highlighted fields.", fields);
    }

    /** Computes the worksheet (lines, factors, floor, tax, fee, total, triggers, moratorium, outcome). */
    public static Map<String, Object> rate(Ctx ctx, Input in) throws Exception {
        Connection c = ctx.connection();
        Map<String, Map<String, Object>> covRates = coverageRates(c);
        validateCoverages(in, covRates);

        Map<String, Object> rb = Sql.one(c, "SELECT RATE_PER_1000, MIN_PREMIUM FROM RATE_BASE WHERE POLICY_TYPE = ? "
                + "AND STATE_CODE = ? AND CONSTRUCTION_TYPE = ?", in.policyType, in.stateCode, in.constructionType);
        if (rb == null) {
            throw fieldError("stateCode", "No rate is filed for this policy type, state and construction.");
        }
        BigDecimal rate = (BigDecimal) rb.get("ratePer1000");
        BigDecimal minPremium = (BigDecimal) rb.get("minPremium");

        int year = Dates.year(in.effectiveDate);
        int age = Math.max(0, year - in.yearBuilt);
        int roofAge = Math.max(0, year - in.roofYear);

        Map<String, Object> factors = new LinkedHashMap<String, Object>();
        BigDecimal product = BigDecimal.ONE;
        product = applyFactor(c, factors, product, "AGE_BAND", ageBand(age));
        product = applyFactor(c, factors, product, "ROOF_AGE", roofBand(roofAge));
        product = applyFactor(c, factors, product, "ROOF_TYPE", in.roofType);
        product = applyFactor(c, factors, product, "PROTECTION", "P" + in.protectionClass);
        product = applyFactor(c, factors, product, "DEDUCTIBLE", "D" + in.deductible);
        product = applyFactor(c, factors, product, "CREDIT", in.riskTier);
        product = applyFactor(c, factors, product, "CLAIMS", claimsCode(in.priorClaims5yr));
        product = applyFactor(c, factors, product, "DEVICES", in.protectiveDevices);
        product = applyFactor(c, factors, product, "TERRITORY", in.territoryCode);
        product = applyFactor(c, factors, product, "MULTIPOLICY", otherPolicies(c, in) > 0 ? "YES" : "NO");
        product = applyFactor(c, factors, product, "TERM", "M" + in.termMonths);

        List<Object> lines = new ArrayList<Object>();
        BigDecimal subtotal = Money.ZERO;
        BigDecimal tiv = Money.ZERO;
        BigDecimal dwelling = Money.ZERO;
        for (Coverage cov : in.coverages) {
            BigDecimal mult = (BigDecimal) covRates.get(cov.code).get("rateMult");
            BigDecimal prem = cov.limit.multiply(rate).multiply(mult).multiply(product)
                    .divide(THOUSAND, 2, RoundingMode.HALF_UP);
            subtotal = subtotal.add(prem);
            if (TIV_CODES.contains(cov.code)) {
                tiv = tiv.add(cov.limit);
            }
            if ("DWELL".equals(cov.code)) {
                dwelling = cov.limit;
            }
            Map<String, Object> line = new LinkedHashMap<String, Object>();
            line.put("coverage", cov.code);
            line.put("limit", Money.round(cov.limit));
            line.put("rateMult", mult);
            line.put("premium", prem);
            lines.add(line);
        }
        subtotal = Money.round(subtotal);
        BigDecimal base = Money.round(subtotal.compareTo(minPremium) < 0 ? minPremium : subtotal);
        BigDecimal adjustment = base.subtract(subtotal);
        BigDecimal taxRate = ctx.settingDecimal("TAX_RATE", new BigDecimal("0.0300"));
        BigDecimal tax = Money.round(base.multiply(taxRate));
        BigDecimal fee = Money.round(ctx.settingDecimal("POLICY_FEE", new BigDecimal("25.00")));
        BigDecimal total = base.add(tax).add(fee);

        List<Object> referrals = referralReasons(ctx, in, age, roofAge, tiv, dwelling);
        List<Object> declines = new ArrayList<Object>();
        int declineBelow = ctx.settingInt("DECLINE_CREDIT_BELOW", 550);
        if (in.creditScore < declineBelow) {
            declines.add(reason("CREDIT", "Credit score " + in.creditScore + " is below " + declineBelow + "."));
        }
        Map<String, Object> mor = activeMoratorium(c, in.stateCode, in.territoryCode, in.policyType, in.effectiveDate);

        Map<String, Object> ws = new LinkedHashMap<String, Object>();
        ws.put("lines", lines);
        ws.put("ratePer1000", rate);
        ws.put("minPremium", minPremium);
        ws.put("factorProduct", product.setScale(6, RoundingMode.HALF_UP));
        ws.put("factors", factors);
        ws.put("subtotal", subtotal);
        ws.put("minimumAdjustment", Money.round(adjustment));
        ws.put("tiv", Money.round(tiv));
        ws.put("base", base);
        ws.put("tax", tax);
        ws.put("fee", fee);
        ws.put("total", total);
        ws.put("referralReasons", referrals);
        ws.put("declineReasons", declines);
        ws.put("moratorium", mor);
        ws.put("outcome", outcome(referrals, declines));
        return ws;
    }

    /** DECLINED when any decline reason exists, else REFERRED when any referral reason exists, else QUOTE. */
    public static String outcome(List<Object> referrals, List<Object> declines) {
        if (!declines.isEmpty()) {
            return DECLINED;
        }
        return referrals.isEmpty() ? QUOTE : REFERRED;
    }

    /** The moratorium that covers the state, territory, policy type and date, or null. */
    public static Map<String, Object> activeMoratorium(Connection c, String stateCode, String territoryCode,
            String policyType, java.sql.Date on) throws SQLException {
        Map<String, Object> row = Sql.one(c, "SELECT MORATORIUM_ID, REASON_TEXT, EFFECTIVE_DATE, END_DATE "
                + "FROM MORATORIUM WHERE ACTIVE_FLAG = 1 AND STATE_CODE = ? "
                + "AND (TERRITORY_CODE IS NULL OR TERRITORY_CODE = ?) AND (POLICY_TYPE IS NULL OR POLICY_TYPE = ?) "
                + "AND EFFECTIVE_DATE <= ? AND END_DATE >= ? ORDER BY MORATORIUM_ID",
                stateCode, territoryCode, policyType, on, on);
        if (row == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("moratoriumId", row.get("moratoriumId"));
        out.put("reasonText", row.get("reasonText"));
        out.put("effectiveDate", row.get("effectiveDate"));
        out.put("endDate", row.get("endDate"));
        return out;
    }

    // ------------------------------------------------------------------ validation and factor helpers

    private static Map<String, Map<String, Object>> coverageRates(Connection c) throws SQLException {
        Map<String, Map<String, Object>> out = new LinkedHashMap<String, Map<String, Object>>();
        for (Map<String, Object> r : Sql.list(c, "SELECT COVERAGE_CODE, RATE_MULT, MIN_LIMIT, MAX_LIMIT FROM RATE_COVERAGE")) {
            out.put((String) r.get("coverageCode"), r);
        }
        return out;
    }

    private static void validateCoverages(Input in, Map<String, Map<String, Object>> covRates) {
        if (in.coverages.isEmpty()) {
            throw fieldError("coverages", "At least one coverage is required.");
        }
        boolean hasDwelling = false;
        List<String> seen = new ArrayList<String>();
        for (Coverage cov : in.coverages) {
            Map<String, Object> cr = covRates.get(cov.code);
            if (cr == null) {
                throw fieldError("coverages", "Unknown coverage " + cov.code + ".");
            }
            if (seen.contains(cov.code)) {
                throw fieldError("coverages", "Coverage " + cov.code + " is listed twice.");
            }
            seen.add(cov.code);
            BigDecimal min = (BigDecimal) cr.get("minLimit");
            BigDecimal max = (BigDecimal) cr.get("maxLimit");
            if (cov.limit.compareTo(min) < 0 || cov.limit.compareTo(max) > 0) {
                throw fieldError("coverages", "Limit for " + cov.code + " must be between " + min.toPlainString()
                        + " and " + max.toPlainString() + ".");
            }
            if ("DWELL".equals(cov.code)) {
                hasDwelling = true;
            }
        }
        if (!hasDwelling) {
            throw fieldError("coverages", "Coverage DWELL is required.");
        }
    }

    private static BigDecimal applyFactor(Connection c, Map<String, Object> factors, BigDecimal product, String type,
            String code) throws SQLException {
        Object v = Sql.scalar(c, "SELECT FACTOR_VALUE FROM RATE_FACTOR WHERE FACTOR_TYPE = ? AND FACTOR_CODE = ?",
                type, code);
        if (v == null) {
            throw ApiException.validation("No rating factor " + code + " is configured for " + type + ".");
        }
        BigDecimal value = (BigDecimal) v;
        Map<String, Object> f = new LinkedHashMap<String, Object>();
        f.put("code", code);
        f.put("value", value);
        factors.put(type, f);
        return product.multiply(value);
    }

    static String ageBand(int age) {
        if (age <= 10) {
            return "A0_10";
        }
        if (age <= 25) {
            return "A11_25";
        }
        if (age <= 50) {
            return "A26_50";
        }
        if (age <= 75) {
            return "A51_75";
        }
        return "A76P";
    }

    static String roofBand(int age) {
        if (age <= 10) {
            return "R0_10";
        }
        if (age <= 20) {
            return "R11_20";
        }
        if (age <= 25) {
            return "R21_25";
        }
        return "R26P";
    }

    static String claimsCode(int claims) {
        if (claims <= 0) {
            return "C0";
        }
        if (claims == 1) {
            return "C1";
        }
        if (claims == 2) {
            return "C2";
        }
        return "C3P";
    }

    /** ACTIVE or BOUND policies of the customer other than this policy and the policy it renews. */
    private static int otherPolicies(Connection c, Input in) throws SQLException {
        Integer self = in.policyId == null ? Integer.valueOf(-1) : in.policyId;
        Integer prior = in.priorPolicyId == null ? Integer.valueOf(-1) : in.priorPolicyId;
        return (int) Sql.count(c, "SELECT COUNT(*) FROM POLICY WHERE CUSTOMER_ID = ? "
                + "AND STATUS_CODE IN ('ACTIVE','BOUND') AND POLICY_ID <> ? AND POLICY_ID <> ?",
                Integer.valueOf(in.customerId), self, prior);
    }

    private static List<Object> referralReasons(Ctx ctx, Input in, int age, int roofAge, BigDecimal tiv,
            BigDecimal dwelling) throws SQLException {
        List<Object> out = new ArrayList<Object>();
        int maxAge = ctx.settingInt("REFER_MAX_PROPERTY_AGE", 75);
        if (age > maxAge) {
            out.add(reason("PROP_AGE", "Property is " + age + " years old (limit " + maxAge + ")."));
        }
        int minProt = ctx.settingInt("REFER_MIN_PROTECTION_CLASS", 9);
        if (in.protectionClass >= minProt) {
            out.add(reason("PROT_CLASS", "Protection class " + in.protectionClass + " (at or above " + minProt + ")."));
        }
        int maxRoof = ctx.settingInt("REFER_MAX_ROOF_AGE", 25);
        if (roofAge > maxRoof) {
            out.add(reason("ROOF_AGE", "Roof is " + roofAge + " years old (limit " + maxRoof + ")."));
        }
        BigDecimal maxTiv = ctx.settingDecimal("REFER_MAX_TIV", new BigDecimal("2000000.00"));
        if (tiv.compareTo(maxTiv) > 0) {
            out.add(reason("TIV", "Total insured value " + Money.format(tiv) + " is above " + Money.format(maxTiv) + "."));
        }
        int minClaims = ctx.settingInt("REFER_MIN_CLAIMS", 3);
        if (in.priorClaims5yr >= minClaims) {
            out.add(reason("CLAIMS", in.priorClaims5yr + " prior claims in five years (referral at " + minClaims + ")."));
        }
        BigDecimal minItv = ctx.settingDecimal("MIN_ITV_PCT", new BigDecimal("0.80"));
        BigDecimal needed = in.replacementValue.multiply(minItv);
        if (dwelling.compareTo(needed) < 0) {
            out.add(reason("ITV", "Dwelling limit is below " + minItv.movePointRight(2).toPlainString()
                    + "% of replacement value."));
        }
        return out;
    }

    private static Map<String, Object> reason(String code, String text) {
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        r.put("code", code);
        r.put("text", text);
        return r;
    }

    // ------------------------------------------------------------------ RATING_DETAIL storage

    /**
     * The compact JSON stored in POLICY.RATING_DETAIL (at most {@link #DETAIL_MAX} characters). Keys are short; the
     * layout is read back by {@link #fromDetail(String)}.
     */
    @SuppressWarnings("unchecked")
    public static String toDetail(Map<String, Object> ws) {
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("v", Integer.valueOf(1));
        List<Object> lines = new ArrayList<Object>();
        for (Object o : (List<Object>) ws.get("lines")) {
            Map<String, Object> l = (Map<String, Object>) o;
            lines.add(Arrays.asList(l.get("coverage"), l.get("limit"), l.get("rateMult"), l.get("premium")));
        }
        d.put("l", lines);
        d.put("r", ws.get("ratePer1000"));
        d.put("m", ws.get("minPremium"));
        d.put("fp", ws.get("factorProduct"));
        Map<String, Object> factors = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> e : ((Map<String, Object>) ws.get("factors")).entrySet()) {
            Map<String, Object> f = (Map<String, Object>) e.getValue();
            factors.put(e.getKey(), Arrays.asList(f.get("code"), f.get("value")));
        }
        d.put("f", factors);
        d.put("s", ws.get("subtotal"));
        d.put("a", ws.get("minimumAdjustment"));
        d.put("t", ws.get("tiv"));
        d.put("b", ws.get("base"));
        d.put("x", ws.get("tax"));
        d.put("e", ws.get("fee"));
        d.put("tot", ws.get("total"));
        d.put("rf", pairs((List<Object>) ws.get("referralReasons")));
        d.put("dc", pairs((List<Object>) ws.get("declineReasons")));
        Map<String, Object> mor = (Map<String, Object>) ws.get("moratorium");
        d.put("mo", mor == null ? null : Arrays.asList(mor.get("moratoriumId"), mor.get("reasonText"),
                mor.get("effectiveDate"), mor.get("endDate")));
        d.put("o", ws.get("outcome"));
        String s = Json.stringify(d);
        if (s.length() > DETAIL_MAX) {
            throw ApiException.state("The rating detail is too large to store. Reduce the coverages or referral reasons.");
        }
        return s;
    }

    private static List<Object> pairs(List<Object> reasons) {
        List<Object> out = new ArrayList<Object>();
        for (Object o : reasons) {
            Map<?, ?> r = (Map<?, ?>) o;
            out.add(Arrays.asList(r.get("code"), r.get("text")));
        }
        return out;
    }

    /** Rebuilds the worksheet from the stored detail, with the same keys that {@link #rate} returns. */
    public static Map<String, Object> fromDetail(String json) {
        Map<String, Object> d = Json.parseObject(json);
        Map<String, Object> ws = new LinkedHashMap<String, Object>();
        List<Object> lines = new ArrayList<Object>();
        for (Object o : (List<?>) d.get("l")) {
            List<?> a = (List<?>) o;
            Map<String, Object> line = new LinkedHashMap<String, Object>();
            line.put("coverage", a.get(0));
            line.put("limit", dec(a.get(1)));
            line.put("rateMult", dec(a.get(2)));
            line.put("premium", dec(a.get(3)));
            lines.add(line);
        }
        ws.put("lines", lines);
        ws.put("ratePer1000", dec(d.get("r")));
        ws.put("minPremium", dec(d.get("m")));
        ws.put("factorProduct", dec(d.get("fp")));
        Map<String, Object> factors = new LinkedHashMap<String, Object>();
        Map<String, Object> rawFactors = castMap(d.get("f"));
        for (Map.Entry<String, Object> e : rawFactors.entrySet()) {
            List<?> a = (List<?>) e.getValue();
            Map<String, Object> f = new LinkedHashMap<String, Object>();
            f.put("code", a.get(0));
            f.put("value", dec(a.get(1)));
            factors.put(e.getKey(), f);
        }
        ws.put("factors", factors);
        ws.put("subtotal", dec(d.get("s")));
        ws.put("minimumAdjustment", dec(d.get("a")));
        ws.put("tiv", dec(d.get("t")));
        ws.put("base", dec(d.get("b")));
        ws.put("tax", dec(d.get("x")));
        ws.put("fee", dec(d.get("e")));
        ws.put("total", dec(d.get("tot")));
        ws.put("referralReasons", unpairs((List<?>) d.get("rf")));
        ws.put("declineReasons", unpairs((List<?>) d.get("dc")));
        Object mo = d.get("mo");
        if (mo == null) {
            ws.put("moratorium", null);
        } else {
            List<?> a = (List<?>) mo;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("moratoriumId", a.get(0));
            m.put("reasonText", a.get(1));
            m.put("effectiveDate", a.get(2));
            m.put("endDate", a.get(3));
            ws.put("moratorium", m);
        }
        ws.put("outcome", d.get("o"));
        return ws;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    private static List<Object> unpairs(List<?> pairs) {
        List<Object> out = new ArrayList<Object>();
        for (Object o : pairs) {
            List<?> a = (List<?>) o;
            out.add(reason((String) a.get(0), (String) a.get(1)));
        }
        return out;
    }

    private static BigDecimal dec(Object o) {
        if (o == null) {
            return null;
        }
        return new BigDecimal(o.toString());
    }
}
