package com.pinsure.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/**
 * Prefixed, zero-padded document numbers from the NUMBER_SEQ table. The UPDATE takes a row lock that is held
 * until the surrounding transaction ends, so concurrent requests queue instead of drawing the same number
 * (no MAX+1 race), and a rolled back request gives its number back.
 */
public final class Numbers {
    private Numbers() {
    }

    public static String next(Connection c, String sequence) throws SQLException {
        int n = Sql.update(c, "UPDATE NUMBER_SEQ SET NEXT_VALUE = NEXT_VALUE + 1 WHERE SEQ_NAME = ?", sequence);
        if (n != 1) {
            throw new IllegalStateException("Unknown number sequence " + sequence);
        }
        Map<String, Object> row = Sql.one(c, "SELECT PREFIX, PAD_WIDTH, NEXT_VALUE FROM NUMBER_SEQ WHERE SEQ_NAME = ?",
                sequence);
        long value = ((Number) row.get("nextValue")).longValue() - 1;
        int width = ((Number) row.get("padWidth")).intValue();
        StringBuilder digits = new StringBuilder(Long.toString(value));
        while (digits.length() < width) {
            digits.insert(0, '0');
        }
        return row.get("prefix") + digits.toString();
    }
}
