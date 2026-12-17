package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComboBox;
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
 * uw/referrals, decide, worksheet, moratoriums, moratoriumCreate, moratoriumLift, rates, rateBaseSave,
 * rateFactorSave. Referral decisions need UW_DECIDE; the rate and moratorium changes need UW_RATES.
 */
public final class UnderwritingScreen extends Screen {
    private static final long serialVersionUID = 1L;

    private final ListPanel referrals;
    private final ListPanel moratoria;
    private final JTextArea worksheet = new JTextArea(12, 60);
    private final JTextArea rates = new JTextArea(12, 60);
    private final JButton decide;
    private final JButton rateBase;
    private final JButton rateFactor;
    private final JButton newMoratorium;
    private final JButton liftMoratorium;
    private final JButton loadRates;

    public UnderwritingScreen(PinsureApplet app) {
        super(app);
        Form ref = new Form(2);
        ref.combo("status", "Status", false, "PENDING", "APPROVED", "DECLINED", "CONDITIONAL");
        referrals = new ListPanel(app, "uw", "referrals", ref, null,
                new String[] {"Referral", "Policy no", "Customer", "Reason", "Status", "Requested", "Requested by"},
                new String[] {"referralId", "policyNo", "customerName", "reasonText|reasonCode", "statusCode",
                    "requestedAt", "requestedBy"},
                "No referrals match these criteria.");
        decide = button("Decide", 'D', new Runnable() {
            public void run() {
                decide();
            }
        });
        referrals.addButton(decide);
        referrals.afterLoad(new Runnable() {
            public void run() {
                decide.setEnabled(session().hasPermission("UW_DECIDE"));
            }
        });
        referrals.addButton(button("Worksheet", 'W', new Runnable() {
            public void run() {
                worksheet();
            }
        }));

        Form mor = new Form(2);
        mor.check("activeOnly", "Active only");
        moratoria = new ListPanel(app, "uw", "moratoriums", mor, null,
                new String[] {"Id", "State", "Territory", "Policy type", "Reason", "From", "To", "Active"},
                new String[] {"moratoriumId", "stateCode", "territoryCode", "policyType", "reasonText", "effectiveDate",
                    "endDate", "activeFlag"},
                "No moratoriums match these criteria.");
        newMoratorium = button("New moratorium", 'N', new Runnable() {
            public void run() {
                newMoratorium();
            }
        });
        liftMoratorium = button("Lift", 'L', new Runnable() {
            public void run() {
                liftMoratorium();
            }
        });
        moratoria.addButton(newMoratorium);
        moratoria.addButton(liftMoratorium);

        rates.setEditable(false);
        rates.setText("Load the rating tables to see the base rates, coverage multipliers and factors.");
        loadRates = button("Load rating tables", 'T', new Runnable() {
            public void run() {
                loadRates();
            }
        });
        rateBase = button("Save base rate", 'B', new Runnable() {
            public void run() {
                rateBaseDialog();
            }
        });
        rateFactor = button("Save factor", 'F', new Runnable() {
            public void run() {
                rateFactorDialog();
            }
        });
        JPanel ratesTop = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        ratesTop.add(loadRates);
        ratesTop.add(rateBase);
        ratesTop.add(rateFactor);
        JPanel ratesPanel = new JPanel(new BorderLayout(4, 4));
        ratesPanel.add(ratesTop, BorderLayout.NORTH);
        ratesPanel.add(Ui.scroll(rates), BorderLayout.CENTER);

        JPanel worksheetPanel = new JPanel(new BorderLayout(4, 4));
        worksheetPanel.add(Ui.scroll(worksheet), BorderLayout.CENTER);
        worksheet.setEditable(false);
        worksheet.setText("Select a referral and press Worksheet to see the rating of its policy.");

        JSplitPane referralSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, referrals, worksheetPanel);
        referralSplit.setResizeWeight(0.55);

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Referrals", referralSplit);
        tabs.addTab("Moratoriums", moratoria);
        tabs.addTab("Rating tables", ratesPanel);
        add(tabs, BorderLayout.CENTER);
        setEditing();
    }

    @Override
    public String title() {
        return "Underwriting";
    }

    @Override
    public String permission() {
        return "UW_VIEW";
    }

    @Override
    public void onShow() {
        setEditing();
    }

    /** Edit controls follow the user's permissions; the server checks each action again. */
    private void setEditing() {
        boolean decider = session().hasPermission("UW_DECIDE");
        boolean rater = session().hasPermission("UW_RATES");
        decide.setEnabled(decider);
        newMoratorium.setEnabled(rater);
        liftMoratorium.setEnabled(rater);
        rateBase.setEnabled(rater);
        rateFactor.setEnabled(rater);
    }

    private Map<String, Object> selectedReferral() {
        Map<String, Object> row = referrals.selected();
        if (row == null) {
            setStatus("Select a referral in the result list first.");
        }
        return row;
    }

    private void worksheet() {
        Map<String, Object> row = selectedReferral();
        if (row == null) {
            return;
        }
        call("uw", "worksheet", args("policyId", row.get("policyId")), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                worksheet.setText(Detail.render(data));
                worksheet.setCaretPosition(0);
                setStatus("Worksheet loaded.");
            }
        });
    }

    private void decide() {
        final Map<String, Object> row = selectedReferral();
        if (row == null) {
            return;
        }
        Form f = new Form();
        JComboBox dec = f.combo("decision", "Decision", true, "APPROVED", "DECLINED", "CONDITIONAL");
        f.area("note", "Note (required for conditional)", true);
        FormDialog.open(app, this, "Decide referral " + Ui.text(row.get("referralId")), f, "uw", "decide",
                args("referralId", row.get("referralId")), "Decide", new Callback() {
                    @Override
                    public void success(Map<String, Object> data) {
                        setStatus("Referral decided.");
                        FormDialog.showText(UnderwritingScreen.this, "Referral decision", Detail.render(data));
                        referrals.search();
                    }
                });
    }

    private void newMoratorium() {
        Form f = new Form(2);
        JComboBox state = f.combo("stateCode", "State", true, new JComboBox());
        lookups().states(state, false);
        f.text("reasonText", "Reason", true);
        f.date("effectiveDate", "Effective date", true);
        f.date("endDate", "End date", true);
        f.text("territoryCode", "Territory code", false);
        f.combo("policyType", "Policy type", false, "HO3", "HO5", "HO6", "DP3");
        FormDialog.open(app, this, "New moratorium", f, "uw", "moratoriumCreate", null, "Create", new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus("Moratorium created.");
                FormDialog.showText(UnderwritingScreen.this, "Moratorium created", Detail.render(data));
                moratoria.search();
            }
        });
    }

    private void liftMoratorium() {
        Map<String, Object> row = moratoria.selected();
        if (row == null) {
            setStatus("Select a moratorium in the list first.");
            return;
        }
        if (!Ui.confirm(this, "Lift moratorium " + Ui.text(row.get("moratoriumId")) + "?")) {
            return;
        }
        act("Lift moratorium", "uw", "moratoriumLift", args("moratoriumId", row.get("moratoriumId")),
                new Runnable() {
                    public void run() {
                        moratoria.search();
                    }
                }, liftMoratorium);
    }

    private void loadRates() {
        call("uw", "rates", args(), new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                rates.setText(Detail.render(data));
                rates.setCaretPosition(0);
                setStatus("Rating tables loaded.");
            }
        }, loadRates);
    }

    private void rateBaseDialog() {
        Form f = new Form(2);
        f.combo("policyType", "Policy type", true, "HO3", "HO5", "HO6", "DP3");
        JComboBox state = f.combo("stateCode", "State", true, new JComboBox());
        lookups().states(state, false);
        lookups().category(f.combo("constructionType", "Construction", true, new JComboBox()), "CONSTRUCTION",
                false);
        f.decimal("ratePer1000", "Rate per 1000", true, 4);
        f.money("minPremium", "Minimum premium", true);
        FormDialog.open(app, this, "Save base rate", f, "uw", "rateBaseSave", null, "Save", new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus("Base rate saved.");
                FormDialog.showText(UnderwritingScreen.this, "Base rate saved", Detail.render(data));
                loadRates();
            }
        });
    }

    private void rateFactorDialog() {
        Form f = new Form(2);
        f.text("factorType", "Factor type (for example AGE_BAND)", true);
        f.text("factorCode", "Factor code", true);
        f.decimal("factorValue", "Factor value (0.3 to 3.0)", true, 4);
        FormDialog.open(app, this, "Save rating factor", f, "uw", "rateFactorSave", null, "Save", new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                setStatus("Rating factor saved.");
                FormDialog.showText(UnderwritingScreen.this, "Rating factor saved", Detail.render(data));
                loadRates();
            }
        });
    }
}
