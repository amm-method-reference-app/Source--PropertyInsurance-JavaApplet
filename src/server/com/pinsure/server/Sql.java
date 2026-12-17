package com.pinsure.server;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parameterized JDBC helpers. All SQL uses ? placeholders; values are never concatenated into statements.
 * Result rows are maps whose keys are lowerCamelCase column labels (POLICY_NO becomes policyNo).
 */
public final class Sql {
    private Sql() {
    }

    public static String camel(String column) {
        StringBuilder sb = new StringBuilder(column.length());
        boolean up = false;
        String lower = column.toLowerCase();
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == '_') {
                up = true;
            } else if (up) {
                sb.append(Character.toUpperCase(c));
                up = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void bind(PreparedStatement ps, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            int idx = i + 1;
            if (a == null) {
                ps.setNull(idx, ps.getParameterMetaData().getParameterType(idx));
            } else if (a instanceof String) {
                ps.setString(idx, (String) a);
            } else if (a instanceof Integer) {
                ps.setInt(idx, ((Integer) a).intValue());
            } else if (a instanceof Long) {
                ps.setLong(idx, ((Long) a).longValue());
            } else if (a instanceof BigDecimal) {
                ps.setBigDecimal(idx, (BigDecimal) a);
            } else if (a instanceof Boolean) {
                ps.setInt(idx, ((Boolean) a).booleanValue() ? 1 : 0);
            } else if (a instanceof java.sql.Date) {
                ps.setDate(idx, (java.sql.Date) a);
            } else if (a instanceof Timestamp) {
                ps.setTimestamp(idx, (Timestamp) a);
            } else if (a instanceof java.util.Date) {
                ps.setTimestamp(idx, new Timestamp(((java.util.Date) a).getTime()));
            } else if (a instanceof Number) {
                ps.setBigDecimal(idx, new BigDecimal(a.toString()));
            } else {
                throw new IllegalArgumentException("Unsupported SQL parameter type " + a.getClass().getName());
            }
        }
    }

    public static List<Map<String, Object>> list(Connection c, String sql, Object... args) throws SQLException {
        return listMax(c, sql, 0, args);
    }

    /**
     * At most maxRows rows (0 means no limit). Deliberately not named "list": an overload with an int before the
     * varargs makes list(c, sql, Integer.valueOf(id)) bind the id as the row limit and leave the statement without
     * parameters.
     */
    public static List<Map<String, Object>> listMax(Connection c, String sql, int maxRows, Object... args)
            throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            if (maxRows > 0) {
                ps.setMaxRows(maxRows);
            }
            bind(ps, args);
            ResultSet rs = ps.executeQuery();
            try {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                String[] keys = new String[n];
                for (int i = 0; i < n; i++) {
                    keys[i] = camel(md.getColumnLabel(i + 1));
                }
                List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<String, Object>();
                    for (int i = 0; i < n; i++) {
                        row.put(keys[i], rs.getObject(i + 1));
                    }
                    out.add(row);
                }
                return out;
            } finally {
                rs.close();
            }
        } finally {
            ps.close();
        }
    }

    /** First row or null. */
    public static Map<String, Object> one(Connection c, String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = listMax(c, sql, 1, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** First column of the first row or null. */
    public static Object scalar(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            bind(ps, args);
            ResultSet rs = ps.executeQuery();
            try {
                return rs.next() ? rs.getObject(1) : null;
            } finally {
                rs.close();
            }
        } finally {
            ps.close();
        }
    }

    public static long count(Connection c, String sql, Object... args) throws SQLException {
        Object v = scalar(c, sql, args);
        return v == null ? 0L : ((Number) v).longValue();
    }

    public static int update(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            bind(ps, args);
            return ps.executeUpdate();
        } finally {
            ps.close();
        }
    }

    /** Inserts a row and returns the generated identity value. */
    public static int insert(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
        try {
            bind(ps, args);
            ps.executeUpdate();
            ResultSet keys = ps.getGeneratedKeys();
            try {
                if (keys.next()) {
                    return keys.getInt(1);
                }
                return 0;
            } finally {
                keys.close();
            }
        } finally {
            ps.close();
        }
    }

    /** Bound-parameter SQL text for an IN list with n placeholders, for example "(?,?,?)". */
    public static String placeholders(int n) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < n; i++) {
            sb.append(i == 0 ? "?" : ",?");
        }
        return sb.append(")").toString();
    }

    /** Escapes LIKE wildcards for use with ESCAPE '\' and wraps the text for a contains/prefix search. */
    public static String likePrefix(String text) {
        return escapeLike(text.trim().toUpperCase()) + "%";
    }

    public static String likeContains(String text) {
        return "%" + escapeLike(text.trim().toUpperCase()) + "%";
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public static int sqlType(Object o) {
        if (o instanceof BigDecimal) {
            return Types.DECIMAL;
        }
        return Types.VARCHAR;
    }
}
