package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JSplitPane;

import com.pinsure.applet.Form;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * comm/statement (agent statement for a date range), comm/schedule and comm/scheduleSave. Rates are fractions as the
 * schedule stores them (0.1200 is 12 percent).
 */
public final class CommissionScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel statement;
    private final ListPanel schedule;
    private final JLabel totals = new JLabel(" ");
    private final JButton editRate;

    public CommissionScreen(PinsureApplet app) {
        super(app);
        Form f = new Form(3);
        JComboBox agent = f.combo("agentId", "Agent", true, new JComboBox());
        lookups().agents(agent, false);
        f.date("fromDate", "From", true);
        f.date("toDate", "To", true);
        statement = new ListPanel(app, "comm", "statement", f, null,
                new String[] {"Policy id", "Policy no", "Type", "Basis", "Commission", "Date"},
                new String[] {"policyId", "policyNo", "txnType", "basisAmt", "commissionAmt", "createdAt"},
                "No commission transactions in this period.");
        statement.afterLoad(new Runnable() {
            public void run() {
                Map<String, Object> data = statement.lastData();
                if (data == null) {
                    return;
                }
                totals.setText("Total basis " + Ui.text(data.get("totalBasis")) + "   Total commission "
                        + Ui.text(data.get("totalCommission")));
            }
        });
        JLabel hint = new JLabel("Statement for one agent and period; totals come from the server.");
        javax.swing.JPanel top = new javax.swing.JPanel(new BorderLayout(4, 4));
        top.add(statement, BorderLayout.CENTER);
        javax.swing.JPanel foot = new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT));
        foot.add(totals);
        foot.add(hint);
        top.add(foot, BorderLayout.SOUTH);

        schedule = new ListPanel(app, "comm", "schedule", null, null,
                new String[] {"Policy type", "Transaction", "Rate"},
                new String[] {"policyType", "txnType", "ratePct"}, "The commission schedule is empty.");
        editRate = button("Change rate", 'C', new Runnable() {
            public void run() {
                changeRate();
            }
        });
        schedule.addButton(editRate);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, schedule);
        split.setResizeWeight(0.6);
        add(split, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Commissions";
    }

    @Override
    public String permission() {
        return "BILLING_VIEW";
    }

    @Override
    public void onShow() {
        setEditing();
        schedule.search();
    }

    private void setEditing() {
        editRate.setEnabled(session().hasPermission("BILLING_APPROVE"));
    }

    private void changeRate() {
        Map<String, Object> row = schedule.selected();
        if (row == null) {
            setStatus("Select a schedule row first.");
            return;
        }
        Form f = new Form();
        f.decimal("ratePct", "Rate (fraction, for example 0.1200)", true, 4);
        f.set("ratePct", row.get("ratePct"));
        formAct("Commission rate " + Ui.text(row.get("policyType")) + " " + Ui.text(row.get("txnType")), f, "comm",
                "scheduleSave", args("policyType", row.get("policyType"), "txnType", row.get("txnType")), "Save",
                new Runnable() {
                    public void run() {
                        schedule.search();
                    }
                });
    }
}
