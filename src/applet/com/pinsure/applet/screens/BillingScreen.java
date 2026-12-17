package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JPanel;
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
import com.pinsure.common.Dates;

/**
 * billing/account, invoices, pay, returnPayment, refundRequest, refundDecide, refundIssue, refunds, planSave.
 * Payment plans are listed with lookup/plans (the contract has no billing list action for them; that lookup returns
 * the active plans).
 */
public final class BillingScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final JTabbedPane tabs = new JTabbedPane();
    private final Form accountForm = new Form(2);
    private final JButton loadAccount;
    private final JTextArea summary = new JTextArea(6, 60);
    private final RowPanel accountInvoices = new RowPanel(
            new String[] {"Invoice", "Installment", "Due", "Amount due", "Paid", "Late fee", "Status"},
            new String[] {"invoiceNo", "installmentNo", "dueDate", "amountDue", "amountPaid", "lateFeeAmt",
                "statusCode"});
    private final RowPanel accountPayments = new RowPanel(
            new String[] {"Id", "Reference", "Date", "Amount", "Method", "Status", "Return reason"},
            new String[] {"paymentId", "paymentRef", "paymentDate", "amount", "methodCode", "statusCode",
                "returnReason"});
    private final JButton pay;
    private final JButton returnPayment;
    private final JButton requestRefund;
    private final ListPanel invoices;
    private final ListPanel refunds;
    private final ListPanel plans;
    private final JButton approveRefund;
    private final JButton rejectRefund;
    private final JButton issueRefund;
    private final JButton newPlan;
    private final JButton editPlan;
    private Object accountPolicyId;

    public BillingScreen(PinsureApplet app) {
        super(app);
        // ---- account tab
        accountForm.integer("policyId", "Policy id", true, 1, Integer.MAX_VALUE);
        loadAccount = button("Load account", 'L', new Runnable() {
            public void run() {
                Map<String, Object> v = accountForm.collect();
                if (v == null) {
                    setStatus("Please correct the marked fields.");
                    return;
                }
                loadAccount(v.get("policyId"));
            }
        });
        Ui.defaultButton(accountForm.panel(), loadAccount);
        pay = button("Take payment", 'P', new Runnable() {
            public void run() {
                payDialog();
            }
        });
        returnPayment = button("Return payment", 'R', new Runnable() {
            public void run() {
                returnPaymentDialog();
            }
        });
        requestRefund = button("Request refund", 'F', new Runnable() {
            public void run() {
                refundRequestDialog();
            }
        });
        accountPayments.addButton(pay);
        accountPayments.addButton(returnPayment);
        accountPayments.addButton(requestRefund);
        summary.setEditable(false);
        summary.setText("Enter a policy id and load its billing account.");
        JPanel top = new JPanel(new BorderLayout(4, 4));
        top.add(accountForm.panel(), BorderLayout.CENTER);
        JPanel loadBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        loadBar.add(loadAccount);
        top.add(loadBar, BorderLayout.EAST);
        JSplitPane tables = new JSplitPane(JSplitPane.VERTICAL_SPLIT, accountInvoices, accountPayments);
        tables.setResizeWeight(0.5);
        JPanel accountTab = new JPanel(new BorderLayout(4, 4));
        JPanel head = new JPanel(new BorderLayout(4, 4));
        head.add(top, BorderLayout.NORTH);
        head.add(Ui.scroll(summary), BorderLayout.CENTER);
        accountTab.add(head, BorderLayout.NORTH);
        accountTab.add(tables, BorderLayout.CENTER);

        // ---- invoices tab
        Form fi = new Form(3);
        fi.combo("status", "Status", false, "OPEN", "PARTIAL", "PAID", "VOID");
        fi.check("overdueOnly", "Overdue only");
        fi.text("policyNo", "Policy no", false);
        invoices = new ListPanel(app, "billing", "invoices", fi, null,
                new String[] {"Invoice", "Policy no", "Installment", "Due", "Amount due", "Paid", "Late fee", "Status"},
                new String[] {"invoiceNo", "policyNo", "installmentNo", "dueDate", "amountDue", "amountPaid",
                    "lateFeeAmt", "statusCode"},
                "No invoices match these criteria.");
        invoices.addButton(button("Open account", 'O', new Runnable() {
            public void run() {
                Map<String, Object> row = invoices.selected();
                if (row == null || row.get("policyId") == null) {
                    setStatus("Select an invoice first.");
                    return;
                }
                accountForm.set("policyId", row.get("policyId"));
                tabs.setSelectedIndex(0);
                loadAccount(row.get("policyId"));
            }
        }));

        // ---- refunds tab
        Form fr = new Form(2);
        fr.combo("status", "Status", false, "PENDING", "APPROVED", "REJECTED", "ISSUED");
        refunds = new ListPanel(app, "billing", "refunds", fr, null,
                new String[] {"Refund no", "Policy id", "Amount", "Reason", "Status", "Requested by", "Requested",
                    "Decided by", "Issued"},
                new String[] {"refundNo", "policyId", "amount", "reasonText", "statusCode", "requestedBy",
                    "requestedAt", "decidedBy", "issuedAt"},
                "No refunds match these criteria.");
        approveRefund = button("Approve", 'A', new Runnable() {
            public void run() {
                decideRefund(true);
            }
        });
        rejectRefund = button("Reject", 'J', new Runnable() {
            public void run() {
                decideRefund(false);
            }
        });
        issueRefund = button("Issue", 'I', new Runnable() {
            public void run() {
                issueRefund();
            }
        });
        refunds.addButton(approveRefund);
        refunds.addButton(rejectRefund);
        refunds.addButton(issueRefund);

        // ---- plans tab
        plans = new ListPanel(app, "lookup", "plans", null, null,
                new String[] {"Plan code", "Name", "Installments", "Down payment %", "Late fee", "Active"},
                new String[] {"planCode", "planName", "installments", "downPaymentPct", "lateFeeAmt", "activeFlag"},
                "No payment plans.");
        newPlan = button("New plan", 'N', new Runnable() {
            public void run() {
                planDialog(null);
            }
        });
        editPlan = button("Edit plan", 'E', new Runnable() {
            public void run() {
                Map<String, Object> row = plans.selected();
                if (row == null) {
                    setStatus("Select a plan first.");
                } else {
                    planDialog(row);
                }
            }
        });
        plans.addButton(newPlan);
        plans.addButton(editPlan);

        tabs.addTab("Account", accountTab);
        tabs.addTab("Invoices", invoices);
        tabs.addTab("Refunds", refunds);
        tabs.addTab("Payment plans", plans);
        add(tabs, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Billing";
    }

    @Override
    public String permission() {
        return "BILLING_VIEW";
    }

    @Override
    public void onShow() {
        setEditing();
    }

    private void setEditing() {
        boolean open = accountPolicyId != null;
        pay.setEnabled(open && session().hasPermission("BILLING_PAY"));
        returnPayment.setEnabled(open && session().hasPermission("BILLING_PAY"));
        requestRefund.setEnabled(open && session().hasPermission("BILLING_REFUND"));
        approveRefund.setEnabled(session().hasPermission("BILLING_APPROVE"));
        rejectRefund.setEnabled(session().hasPermission("BILLING_APPROVE"));
        issueRefund.setEnabled(session().hasPermission("BILLING_REFUND"));
        newPlan.setEnabled(session().hasPermission("BILLING_APPROVE"));
        editPlan.setEnabled(session().hasPermission("BILLING_APPROVE"));
    }

    private void loadAccount(final Object policyId) {
        setStatus("Loading the billing account...");
        call("billing", "account", args("policyId", policyId), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                accountPolicyId = policyId;
                showAccount(data);
            }
        }, loadAccount);
    }

    private void showAccount(Map<String, Object> data) {
        accountInvoices.setRows(Ui.list(data, "invoices"));
        accountPayments.setRows(Ui.list(data, "payments"));
        Map<String, Object> rest = new LinkedHashMap<String, Object>(data);
        rest.remove("invoices");
        rest.remove("payments");
        summary.setText(Detail.render(rest));
        summary.setCaretPosition(0);
        setEditing();
        setStatus("Billing account loaded.");
    }

    private Runnable reloadAccount() {
        return new Runnable() {
            public void run() {
                if (accountPolicyId != null) {
                    loadAccount(accountPolicyId);
                }
            }
        };
    }

    private void payDialog() {
        if (accountPolicyId == null) {
            setStatus("Load a billing account first.");
            return;
        }
        Form f = new Form();
        f.money("amount", "Amount", true);
        f.combo("methodCode", "Method", true, "CHECK", "CARD", "ACH", "CASH");
        f.date("paymentDate", "Payment date", true);
        f.set("paymentDate", Dates.format(new Date()));
        formAct("Take payment", f, "billing", "pay", args("policyId", accountPolicyId), "Post payment",
                reloadAccount());
    }

    private void returnPaymentDialog() {
        Map<String, Object> row = accountPayments.selected();
        if (row == null) {
            setStatus("Select a payment first.");
            return;
        }
        Form f = new Form();
        f.text("reason", "Return reason", true);
        formAct("Return payment " + Ui.text(row.get("paymentRef")), f, "billing", "returnPayment",
                args("paymentId", row.get("paymentId")), "Return payment", reloadAccount());
    }

    private void refundRequestDialog() {
        if (accountPolicyId == null) {
            setStatus("Load a billing account first.");
            return;
        }
        Form f = new Form();
        f.money("amount", "Refund amount", true);
        f.area("reason", "Reason", true);
        formAct("Request refund", f, "billing", "refundRequest", args("policyId", accountPolicyId), "Request",
                reloadAccount());
    }

    private void decideRefund(boolean approve) {
        Map<String, Object> row = refunds.selected();
        if (row == null) {
            setStatus("Select a refund first.");
            return;
        }
        Form f = new Form();
        f.area("note", "Note", false);
        formAct((approve ? "Approve" : "Reject") + " refund " + Ui.text(row.get("refundNo")), f, "billing",
                "refundDecide", args("refundId", row.get("refundId"), "approve", Boolean.valueOf(approve)),
                approve ? "Approve" : "Reject", reloadRefunds());
    }

    private void issueRefund() {
        Map<String, Object> row = refunds.selected();
        if (row == null) {
            setStatus("Select a refund first.");
            return;
        }
        if (!Ui.confirm(this, "Issue refund " + Ui.text(row.get("refundNo")) + " for " + Ui.text(row.get("amount"))
                + "?")) {
            return;
        }
        act("Issue refund", "billing", "refundIssue", args("refundId", row.get("refundId")), reloadRefunds(),
                issueRefund);
    }

    private Runnable reloadRefunds() {
        return new Runnable() {
            public void run() {
                refunds.search();
            }
        };
    }

    private void planDialog(Map<String, Object> row) {
        Form f = new Form(2);
        f.text("planCode", "Plan code", true);
        f.text("planName", "Plan name", true);
        f.integer("installments", "Installments (1-12)", true, 1, 12);
        f.decimal("downPaymentPct", "Down payment %", true, 2);
        f.money("lateFeeAmt", "Late fee", true);
        f.flag("activeFlag", "Active");
        if (row != null) {
            f.fillFrom(row);
            f.lock("planCode");
        } else {
            f.set("activeFlag", "1");
        }
        formAct(row == null ? "New payment plan" : "Edit payment plan", f, "billing", "planSave", null, "Save",
                new Runnable() {
                    public void run() {
                        plans.search();
                    }
                });
    }
}
