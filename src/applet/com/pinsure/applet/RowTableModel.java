package com.pinsure.applet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.swing.table.AbstractTableModel;

/**
 * Table over a list of server rows (camelCase column maps). Each column names the key it shows. Missing keys and
 * null values display as an empty cell; nothing is computed on the client.
 */
public final class RowTableModel extends AbstractTableModel {
    private static final long serialVersionUID = 1L;

    private final String[] headers;
    private final String[] keys;
    private List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();

    public RowTableModel(String[] headers, String[] keys) {
        if (headers == null || keys == null || headers.length != keys.length) {
            throw new IllegalArgumentException("One header and one key per column");
        }
        this.headers = headers.clone();
        this.keys = keys.clone();
    }

    /** Replaces the rows. The list is copied, so later changes to the caller's list have no effect. */
    public void setRows(List<Map<String, Object>> newRows) {
        List<Map<String, Object>> copy = new ArrayList<Map<String, Object>>();
        if (newRows != null) {
            copy.addAll(newRows);
        }
        rows = copy;
        fireTableDataChanged();
    }

    /** The row map at the given model index, or null when the index is out of range. */
    public Map<String, Object> rowAt(int index) {
        if (index < 0 || index >= rows.size()) {
            return null;
        }
        return rows.get(index);
    }

    public List<Map<String, Object>> rows() {
        return Collections.unmodifiableList(rows);
    }

    /** Display text for one cell value: null becomes empty, everything else uses its string form. */
    public static String cell(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    @Override
    public int getRowCount() {
        return rows.size();
    }

    @Override
    public int getColumnCount() {
        return headers.length;
    }

    @Override
    public String getColumnName(int column) {
        return headers[column];
    }

    @Override
    public Object getValueAt(int rowIndex, int columnIndex) {
        return cell(lookup(rows.get(rowIndex), keys[columnIndex]));
    }

    /**
     * Value for a column key. A key such as {@code status|statusCode} lists alternatives: the first one the row has
     * a non-null value for wins, so a column works with either spelling.
     */
    public static Object lookup(Map<String, Object> row, String key) {
        if (key.indexOf('|') < 0) {
            return row.get(key);
        }
        String[] alternatives = key.split("\\|");
        for (int i = 0; i < alternatives.length; i++) {
            Object v = row.get(alternatives[i]);
            if (v != null) {
                return v;
            }
        }
        return null;
    }
}
