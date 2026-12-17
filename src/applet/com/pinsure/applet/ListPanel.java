package com.pinsure.applet;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;

/**
 * A search form, a Search button, a result line and a table, wired to one list action. The Search button is the
 * default button of the panel, is disabled while a request is in flight, and the result line says how many rows
 * came back, whether the server truncated the list, or that nothing matched.
 */
public final class ListPanel extends JPanel {
    private static final long serialVersionUID = 1L;

    private final PinsureApplet app;
    private final String module;
    private final String action;
    private final String emptyText;
    private final Form form;
    private Map<String, Object> fixed;
    private final RowTableModel model;
    private final JTable table;
    private final JButton searchButton = new JButton("Search");
    private final JLabel result = new JLabel(" ");
    private final JPanel extraButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
    private Runnable onSelect;
    private Runnable afterLoad;
    private String needsParent;
    private String rowsKey = "rows";
    private Map<String, Object> lastData;

    /**
     * @param form      search criteria, or null for a list without criteria (the button is then labelled Refresh)
     * @param fixed     request values always sent (for example the parent id); may be null
     * @param emptyText shown when the server returns no rows, for example "No customers match these criteria."
     */
    public ListPanel(PinsureApplet app, String module, String action, Form form, Map<String, Object> fixed,
            String[] headers, String[] keys, String emptyText) {
        super(new BorderLayout(4, 4));
        this.app = app;
        this.module = module;
        this.action = action;
        this.form = form;
        this.fixed = fixed;
        this.emptyText = emptyText;
        this.model = new RowTableModel(headers, keys);
        this.table = Ui.table(model);
        if (form == null) {
            searchButton.setText("Refresh");
            searchButton.setMnemonic('R');
        } else {
            searchButton.setMnemonic('S');
        }
        searchButton.addActionListener(new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                search();
            }
        });
        JPanel top = new JPanel(new BorderLayout());
        if (form != null) {
            top.add(form.panel(), BorderLayout.CENTER);
            Ui.defaultButton(form.panel(), searchButton);
        }
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        bar.add(searchButton);
        bar.add(extraButtons);
        bar.add(result);
        top.add(bar, BorderLayout.SOUTH);
        add(top, BorderLayout.NORTH);
        add(Ui.scroll(table), BorderLayout.CENTER);
        table.getSelectionModel().addListSelectionListener(new ListSelectionListener() {
            public void valueChanged(ListSelectionEvent e) {
                if (!e.getValueIsAdjusting() && onSelect != null) {
                    onSelect.run();
                }
            }
        });
    }

    public JTable table() {
        return table;
    }

    public RowTableModel model() {
        return model;
    }

    public JButton searchButton() {
        return searchButton;
    }

    /** Adds a button next to Search (for example "Open"). */
    public void addButton(JButton b) {
        extraButtons.add(b);
    }

    /** Replaces the values always sent with the search (for example the id of the record now open). */
    public void setFixed(Map<String, Object> values) {
        this.fixed = values;
    }

    /**
     * Marks the list as a child list: it does not search until {@link #setFixed} gave it the parent id, and shows
     * the hint instead (for example "Open a customer first.").
     */
    public void requireParent(String hint) {
        this.needsParent = hint;
    }

    /** Name of the response list that holds the rows (default {@code rows}; admin/jobs uses {@code jobs}). */
    public void setRowsKey(String key) {
        this.rowsKey = key;
    }

    /** The whole response of the last successful load (totals and other fields next to the rows), or null. */
    public Map<String, Object> lastData() {
        return lastData;
    }

    /** Runs when the selected row changes. */
    public void onSelect(Runnable r) {
        this.onSelect = r;
    }

    /** Runs after each successful load, once the rows are in the table. */
    public void afterLoad(Runnable r) {
        this.afterLoad = r;
    }

    public void setResultText(String s) {
        result.setText(s == null || s.length() == 0 ? " " : s);
    }

    /** The selected row, or null. */
    public Map<String, Object> selected() {
        int r = table.getSelectedRow();
        return r < 0 ? null : model.rowAt(table.convertRowIndexToModel(r));
    }

    /** Clears the table and the result line without calling the server. */
    public void clear() {
        model.setRows(null);
        setResultText(" ");
    }

    /** Sends the search. Criteria that fail the client-side checks are marked and nothing is sent. */
    public void search() {
        if (needsParent != null && fixed == null) {
            setResultText(needsParent);
            return;
        }
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        if (form != null) {
            Map<String, Object> values = form.collect();
            if (values == null) {
                setResultText("Please correct the marked fields.");
                return;
            }
            body.putAll(values);
        }
        if (fixed != null) {
            body.putAll(fixed);
        }
        setResultText("Searching...");
        app.api().submit(module, action, body, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                lastData = data;
                List<Map<String, Object>> rows = Ui.list(data, rowsKey);
                model.setRows(rows);
                setResultText(rows.isEmpty() ? emptyText : Ui.resultLine(data, rows.size()));
                if (afterLoad != null) {
                    afterLoad.run();
                }
            }

            @Override
            public boolean failed(ApiFailure f) {
                setResultText(f.getMessage());
                if (form != null && !f.getFields().isEmpty()) {
                    form.showFieldErrors(f.getFields());
                    return true;
                }
                return false;
            }
        }, searchButton);
    }
}
