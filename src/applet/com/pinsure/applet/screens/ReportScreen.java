package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTable;

import com.pinsure.applet.Callback;
import com.pinsure.applet.FileDialogs;
import com.pinsure.applet.Form;
import com.pinsure.applet.GridTableModel;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * report/catalog, report/run and report/csv. The filter fields come from the filters the server lists for the chosen
 * report; the CSV text comes from the server and is saved to the file the user picks.
 */
public final class ReportScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel catalog;
    private final JPanel filterHolder = new JPanel(new BorderLayout());
    private final GridTableModel result = new GridTableModel();
    private final JTable resultTable = new JTable(result);
    private final JLabel resultLine = new JLabel(" ");
    private final JButton run;
    private final JButton csv;
    private Form filters = new Form(3);
    private String reportCode;

    public ReportScreen(PinsureApplet app) {
        super(app);
        catalog = new ListPanel(app, "report", "catalog", null, null, new String[] {"Code", "Report"},
                new String[] {"code", "title"}, "No reports are available.");
        run = button("Run report", 'R', new Runnable() {
            public void run() {
                runReport();
            }
        });
        csv = button("Save as CSV...", 'V', new Runnable() {
            public void run() {
                saveCsv();
            }
        });
        catalog.addButton(run);
        catalog.addButton(csv);
        catalog.onSelect(new Runnable() {
            public void run() {
                chooseReport();
            }
        });
        resultTable.setAutoCreateRowSorter(true);
        resultTable.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);

        JPanel top = new JPanel(new BorderLayout(4, 4));
        top.add(catalog, BorderLayout.CENTER);
        top.add(filterHolder, BorderLayout.SOUTH);
        JPanel bottom = new JPanel(new BorderLayout(4, 4));
        JPanel line = new JPanel(new FlowLayout(FlowLayout.LEFT));
        line.add(resultLine);
        bottom.add(line, BorderLayout.NORTH);
        bottom.add(Ui.scroll(resultTable), BorderLayout.CENTER);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, bottom);
        split.setResizeWeight(0.4);
        add(split, BorderLayout.CENTER);
        run.setEnabled(false);
        csv.setEnabled(false);
    }

    @Override
    public String title() {
        return "Reports";
    }

    @Override
    public String permission() {
        return "REPORT_RUN";
    }

    @Override
    public void onShow() {
        catalog.search();
    }

    /** Names of the filters in a catalog row: a list of names, or a list of objects with a {@code name}. */
    static List<String> filterNames(Object filters) {
        List<String> out = new ArrayList<String>();
        if (filters instanceof List) {
            for (Object o : (List<?>) filters) {
                if (o instanceof Map) {
                    Object n = ((Map<?, ?>) o).get("name");
                    if (n != null) {
                        out.add(String.valueOf(n));
                    }
                } else if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        }
        return out;
    }

    /** Builds the filter form for the chosen report from the filter names the server listed. */
    private void chooseReport() {
        Map<String, Object> row = catalog.selected();
        filterHolder.removeAll();
        filters = new Form(3);
        if (row == null) {
            reportCode = null;
            run.setEnabled(false);
            csv.setEnabled(false);
        } else {
            reportCode = Ui.text(row.get("code"));
            List<String> names = filterNames(row.get("filters"));
            for (int i = 0; i < names.size(); i++) {
                String n = names.get(i);
                if (n.endsWith("Date")) {
                    filters.date(n, n, false);
                } else if (n.equals("days") || n.equals("treatyId") || n.equals("agentId")) {
                    filters.integer(n, n, false, 0, Integer.MAX_VALUE);
                } else {
                    filters.text(n, n, false);
                }
            }
            if (names.isEmpty()) {
                filterHolder.add(new JLabel("This report has no filters."), BorderLayout.CENTER);
            } else {
                filterHolder.add(filters.panel(), BorderLayout.CENTER);
            }
            run.setEnabled(true);
            csv.setEnabled(true);
        }
        filterHolder.revalidate();
        filterHolder.repaint();
    }

    private Map<String, Object> requestBody() {
        if (reportCode == null) {
            setStatus("Select a report first.");
            return null;
        }
        Map<String, Object> values = filters.collect();
        if (values == null) {
            setStatus("Please correct the marked filters.");
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<String, Object>(values);
        body.put("code", reportCode);
        return body;
    }

    private void runReport() {
        Map<String, Object> body = requestBody();
        if (body == null) {
            return;
        }
        resultLine.setText("Running...");
        call("report", "run", body, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                result.setReport(data);
                for (int i = 0; i < resultTable.getColumnCount(); i++) {
                    resultTable.getColumnModel().getColumn(i).setPreferredWidth(130);
                }
                Object n = data.get("rowCount");
                String line = Ui.text(data.get("title")) + ": " + (n == null ? String.valueOf(result.getRowCount())
                        : Ui.text(n)) + " rows";
                if (Boolean.TRUE.equals(data.get("truncated"))) {
                    line = line + ". The server cut the result short: narrow the filters to see every row.";
                }
                if (result.getRowCount() == 0) {
                    line = Ui.text(data.get("title")) + ": no rows for these filters.";
                }
                resultLine.setText(line);
                setStatus("Report finished.");
            }

            @Override
            public boolean failed(com.pinsure.applet.ApiFailure f) {
                resultLine.setText(f.getMessage());
                return false;
            }
        }, run, csv);
    }

    private void saveCsv() {
        Map<String, Object> body = requestBody();
        if (body == null) {
            return;
        }
        setStatus("Preparing the CSV file...");
        call("report", "csv", body, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                Object text = data.get("csv");
                if (!(text instanceof String)) {
                    Ui.error(ReportScreen.this, "The server sent no CSV text.");
                    return;
                }
                String name = Ui.text(data.get("fileName"));
                File target = FileDialogs.chooseSave(ReportScreen.this, name.length() == 0 ? "report.csv" : name);
                if (target == null) {
                    setStatus("Save cancelled; nothing was written.");
                    return;
                }
                try {
                    byte[] bytes = ((String) text).getBytes(Charset.forName("UTF-8"));
                    FileDialogs.write(target, bytes);
                    setStatus("Saved " + bytes.length + " bytes to " + target.getName() + ".");
                } catch (IOException ex) {
                    Ui.error(ReportScreen.this, "The file could not be saved.");
                }
            }
        }, run, csv);
    }
}
