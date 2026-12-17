package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.util.Map;

import javax.swing.JButton;

import com.pinsure.applet.Form;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * Subrogation of the open claim: subro/list, subro/create, subro/status, subro/recover. It lives inside the claim
 * detail and is not a menu item; it extends Screen only to reuse the request helpers and the status line.
 */
final class SubrogationPanel extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel list;
    private final JButton create;
    private final JButton demandSent;
    private final JButton close;
    private final JButton recover;
    private Object claimId;

    SubrogationPanel(PinsureApplet app) {
        super(app);
        list = new ListPanel(app, "subro", "list", null, null,
                new String[] {"Id", "Target party", "Demand", "Recovered", "Status", "Opened", "Opened by", "Closed"},
                new String[] {"subroId", "targetParty", "demandAmt", "recoveredAmt", "statusCode", "openedAt",
                    "openedBy", "closedAt"},
                "No subrogation recorded for this claim.");
        list.requireParent("Open a claim to see its subrogation.");
        create = button("New demand", 'N', new Runnable() {
            public void run() {
                create();
            }
        });
        demandSent = button("Demand sent", 'D', new Runnable() {
            public void run() {
                changeStatus("DEMAND_SENT");
            }
        });
        close = button("Close", 'C', new Runnable() {
            public void run() {
                changeStatus("CLOSED");
            }
        });
        recover = button("Record recovery", 'R', new Runnable() {
            public void run() {
                recover();
            }
        });
        list.addButton(create);
        list.addButton(demandSent);
        list.addButton(close);
        list.addButton(recover);
        add(list, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Subrogation";
    }

    /** Called by the claim screen whenever a claim is opened. */
    void setClaim(Object id) {
        this.claimId = id;
        setEditing();
        list.clear();
        list.setFixed(args("claimId", id));
        list.search();
    }

    private void setEditing() {
        boolean edit = claimId != null && session().hasPermission("CLAIM_EDIT");
        create.setEnabled(edit);
        demandSent.setEnabled(edit);
        close.setEnabled(edit);
        recover.setEnabled(claimId != null && session().hasPermission("CLAIM_PAY"));
    }

    private Runnable reload() {
        return new Runnable() {
            public void run() {
                list.search();
            }
        };
    }

    private Map<String, Object> selectedRow() {
        Map<String, Object> row = list.selected();
        if (row == null) {
            setStatus("Select a subrogation row first.");
        }
        return row;
    }

    private void create() {
        Form f = new Form();
        f.text("targetParty", "Target party", true);
        f.money("demandAmt", "Demand amount", true);
        formAct("New subrogation demand", f, "subro", "create", args("claimId", claimId), "Create", reload());
    }

    private void changeStatus(String status) {
        Map<String, Object> row = selectedRow();
        if (row == null) {
            return;
        }
        if (!Ui.confirm(this, "Set subrogation " + Ui.text(row.get("subroId")) + " to " + status + "?")) {
            return;
        }
        act("Subrogation status", "subro", "status", args("subroId", row.get("subroId"), "status", status), reload(),
                demandSent, close);
    }

    private void recover() {
        Map<String, Object> row = selectedRow();
        if (row == null) {
            return;
        }
        Form f = new Form();
        f.money("amount", "Amount received", true);
        f.date("receivedDate", "Received date", true);
        f.text("referenceNo", "Reference no", false);
        formAct("Record recovery", f, "subro", "recover", args("subroId", row.get("subroId")), "Record", reload());
    }
}
