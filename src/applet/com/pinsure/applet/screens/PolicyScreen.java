package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;

import com.pinsure.applet.Callback;
import com.pinsure.applet.Detail;
import com.pinsure.applet.Form;
import com.pinsure.applet.FormDialog;
import com.pinsure.applet.ListPanel;
import com.pinsure.applet.PinsureApplet;
import com.pinsure.applet.Screen;
import com.pinsure.applet.Ui;

/**
 * policy/search, get, ratePreview, quote, requote, bind, endorse, renew, cancel, reinstate. The action buttons are
 * enabled from {@code allowedActions[]} of policy/get and the permission of each action; the server still decides.
 */
public final class PolicyScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel search;
    private final JTextArea detail = new JTextArea(12, 60);
    private final JButton newQuote;
    private final JButton preview;
    private final JButton btnRequote;
    private final JButton btnBind;
    private final JButton btnEndorse;
    private final JButton btnRenew;
    private final JButton btnCancel;
    private final JButton btnReinstate;
    /** The open policy row (policy object of policy/get), or null. */
    private Map<String, Object> policy;
    /** The whole policy/get response of the open policy, or null. */
    private Map<String, Object> policyData;
    /** Action names the server listed for the open policy. */
    private Set<String> allowed = new HashSet<String>();

    public PolicyScreen(PinsureApplet app) {
        super(app);
        Form criteria = new Form(3);
        criteria.text("policyNo", "Policy no", false);
        criteria.text("customerName", "Customer name", false);
        criteria.combo("status", "Status", false, "QUOTE", "REFERRED", "DECLINED", "BOUND", "ACTIVE", "CANCELLED",
                "EXPIRED");
        lookups().agents(criteria.combo("agentId", "Agent", false, new JComboBox()), true);
        criteria.date("expiringBefore", "Expiring before", false);
        search = new ListPanel(app, "policy", "search", criteria, null,
                new String[] {"Policy no", "Customer", "Property", "Status", "Type", "Effective", "Expires", "Premium",
                    "Agent"},
                new String[] {"policyNo", "customerName", "propertyAddress", "status|statusCode", "policyType",
                    "effectiveDate", "expirationDate", "totalPremium", "agentName"},
                "No policies match these criteria.");
        search.addButton(button("Open", 'O', new Runnable() {
            public void run() {
                Map<String, Object> row = search.selected();
                if (row == null) {
                    setStatus("Select a policy in the result list first.");
                } else {
                    load(row.get("policyId"));
                }
            }
        }));
        newQuote = button("New quote", 'N', new Runnable() {
            public void run() {
                newQuote();
            }
        });
        preview = button("Rate preview", 'P', new Runnable() {
            public void run() {
                ratePreview();
            }
        });
        search.addButton(newQuote);
        search.addButton(preview);

        btnRequote = button("Requote", 'q', new Runnable() {
            public void run() {
                requote();
            }
        });
        btnBind = button("Bind", 'B', new Runnable() {
            public void run() {
                bind();
            }
        });
        btnEndorse = button("Endorse", 'E', new Runnable() {
            public void run() {
                endorse();
            }
        });
        btnRenew = button("Renew", 'R', new Runnable() {
            public void run() {
                renew();
            }
        });
        btnCancel = button("Cancel policy", 'C', new Runnable() {
            public void run() {
                cancelPolicy();
            }
        });
        btnReinstate = button("Reinstate", 'I', new Runnable() {
            public void run() {
                reinstate();
            }
        });
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        actions.add(btnRequote);
        actions.add(btnBind);
        actions.add(btnEndorse);
        actions.add(btnRenew);
        actions.add(btnCancel);
        actions.add(btnReinstate);
        detail.setEditable(false);
        detail.setText("Open a policy to see its coverages, history, invoices and claims.");
        JPanel lower = new JPanel(new BorderLayout(4, 4));
        lower.add(actions, BorderLayout.NORTH);
        lower.add(Ui.scroll(detail), BorderLayout.CENTER);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, search, lower);
        split.setResizeWeight(0.5);
        add(split, BorderLayout.CENTER);
        enableActions();
    }

    @Override
    public String title() {
        return "Policies";
    }

    @Override
    public String permission() {
        return "POLICY_VIEW";
    }

    @Override
    public void onShow() {
        boolean quote = session().hasPermission("POLICY_QUOTE");
        newQuote.setEnabled(quote);
        preview.setEnabled(quote);
        enableActions();
    }

    /** A button is enabled when the server lists its action for the open policy and the user holds the permission. */
    private void enableActions() {
        btnRequote.setEnabled(allowed.contains("requote") && session().hasPermission("POLICY_QUOTE"));
        btnBind.setEnabled(allowed.contains("bind") && session().hasPermission("POLICY_BIND"));
        btnEndorse.setEnabled(allowed.contains("endorse") && session().hasPermission("POLICY_ENDORSE"));
        btnRenew.setEnabled(allowed.contains("renew") && session().hasPermission("POLICY_RENEW"));
        btnCancel.setEnabled(allowed.contains("cancel") && session().hasPermission("POLICY_CANCEL"));
        btnReinstate.setEnabled(allowed.contains("reinstate") && session().hasPermission("POLICY_CANCEL"));
    }

    private void load(final Object policyId) {
        if (policyId == null) {
            setStatus("This row has no policy id.");
            return;
        }
        setStatus("Loading policy...");
        call("policy", "get", args("policyId", policyId), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                policyData = data;
                policy = Ui.map(data, "policy");
                allowed = new HashSet<String>();
                Object a = data.get("allowedActions");
                if (a instanceof List) {
                    for (Object o : (List<?>) a) {
                        allowed.add(String.valueOf(o));
                    }
                }
                enableActions();
                detail.setText(Detail.render(data));
                detail.setCaretPosition(0);
                setStatus("Policy " + Ui.text(policy.get("policyNo")) + " loaded.");
            }
        });
    }

    private boolean needPolicy() {
        if (policy == null) {
            setStatus("Open a policy first.");
            return true;
        }
        return false;
    }

    private Runnable reloadCurrent() {
        return new Runnable() {
            public void run() {
                if (policy != null) {
                    load(policy.get("policyId"));
                }
            }
        };
    }

    /** The quote fields of the contract; shared by ratePreview, quote and requote. */
    private Form quoteForm(CoverageEditor coverages) {
        Form f = new Form(2);
        f.integer("customerId", "Customer id", true, 1, Integer.MAX_VALUE);
        f.integer("propertyId", "Property id", true, 1, Integer.MAX_VALUE);
        lookups().agents(f.combo("agentId", "Agent", true, new JComboBox()), false);
        f.combo("policyType", "Policy type", true, "HO3", "HO5", "HO6", "DP3");
        f.combo("termMonths", "Term (months)", true, "12", "6");
        f.date("effectiveDate", "Effective date", true);
        f.combo("deductible", "Deductible", true, "500", "1000", "2500", "5000");
        lookups().plans(f.combo("paymentPlanCode", "Payment plan", true, new JComboBox()), false);
        f.component("coverages", "Coverages (code and limit)", coverages, coverages);
        return f;
    }

    private void ratePreview() {
        CoverageEditor cov = new CoverageEditor(lookups());
        FormDialog.open(app, this, "Rate preview", quoteForm(cov), "policy", "ratePreview", null, "Preview",
                new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        setStatus("Rate preview done. Nothing was saved.");
                        FormDialog.showText(PolicyScreen.this, "Rate preview (nothing was saved)",
                                Detail.render(data));
                    }
                });
    }

    private void newQuote() {
        CoverageEditor cov = new CoverageEditor(lookups());
        FormDialog.open(app, this, "New quote", quoteForm(cov), "policy", "quote", null, "Quote", new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                quoteDone(data);
            }
        });
    }

    private void requote() {
        if (needPolicy()) {
            return;
        }
        CoverageEditor cov = new CoverageEditor(lookups());
        Form f = quoteForm(cov);
        f.fillFrom(policy);
        f.set("deductible", policy.get("deductibleAmt"));
        f.lock("customerId");
        f.lock("propertyId");
        cov.setFrom(Ui.list(policyData, "coverages"));
        FormDialog.open(app, this, "Requote " + Ui.text(policy.get("policyNo")), f, "policy", "requote",
                args("policyId", policy.get("policyId"), "rowVersion", policy.get("rowVersion")), "Requote",
                new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        quoteDone(data);
                    }
                });
    }

    /** Shows the server's quote result and reopens the policy it returned. */
    private void quoteDone(Map<String, Object> data) {
        Map<String, Object> p = Ui.map(data, "policy");
        setStatus("Policy " + Ui.text(p.get("policyNo")) + " is now " + Ui.text(p.get("statusCode")) + ".");
        FormDialog.showText(this, "Quote result", Detail.render(data));
        load(p.get("policyId"));
    }

    private void bind() {
        if (needPolicy()) {
            return;
        }
        if (!Ui.confirm(this, "Bind policy " + Ui.text(policy.get("policyNo")) + "? This creates the invoices.")) {
            return;
        }
        act("Bind policy", "policy", "bind",
                args("policyId", policy.get("policyId"), "rowVersion", policy.get("rowVersion")), reloadCurrent(),
                btnBind);
    }

    private void endorse() {
        if (needPolicy()) {
            return;
        }
        Form f = new Form();
        lookups().coverages(f.combo("coverageCode", "Coverage", true, new JComboBox()), false);
        f.money("newLimit", "New limit", true);
        f.date("effectiveDate", "Effective date", true);
        f.area("description", "Description", false);
        formAct("Endorse policy " + Ui.text(policy.get("policyNo")), f, "policy", "endorse",
                args("policyId", policy.get("policyId")), "Endorse", reloadCurrent());
    }

    private void renew() {
        if (needPolicy()) {
            return;
        }
        if (!Ui.confirm(this, "Create the renewal quote for policy " + Ui.text(policy.get("policyNo")) + "?")) {
            return;
        }
        act("Renew policy", "policy", "renew", args("policyId", policy.get("policyId")), reloadCurrent(), btnRenew);
    }

    private void cancelPolicy() {
        if (needPolicy()) {
            return;
        }
        Form f = new Form();
        f.date("effectiveDate", "Cancellation date", true);
        f.area("reason", "Reason", true);
        formAct("Cancel policy " + Ui.text(policy.get("policyNo")), f, "policy", "cancel",
                args("policyId", policy.get("policyId")), "Cancel policy", reloadCurrent());
    }

    private void reinstate() {
        if (needPolicy()) {
            return;
        }
        Form f = new Form();
        f.area("reason", "Reason", true);
        formAct("Reinstate policy " + Ui.text(policy.get("policyNo")), f, "policy", "reinstate",
                args("policyId", policy.get("policyId")), "Reinstate", reloadCurrent());
    }
}
