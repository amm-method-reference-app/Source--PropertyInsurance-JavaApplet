package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Detail;
import com.pinsure.applet.Form;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * reins/treaties, treatySave, cessions, cedePolicy and summary. Cession percent is a fraction between 0 and 1.
 */
public final class ReinsuranceScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel treaties;
    private final ListPanel cessions;
    private final JTextArea summary = new JTextArea(6, 50);
    private final JTabbedPane lower;
    private final JButton newTreaty;
    private final JButton editTreaty;
    private final JButton cede;
    private final JButton showSummary;

    public ReinsuranceScreen(PinsureApplet app) {
        super(app);
        treaties = new ListPanel(app, "reins", "treaties", null, null,
                new String[] {"Treaty no", "Name", "Type", "Reinsurer", "Effective", "Expires", "Cession", "Retention",
                    "Limit", "Status"},
                new String[] {"treatyNo", "treatyName", "treatyType", "reinsurerName", "effectiveDate",
                    "expirationDate", "cessionPct", "retentionAmt", "treatyLimit", "statusCode"},
                "No treaties defined.");
        newTreaty = button("New treaty", 'N', new Runnable() {
            public void run() {
                treatyDialog(null);
            }
        });
        editTreaty = button("Edit treaty", 'E', new Runnable() {
            public void run() {
                Map<String, Object> row = treaties.selected();
                if (row == null) {
                    setStatus("Select a treaty first.");
                } else {
                    treatyDialog(row);
                }
            }
        });
        showSummary = button("Summary", 'S', new Runnable() {
            public void run() {
                loadSummary();
            }
        });
        cede = button("Cede a policy", 'C', new Runnable() {
            public void run() {
                cedePolicy();
            }
        });
        treaties.addButton(newTreaty);
        treaties.addButton(editTreaty);
        treaties.addButton(showSummary);
        treaties.addButton(cede);
        treaties.onSelect(new Runnable() {
            public void run() {
                Map<String, Object> row = treaties.selected();
                if (row != null) {
                    cessions.setFixed(args("treatyId", row.get("treatyId")));
                    cessions.search();
                }
            }
        });

        Form f = new Form(2);
        f.combo("cessionType", "Cession type", false, "PREMIUM", "LOSS");
        cessions = new ListPanel(app, "reins", "cessions", f, null,
                new String[] {"Id", "Policy id", "Claim id", "Type", "Basis", "Ceded", "Created"},
                new String[] {"cessionId", "policyId", "claimId", "cessionType", "basisAmt", "cededAmt", "createdAt"},
                "No cessions for this treaty.");
        cessions.requireParent("Select a treaty to list its cessions.");

        summary.setEditable(false);
        summary.setText("Select a treaty and press Summary.");
        lower = new JTabbedPane();
        lower.addTab("Cessions", cessions);
        lower.addTab("Summary", Ui.scroll(summary));
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, treaties, lower);
        split.setResizeWeight(0.5);
        add(split, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Reinsurance";
    }

    @Override
    public String permission() {
        return "REINS_VIEW";
    }

    @Override
    public void onShow() {
        setEditing();
        treaties.search();
    }

    private void setEditing() {
        boolean edit = session().hasPermission("REINS_EDIT");
        newTreaty.setEnabled(edit);
        editTreaty.setEnabled(edit);
        cede.setEnabled(edit);
    }

    private void treatyDialog(Map<String, Object> row) {
        Form f = new Form(2);
        f.text("treatyNo", "Treaty no", true);
        f.text("treatyName", "Treaty name", true);
        f.combo("treatyType", "Type", true, "QUOTA_SHARE", "SURPLUS", "XOL");
        f.text("reinsurerName", "Reinsurer", true);
        f.date("effectiveDate", "Effective", true);
        f.date("expirationDate", "Expires", true);
        f.decimal("cessionPct", "Cession (0 to 1)", true, 4);
        f.money("retentionAmt", "Retention", true);
        f.money("treatyLimit", "Treaty limit", true);
        f.combo("statusCode", "Status", true, "ACTIVE", "EXPIRED");
        if (row != null) {
            f.fillFrom(row);
            f.lock("treatyNo");
        }
        formAct(row == null ? "New treaty" : "Edit treaty", f, "reins", "treatySave", null, "Save", new Runnable() {
            public void run() {
                treaties.search();
            }
        });
    }

    private void loadSummary() {
        Map<String, Object> row = treaties.selected();
        if (row == null) {
            setStatus("Select a treaty first.");
            return;
        }
        setStatus("Loading the treaty summary...");
        call("reins", "summary", args("treatyId", row.get("treatyId")), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                summary.setText(Detail.render(data));
                summary.setCaretPosition(0);
                lower.setSelectedIndex(1);
                setStatus("Treaty summary loaded.");
            }
        }, showSummary);
    }

    private void cedePolicy() {
        Form f = new Form();
        f.integer("policyId", "Policy id", true, 1, Integer.MAX_VALUE);
        formAct("Cede a policy to the active treaties", f, "reins", "cedePolicy", null, "Cede", new Runnable() {
            public void run() {
                Map<String, Object> row = treaties.selected();
                if (row != null) {
                    cessions.search();
                }
            }
        });
    }
}
