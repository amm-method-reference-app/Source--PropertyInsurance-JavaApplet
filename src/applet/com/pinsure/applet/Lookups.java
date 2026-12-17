package com.pinsure.applet;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JComboBox;

/**
 * Combo box sources from the lookup module, cached for the life of one sign-in. Created on sign-in and dropped on
 * sign-out so no reference data outlives the session. All methods run on the EDT.
 */
public final class Lookups {
    private final ApiClient api;
    private final Map<String, List<Choice>> cache = new HashMap<String, List<Choice>>();

    public Lookups(ApiClient api) {
        this.api = api;
    }

    /** Fills the box with lookup/list values for a category (for example STATE, LOSS_TYPE). */
    public void category(JComboBox box, String category, boolean blank) {
        load("category:" + category, "lookup", "list", Detail.args("category", category), "lookupCode", "label",
                box, blank);
    }

    /** Fills the box with lookup/states. */
    public void states(JComboBox box, boolean blank) {
        load("states", "lookup", "states", null, "lookupCode", "label", box, blank);
    }

    /** Fills the box with active agents (value agentId). */
    public void agents(JComboBox box, boolean blank) {
        load("agents", "lookup", "agents", null, "agentId", "agentName", box, blank);
    }

    /** Fills the box with active payment plans (value planCode). */
    public void plans(JComboBox box, boolean blank) {
        load("plans", "lookup", "plans", null, "planCode", "planName", box, blank);
    }

    /** Fills the box with rating coverages (value coverageCode). */
    public void coverages(JComboBox box, boolean blank) {
        load("coverages", "lookup", "coverages", null, "coverageCode", "description", box, blank);
    }

    private void load(final String key, String module, String action, Map<String, Object> body,
            final String valueKey, final String labelKey, final JComboBox box, final boolean blank) {
        List<Choice> cached = cache.get(key);
        if (cached != null) {
            fill(box, cached, blank);
            return;
        }
        api.submit(module, action, body, new Callback() {
            @Override
            public void success(Map<String, Object> data) {
                List<Choice> choices = Ui.choices(Ui.rows(data), valueKey, labelKey);
                cache.put(key, choices);
                fill(box, choices, blank);
            }
        });
    }

    private static void fill(JComboBox box, List<Choice> choices, boolean blank) {
        Ui.fill(box, choices, blank);
    }
}
