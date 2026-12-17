package com.pinsure.applet.screens;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import javax.swing.JList;
import javax.swing.JScrollPane;
import javax.swing.ListSelectionModel;

import com.pinsure.applet.Form;

/**
 * Multi-select list of codes (role codes, permission codes) that contributes one list value to a {@link Form}. The
 * list is shown through {@link #component()}; the form reads the selected codes in order.
 */
final class CodeChooser implements Form.Value {
    private final String[] codes;
    private final JList list;
    private final JScrollPane pane;
    private final String requiredMessage;

    /** @param requiredMessage shown when nothing is selected; the form then cannot be sent */
    CodeChooser(String[] codes, String requiredMessage) {
        this.codes = codes.clone();
        this.requiredMessage = requiredMessage;
        this.list = new JList(this.codes);
        this.list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        this.list.setVisibleRowCount(Math.min(8, Math.max(3, this.codes.length)));
        this.pane = new JScrollPane(list);
    }

    /** The component to place in the form. */
    JScrollPane component() {
        return pane;
    }

    /** Selects exactly the codes given; unknown codes are ignored. */
    void select(Collection<String> values) {
        List<Integer> idx = new ArrayList<Integer>();
        for (int i = 0; i < codes.length; i++) {
            if (values != null && values.contains(codes[i])) {
                idx.add(Integer.valueOf(i));
            }
        }
        int[] arr = new int[idx.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = idx.get(i).intValue();
        }
        list.setSelectedIndices(arr);
    }

    /** The selected codes as a list of strings. */
    public Object value() {
        List<String> out = new ArrayList<String>();
        Object[] sel = list.getSelectedValues();
        for (int i = 0; i < sel.length; i++) {
            out.add(String.valueOf(sel[i]));
        }
        return out;
    }

    public String problem() {
        return list.getSelectedIndices().length == 0 ? requiredMessage : null;
    }
}
