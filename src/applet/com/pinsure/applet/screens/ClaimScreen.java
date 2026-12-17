package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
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
 * claim/search, get, fnol, assign, activityAdd, activityDone, reserve, reserveDecide, payment, paymentDecide,
 * paymentVoid, status, myQueue, fraudQueue, fraudScore, fraudDisposition. Subrogation of the open claim is shown by
 * {@link SubrogationPanel}. Buttons follow the user's permissions; the server checks every action again, including
 * the rule that the requester of a reserve or payment cannot approve it.
 */
public final class ClaimScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private static final String[] CLAIM_HEADERS = {"Claim no", "Policy no", "Customer", "Status", "Loss type",
        "Loss date", "Assigned to", "Reserve", "Paid"};
    private static final String[] CLAIM_KEYS = {"claimNo", "policyNo", "customerName", "status|statusCode", "lossType",
        "lossDate", "assignedTo", "totalReserve", "totalPaid"};

    private final ListPanel search;
    private final ListPanel queue;
    private final ListPanel fraud;
    private final JTextArea summary = new JTextArea(10, 60);
    private final RowPanel reserves = new RowPanel(
            new String[] {"Id", "Amount", "Reason", "Status", "Requested by", "Requested", "Decided by", "Decided"},
            new String[] {"reserveId", "reserveAmt", "reasonText", "statusCode", "requestedBy", "requestedAt",
                "decidedBy", "decidedAt"});
    private final RowPanel payments = new RowPanel(
            new String[] {"No", "Payee", "Payee type", "Type", "Amount", "Status", "1099", "Requested by", "Decided by"},
            new String[] {"paymentNo", "payeeName", "payeeType", "paymentType", "paymentAmt", "statusCode",
                "form1099Flag", "requestedBy", "decidedBy"});
    private final RowPanel activities = new RowPanel(
            new String[] {"Id", "Type", "Description", "Due", "Status", "Created by", "Completed"},
            new String[] {"activityId", "activityType", "description", "dueDate", "statusCode", "createdBy",
                "completedAt"});
    private final SubrogationPanel subro;

    private final JButton assign;
    private final JButton changeStatus;
    private final JButton fraudScore;
    private final JButton fraudDisposition;
    private final JButton newClaim;
    private final JButton addReserve;
    private final JButton approveReserve;
    private final JButton rejectReserve;
    private final JButton newPayment;
    private final JButton approvePayment;
    private final JButton rejectPayment;
    private final JButton voidPayment;
    private final JButton addActivity;
    private final JButton doneActivity;

    private Map<String, Object> claim;
    private List<String> transitions = new ArrayList<String>();

    public ClaimScreen(PinsureApplet app) {
        super(app);
        Form criteria = new Form(3);
        criteria.text("claimNo", "Claim no", false);
        criteria.text("policyNo", "Policy no", false);
        criteria.combo("status", "Status", false, "FNOL", "ASSIGNED", "INVESTIGATING", "ASSESSED", "APPROVED",
                "SETTLED", "DENIED", "CLOSED", "REOPENED", "LITIGATION");
        criteria.text("assignedTo", "Assigned to (username)", false);
        lookups().category(criteria.combo("lossType", "Loss type", false, new JComboBox()), "LOSS_TYPE", true);
        criteria.date("fromDate", "Loss from", false);
        criteria.date("toDate", "Loss to", false);
        search = new ListPanel(app, "claim", "search", criteria, null, CLAIM_HEADERS, CLAIM_KEYS,
                "No claims match these criteria.");
        newClaim = button("New claim (FNOL)", 'N', new Runnable() {
            public void run() {
                fnol();
            }
        });
        search.addButton(openButton(search));
        search.addButton(newClaim);

        queue = new ListPanel(app, "claim", "myQueue", null, null, CLAIM_HEADERS, CLAIM_KEYS,
                "No open claims are assigned to you.");
        queue.addButton(openButton(queue));

        Form fq = new Form(2);
        fq.check("onlySiu", "Only claims referred to SIU");
        fraud = new ListPanel(app, "claim", "fraudQueue", fq, null,
                new String[] {"Claim no", "Status", "Loss type", "Loss date", "Assigned to", "Fraud score", "SIU",
                    "Reserve"},
                new String[] {"claimNo", "status|statusCode", "lossType", "lossDate", "assignedTo", "fraudScore",
                    "siuFlag", "totalReserve"},
                "No claims in the fraud queue.");
        fraud.addButton(openButton(fraud));

        JTabbedPane lists = new JTabbedPane();
        lists.addTab("Search", search);
        lists.addTab("My queue", queue);
        lists.addTab("Fraud queue", fraud);

        summary.setEditable(false);
        summary.setText("Open a claim to see its coverage, history and fraud scores.");
        assign = button("Assign", 'A', new Runnable() {
            public void run() {
                assign();
            }
        });
        changeStatus = button("Change status", 'S', new Runnable() {
            public void run() {
                changeStatus();
            }
        });
        fraudScore = button("Fraud score", 'F', new Runnable() {
            public void run() {
                fraudScore();
            }
        });
        fraudDisposition = button("Fraud disposition", 'D', new Runnable() {
            public void run() {
                fraudDisposition();
            }
        });
        JPanel claimBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        claimBar.add(assign);
        claimBar.add(changeStatus);
        claimBar.add(fraudScore);
        claimBar.add(fraudDisposition);

        addReserve = button("Request reserve", 'R', new Runnable() {
            public void run() {
                addReserve();
            }
        });
        approveReserve = button("Approve", 'p', new Runnable() {
            public void run() {
                decideReserve(true);
            }
        });
        rejectReserve = button("Reject", 'j', new Runnable() {
            public void run() {
                decideReserve(false);
            }
        });
        reserves.addButton(addReserve);
        reserves.addButton(approveReserve);
        reserves.addButton(rejectReserve);

        newPayment = button("Request payment", 'Y', new Runnable() {
            public void run() {
                newPayment();
            }
        });
        approvePayment = button("Approve", 'p', new Runnable() {
            public void run() {
                decidePayment(true);
            }
        });
        rejectPayment = button("Reject", 'j', new Runnable() {
            public void run() {
                decidePayment(false);
            }
        });
        voidPayment = button("Void", 'V', new Runnable() {
            public void run() {
                voidPayment();
            }
        });
        payments.addButton(newPayment);
        payments.addButton(approvePayment);
        payments.addButton(rejectPayment);
        payments.addButton(voidPayment);

        addActivity = button("Add activity", 'c', new Runnable() {
            public void run() {
                addActivity();
            }
        });
        doneActivity = button("Mark done", 'M', new Runnable() {
            public void run() {
                doneActivity();
            }
        });
        activities.addButton(addActivity);
        activities.addButton(doneActivity);

        subro = new SubrogationPanel(app);

        JTabbedPane detail = new JTabbedPane();
        detail.addTab("Summary", Ui.scroll(summary));
        detail.addTab("Reserves", reserves);
        detail.addTab("Payments", payments);
        detail.addTab("Activities", activities);
        detail.addTab("Subrogation", subro);
        JPanel lower = new JPanel(new BorderLayout(4, 4));
        lower.add(claimBar, BorderLayout.NORTH);
        lower.add(detail, BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, lists, lower);
        split.setResizeWeight(0.45);
        add(split, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Claims";
    }

    @Override
    public String permission() {
        return "CLAIM_VIEW";
    }

    @Override
    public void onShow() {
        setEditing();
        queue.search();
    }

    private JButton openButton(final ListPanel list) {
        final JButton[] self = new JButton[1];
        self[0] = button("Open", 'O', new Runnable() {
            public void run() {
                Map<String, Object> row = list.selected();
                if (row == null) {
                    setStatus("Select a claim in the list first.");
                } else {
                    load(row.get("claimId"), self[0]);
                }
            }
        });
        return self[0];
    }

    /** Controls follow the user's permissions and whether a claim is open; the server checks each action again. */
    private void setEditing() {
        boolean open = claim != null;
        boolean edit = session().hasPermission("CLAIM_EDIT");
        boolean reserve = session().hasPermission("CLAIM_RESERVE");
        boolean pay = session().hasPermission("CLAIM_PAY");
        boolean approve = session().hasPermission("CLAIM_APPROVE");
        boolean fraudRole = session().hasPermission("CLAIM_FRAUD");
        newClaim.setEnabled(edit);
        assign.setEnabled(open && session().hasPermission("CLAIM_ASSIGN"));
        changeStatus.setEnabled(open && edit);
        fraudScore.setEnabled(open && fraudRole);
        fraudDisposition.setEnabled(open && fraudRole);
        addReserve.setEnabled(open && reserve);
        approveReserve.setEnabled(open && approve);
        rejectReserve.setEnabled(open && approve);
        newPayment.setEnabled(open && pay);
        approvePayment.setEnabled(open && approve);
        rejectPayment.setEnabled(open && approve);
        voidPayment.setEnabled(open && approve);
        addActivity.setEnabled(open && edit);
        doneActivity.setEnabled(open && edit);
    }

    private boolean needClaim() {
        if (claim == null) {
            setStatus("Open a claim first.");
            return true;
        }
        return false;
    }

    private void load(Object claimId, JComponent... disable) {
        if (claimId == null) {
            setStatus("This row has no claim id.");
            return;
        }
        setStatus("Loading claim...");
        call("claim", "get", args("claimId", claimId), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                claim = Ui.map(data, "claim");
                transitions = Ui.strings(data, "allowedTransitions");
                reserves.setRows(Ui.list(data, "reserves"));
                payments.setRows(Ui.list(data, "payments"));
                activities.setRows(Ui.list(data, "activities"));
                Map<String, Object> rest = new LinkedHashMap<String, Object>(data);
                rest.remove("reserves");
                rest.remove("payments");
                rest.remove("activities");
                rest.remove("subrogation");
                summary.setText(Detail.render(rest));
                summary.setCaretPosition(0);
                subro.setClaim(claim.get("claimId"));
                setEditing();
                setStatus("Claim " + Ui.text(claim.get("claimNo")) + " loaded.");
            }
        }, disable);
    }

    private Runnable reloadCurrent() {
        return new Runnable() {
            public void run() {
                if (claim != null) {
                    load(claim.get("claimId"));
                }
            }
        };
    }

    // ------------------------------------------------------------------ claim actions
    private void fnol() {
        Form f = new Form(2);
        f.integer("policyId", "Policy id", true, 1, Integer.MAX_VALUE);
        f.date("lossDate", "Loss date", true);
        lookups().category(f.combo("lossType", "Loss type", true, new JComboBox()), "LOSS_TYPE", false);
        f.money("lossEstimate", "Loss estimate", true);
        f.area("lossDescription", "Loss description", true);
        f.flag("policeReportFlag", "Police report filed");
        FormDialog.open(app, this, "New claim (first notice of loss)", f, "claim", "fnol", null, "Create",
                new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        Map<String, Object> c = Ui.map(data, "claim");
                        setStatus("Claim " + Ui.text(c.get("claimNo")) + " created.");
                        FormDialog.showText(ClaimScreen.this, "Claim created", Detail.render(data));
                        load(c.get("claimId"));
                    }
                });
    }

    private void assign() {
        if (needClaim()) {
            return;
        }
        Form f = new Form();
        f.text("assignedTo", "Assign to (username)", true);
        formAct("Assign claim " + Ui.text(claim.get("claimNo")), f, "claim", "assign",
                args("claimId", claim.get("claimId"), "rowVersion", claim.get("rowVersion")), "Assign",
                reloadCurrent());
    }

    private void changeStatus() {
        if (needClaim()) {
            return;
        }
        if (transitions.isEmpty()) {
            setStatus("The server lists no status changes from " + Ui.text(claim.get("statusCode")) + ".");
            return;
        }
        Form f = new Form();
        Ui.fill(f.combo("toStatus", "New status", true, new JComboBox()), Ui.choicesOf(transitions), false);
        f.area("note", "Note (required for denied and closed)", false);
        formAct("Change status of claim " + Ui.text(claim.get("claimNo")), f, "claim", "status",
                args("claimId", claim.get("claimId"), "rowVersion", claim.get("rowVersion")), "Change",
                reloadCurrent());
    }

    private void fraudScore() {
        if (needClaim()) {
            return;
        }
        act("Fraud score", "claim", "fraudScore", args("claimId", claim.get("claimId")), reloadCurrent(),
                fraudScore);
    }

    private void fraudDisposition() {
        if (needClaim()) {
            return;
        }
        Form f = new Form();
        f.combo("disposition", "Disposition", true, "CLEARED", "CONFIRMED");
        f.area("note", "Note", true);
        formAct("Fraud disposition for claim " + Ui.text(claim.get("claimNo")), f, "claim", "fraudDisposition",
                args("claimId", claim.get("claimId")), "Record", reloadCurrent());
    }

    // ------------------------------------------------------------------ reserves
    private void addReserve() {
        if (needClaim()) {
            return;
        }
        Form f = new Form();
        f.money("amount", "Reserve amount", true);
        f.area("reason", "Reason", true);
        formAct("Request reserve", f, "claim", "reserve", args("claimId", claim.get("claimId")), "Request",
                reloadCurrent());
    }

    private void decideReserve(boolean approve) {
        Map<String, Object> row = reserves.selected();
        if (row == null) {
            setStatus("Select a reserve in the table first.");
            return;
        }
        Form f = new Form();
        f.area("note", "Note", false);
        formAct((approve ? "Approve" : "Reject") + " reserve " + Ui.text(row.get("reserveId")), f, "claim",
                "reserveDecide", args("reserveId", row.get("reserveId"), "approve", Boolean.valueOf(approve)),
                approve ? "Approve" : "Reject", reloadCurrent());
    }

    // ------------------------------------------------------------------ payments
    private void newPayment() {
        if (needClaim()) {
            return;
        }
        Form f = new Form(2);
        f.text("payeeName", "Payee name", true);
        lookups().category(f.combo("payeeType", "Payee type", true, new JComboBox()), "PAYEE_TYPE", false);
        lookups().category(f.combo("paymentType", "Payment type", true, new JComboBox()), "PAYMENT_TYPE", false);
        f.money("amount", "Amount", true);
        formAct("Request payment", f, "claim", "payment", args("claimId", claim.get("claimId")), "Request",
                reloadCurrent());
    }

    private void decidePayment(boolean approve) {
        Map<String, Object> row = payments.selected();
        if (row == null) {
            setStatus("Select a payment in the table first.");
            return;
        }
        Form f = new Form();
        f.area("note", "Note", false);
        formAct((approve ? "Approve" : "Reject") + " payment " + Ui.text(row.get("paymentNo")), f, "claim",
                "paymentDecide", args("paymentId", row.get("paymentId"), "approve", Boolean.valueOf(approve)),
                approve ? "Approve" : "Reject", reloadCurrent());
    }

    private void voidPayment() {
        Map<String, Object> row = payments.selected();
        if (row == null) {
            setStatus("Select a payment in the table first.");
            return;
        }
        Form f = new Form();
        f.area("reason", "Reason", true);
        formAct("Void payment " + Ui.text(row.get("paymentNo")), f, "claim", "paymentVoid",
                args("paymentId", row.get("paymentId")), "Void", reloadCurrent());
    }

    // ------------------------------------------------------------------ activities
    private void addActivity() {
        if (needClaim()) {
            return;
        }
        Form f = new Form();
        lookups().category(f.combo("activityType", "Type", true, new JComboBox()), "ACTIVITY_TYPE", false);
        f.area("description", "Description", true);
        f.date("dueDate", "Due date", false);
        formAct("Add activity", f, "claim", "activityAdd", args("claimId", claim.get("claimId")), "Add",
                reloadCurrent());
    }

    private void doneActivity() {
        Map<String, Object> row = activities.selected();
        if (row == null) {
            setStatus("Select an activity in the table first.");
            return;
        }
        act("Complete activity", "claim", "activityDone", args("activityId", row.get("activityId")),
                reloadCurrent(), doneActivity);
    }
}
