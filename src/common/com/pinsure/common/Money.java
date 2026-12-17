package com.pinsure.common;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Decimal money helpers: scale 2, HALF_UP, never double. */
public final class Money {
    public static final BigDecimal ZERO = new BigDecimal("0.00");

    private Money() {
    }

    public static BigDecimal round(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    /** Parses text such as "1234.5"; returns null when it is not a decimal number with at most 2 fraction digits. */
    public static BigDecimal parse(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(t);
            if (v.scale() > 2 && v.stripTrailingZeros().scale() > 2) {
                return null;
            }
            return v.setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static String format(BigDecimal v) {
        return v == null ? "" : round(v).toPlainString();
    }

    public static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }
}
