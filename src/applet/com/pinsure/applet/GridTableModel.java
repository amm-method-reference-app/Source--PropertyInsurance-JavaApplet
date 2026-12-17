package com.pinsure.applet;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.swing.table.AbstractTableModel;

/**
 * Table over a report result: a list of header texts and rows that are lists of cell values (report/run answers
 * {@code headers[]} and {@code rows[][]}). Missing cells and nulls display as empty text; short rows are padded.
 */
public final class GridTableModel extends AbstractTableModel {
    private static final long serialVersionUID = 1L;

    private List<String> headers = new ArrayList<String>();
    private List<List<String>> rows = new ArrayList<List<String>>();

    /** Replaces headers and rows with the {@code headers} and {@code rows} of a report/run response. */
    public void setReport(Map<String, Object> data) {
        List<String> h = new ArrayList<String>();
        Object hs = data == null ? null : data.get("headers");
        if (hs instanceof List) {
            for (Object o : (List<?>) hs) {
                h.add(RowTableModel.cell(o));
            }
        }
        List<List<String>> r = new ArrayList<List<String>>();
        Object rs = data == null ? null : data.get("rows");
        if (rs instanceof List) {
            for (Object row : (List<?>) rs) {
                List<String> cells = new ArrayList<String>();
                if (row instanceof List) {
                    for (Object c : (List<?>) row) {
                        cells.add(RowTableModel.cell(c));
                    }
                }
                r.add(cells);
            }
        }
        headers = h;
        rows = r;
        fireTableStructureChanged();
    }

    public void clear() {
        headers = new ArrayList<String>();
        rows = new ArrayList<List<String>>();
        fireTableStructureChanged();
    }

    @Override
    public int getRowCount() {
        return rows.size();
    }

    @Override
    public int getColumnCount() {
        return headers.size();
    }

    @Override
    public String getColumnName(int column) {
        return column >= 0 && column < headers.size() ? headers.get(column) : "";
    }

    @Override
    public Object getValueAt(int rowIndex, int columnIndex) {
        List<String> row = rows.get(rowIndex);
        return columnIndex < row.size() ? row.get(columnIndex) : "";
    }
}
