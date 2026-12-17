package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JTable;

import com.pinsure.applet.RowTableModel;
import com.pinsure.applet.Ui;

/**
 * A table of server rows with a button bar above it. Unlike ListPanel it makes no request itself: the owning screen
 * fills it from a response it already has (for example the reserves of claim/get).
 */
final class RowPanel extends JPanel {
    private static final long serialVersionUID = 1L;

    private final RowTableModel model;
    private final JTable table;
    private final JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));

    RowPanel(String[] headers, String[] keys) {
        super(new BorderLayout(4, 4));
        model = new RowTableModel(headers, keys);
        table = Ui.table(model);
        add(bar, BorderLayout.NORTH);
        add(Ui.scroll(table), BorderLayout.CENTER);
    }

    void addButton(JButton b) {
        bar.add(b);
    }

    void setRows(List<Map<String, Object>> rows) {
        model.setRows(rows);
    }

    int rowCount() {
        return model.getRowCount();
    }

    /** The selected row, or null when nothing is selected. */
    Map<String, Object> selected() {
        int r = table.getSelectedRow();
        return r < 0 ? null : model.rowAt(table.convertRowIndexToModel(r));
    }

    JTable table() {
        return table;
    }
}
