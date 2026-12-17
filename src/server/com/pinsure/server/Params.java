package com.pinsure.server;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.ApiProtocol;
import com.pinsure.common.Dates;
import com.pinsure.common.Money;

/**
 * Request parameter validation. Each accessor records a field error instead of failing at once, so a
 * caller gets every problem in one E_VALIDATION response; call {@link #check()} after reading all fields.
 */
public final class Params {
    private final Map<String, Object> map;
    private final Map<String, String> errors = new LinkedHashMap<String, String>();

    public Params(Map<String, Object> map) {
        this.map = map == null ? new LinkedHashMap<String, Object>() : map;
    }

    public Map<String, Object> raw() {
        return map;
    }

    public boolean has(String name) {
        Object v = map.get(name);
        return v != null && !(v instanceof String && ((String) v).trim().length() == 0);
    }

    public void error(String name, String message) {
        if (!errors.containsKey(name)) {
            errors.put(name, message);
        }
    }

    public boolean ok() {
        return errors.isEmpty();
    }

    /** Throws E_VALIDATION when any accessor recorded an error. */
    public void check() {
        if (!errors.isEmpty()) {
            throw new ApiException(ApiProtocol.E_VALIDATION, "Please correct the highlighted fields.",
                    new LinkedHashMap<String, String>(errors));
        }
    }

    /**
     * A secret such as a password: the exact text, never trimmed. Only the length limit applies. Use for
     * passwords only; everything else goes through {@link #str}.
     */
    public String secret(String name, boolean required, int maxLen) {
        Object v = map.get(name);
        if (v == null || (v instanceof String && ((String) v).length() == 0)) {
            if (required) {
                error(name, "Required");
            }
            return null;
        }
        if (!(v instanceof String)) {
            error(name, "Text expected");
            return null;
        }
        String s = (String) v;
        if (s.length() > maxLen) {
            error(name, "At most " + maxLen + " characters");
            return null;
        }
        return s;
    }

    public String str(String name, boolean required, int maxLen) {
        Object v = map.get(name);
        if (v == null || (v instanceof String && ((String) v).trim().length() == 0)) {
            if (required) {
                error(name, "Required");
            }
            return null;
        }
        if (v instanceof Map || v instanceof List) {
            error(name, "Text expected");
            return null;
        }
        String s = v.toString().trim();
        if (s.length() > maxLen) {
            error(name, "At most " + maxLen + " characters");
            return null;
        }
        return s;
    }

    public String oneOf(String name, boolean required, String... allowed) {
        String s = str(name, required, 60);
        if (s == null) {
            return null;
        }
        for (int i = 0; i < allowed.length; i++) {
            if (allowed[i].equals(s)) {
                return s;
            }
        }
        error(name, "Not an allowed value");
        return null;
    }

    public Integer integer(String name, boolean required, int min, int max) {
        Object v = map.get(name);
        if (v == null || (v instanceof String && ((String) v).trim().length() == 0)) {
            if (required) {
                error(name, "Required");
            }
            return null;
        }
        int n;
        try {
            if (v instanceof Number) {
                BigDecimal d = new BigDecimal(v.toString());
                if (d.stripTrailingZeros().scale() > 0) {
                    error(name, "Whole number expected");
                    return null;
                }
                n = d.intValueExact();
            } else {
                n = Integer.parseInt(v.toString().trim());
            }
        } catch (RuntimeException ex) {
            error(name, "Whole number expected");
            return null;
        }
        if (n < min || n > max) {
            error(name, "Must be between " + min + " and " + max);
            return null;
        }
        return Integer.valueOf(n);
    }

    /** Money with at most two decimals, between min and max inclusive. */
    public BigDecimal money(String name, boolean required, BigDecimal min, BigDecimal max) {
        Object v = map.get(name);
        if (v == null || (v instanceof String && ((String) v).trim().length() == 0)) {
            if (required) {
                error(name, "Required");
            }
            return null;
        }
        BigDecimal d = Money.parse(v.toString());
        if (d == null) {
            error(name, "Amount with at most 2 decimals expected");
            return null;
        }
        if (min != null && d.compareTo(min) < 0) {
            error(name, "Must be at least " + min.toPlainString());
            return null;
        }
        if (max != null && d.compareTo(max) > 0) {
            error(name, "Must be at most " + max.toPlainString());
            return null;
        }
        return d;
    }

    public java.sql.Date date(String name, boolean required) {
        Object v = map.get(name);
        if (v == null || (v instanceof String && ((String) v).trim().length() == 0)) {
            if (required) {
                error(name, "Required");
            }
            return null;
        }
        java.sql.Date d = Dates.parse(v.toString().trim());
        if (d == null) {
            error(name, "Date as yyyy-MM-dd expected");
        }
        return d;
    }

    public boolean bool(String name) {
        Object v = map.get(name);
        if (v instanceof Boolean) {
            return ((Boolean) v).booleanValue();
        }
        return v != null && ("true".equalsIgnoreCase(v.toString()) || "1".equals(v.toString()));
    }

    @SuppressWarnings("unchecked")
    public List<Object> list(String name) {
        Object v = map.get(name);
        if (v instanceof List) {
            return (List<Object>) v;
        }
        return new ArrayList<Object>();
    }

    /** Bounded page size: the requested limit or the configured maximum, whichever is smaller. */
    public int limit(Config config) {
        int max = config.maxRows();
        Integer n = integer("limit", false, 1, max);
        errors.remove("limit");
        return n == null ? max : n.intValue();
    }
}
