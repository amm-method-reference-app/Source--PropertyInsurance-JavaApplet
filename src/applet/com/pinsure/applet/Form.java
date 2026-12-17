package com.pinsure.applet;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;

import com.pinsure.common.Dates;
import com.pinsure.common.Money;

/**
 * A labelled form. Client-side checks (required, money, date, whole number) are a convenience; the server answers
 * E_VALIDATION with field names and {@link #showFieldErrors} highlights each named field with the server text.
 * Values are collected with the same field names the API uses.
 */
public final class Form {
    private static final Color ERROR_COLOR = new Color(176, 0, 32);

    private enum Kind { TEXT, PASSWORD, AREA, MONEY, DECIMAL, DATE, INTEGER, COMBO, CHECK }

    private static final class Field {
        final String key;
        final String label;
        final Kind kind;
        final boolean required;
        final JComponent input;
        final JLabel error = new JLabel(" ");
        int min = Integer.MIN_VALUE;
        int max = Integer.MAX_VALUE;
        int scale = 2;
        boolean numeric;

        Field(String key, String label, Kind kind, boolean required, JComponent input) {
            this.key = key;
            this.label = label;
            this.kind = kind;
            this.required = required;
            this.input = input;
            error.setForeground(ERROR_COLOR);
        }
    }

    private final List<Field> fields = new ArrayList<Field>();
    private final Map<String, Field> byKey = new LinkedHashMap<String, Field>();
    private final Map<String, Value> values = new LinkedHashMap<String, Value>();
    private final Map<String, JLabel> valueErrors = new LinkedHashMap<String, JLabel>();
    private final int columns;
    private final JPanel panel = new JPanel(new GridBagLayout());
    private int rowY;
    private int colIdx;

    public Form() {
        this(1);
    }

    /** @param columns number of label/field column pairs; 1 for a dialog, 2 or 3 for a search bar */
    public Form(int columns) {
        this.columns = Math.max(1, columns);
    }

    public JPanel panel() {
        return panel;
    }

    // ------------------------------------------------------------------ field factories
    public JTextField text(String key, String label, boolean required) {
        JTextField f = new JTextField(16);
        add(new Field(key, label, Kind.TEXT, required, f));
        return f;
    }

    public JPasswordField password(String key, String label, boolean required) {
        JPasswordField f = new JPasswordField(16);
        add(new Field(key, label, Kind.PASSWORD, required, f));
        return f;
    }

    public JTextArea area(String key, String label, boolean required) {
        JTextArea a = new JTextArea(3, 24);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        add(new Field(key, label, Kind.AREA, required, a));
        return a;
    }

    /** Money with at most two decimals, parsed by Money.parse and sent as a JSON string. */
    public JTextField money(String key, String label, boolean required) {
        JTextField f = new JTextField(12);
        add(new Field(key, label, Kind.MONEY, required, f));
        return f;
    }

    /** A decimal with at most {@code scale} fraction digits (rates, percentages), sent as a JSON string. */
    public JTextField decimal(String key, String label, boolean required, int scale) {
        JTextField f = new JTextField(10);
        Field fd = new Field(key, label, Kind.DECIMAL, required, f);
        fd.scale = scale;
        add(fd);
        return f;
    }

    /** A date as yyyy-MM-dd. */
    public JTextField date(String key, String label, boolean required) {
        JTextField f = new JTextField(10);
        f.setToolTipText("yyyy-MM-dd");
        add(new Field(key, label + " (yyyy-MM-dd)", Kind.DATE, required, f));
        return f;
    }

    public JTextField integer(String key, String label, boolean required, int min, int max) {
        JTextField f = new JTextField(8);
        Field fd = new Field(key, label, Kind.INTEGER, required, f);
        fd.min = min;
        fd.max = max;
        add(fd);
        return f;
    }

    public JComboBox combo(String key, String label, boolean required, JComboBox box) {
        add(new Field(key, label, Kind.COMBO, required, box));
        return box;
    }

    /** A combo box over fixed values the contract names (the label equals the value). */
    public JComboBox combo(String key, String label, boolean required, String... values) {
        JComboBox box = new JComboBox();
        if (!required) {
            box.addItem(new Choice("", ""));
        }
        for (int i = 0; i < values.length; i++) {
            box.addItem(new Choice(values[i], values[i]));
        }
        return combo(key, label, required, box);
    }

    /** A check box sent as the JSON boolean true or false (for example approve, activeOnly, force). */
    public JCheckBox check(String key, String label) {
        JCheckBox c = new JCheckBox();
        add(new Field(key, label, Kind.CHECK, false, c));
        return c;
    }

    /** A check box for a database flag column (activeFlag, policeReportFlag): sent as the number 1 or 0. */
    public JCheckBox flag(String key, String label) {
        JCheckBox c = new JCheckBox();
        Field fd = new Field(key, label, Kind.CHECK, false, c);
        fd.numeric = true;
        add(fd);
        return c;
    }

    /** A component that contributes one request value (for example a list of coverages). */
    public interface Value {
        /** The value to send. */
        Object value();

        /** Why the current input cannot be sent, or null when it is acceptable. */
        String problem();
    }

    /**
     * Adds a component on its own row whose {@link Value} is collected under {@code key}. Server field errors for the
     * key are shown below the component.
     */
    public void component(String key, String label, JComponent c, Value v) {
        JLabel error = new JLabel(" ");
        error.setForeground(ERROR_COLOR);
        JPanel holder = new JPanel(new java.awt.BorderLayout());
        holder.add(c, java.awt.BorderLayout.CENTER);
        holder.add(error, java.awt.BorderLayout.SOUTH);
        component(label, holder);
        values.put(key, v);
        valueErrors.put(key, error);
    }

    /** Adds an arbitrary component on its own row spanning the form width (for example a coverage editor). */
    public void component(String label, JComponent c) {
        if (colIdx > 0) {
            rowY += 2;
        }
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0;
        g.gridy = rowY;
        g.gridwidth = columns * 2;
        g.weightx = 1.0;
        g.anchor = GridBagConstraints.WEST;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.insets = new Insets(4, 4, 2, 4);
        JPanel box = new JPanel(new java.awt.BorderLayout());
        box.add(new JLabel(label), java.awt.BorderLayout.NORTH);
        box.add(c, java.awt.BorderLayout.CENTER);
        panel.add(box, g);
        colIdx = columns;
    }

    private void add(Field f) {
        fields.add(f);
        byKey.put(f.key, f);
        if (colIdx >= columns) {
            rowY += 2;
            colIdx = 0;
        }
        int x = colIdx * 2;
        colIdx++;
        GridBagConstraints g = new GridBagConstraints();
        g.gridy = rowY;
        g.anchor = GridBagConstraints.WEST;
        g.insets = new Insets(3, 4, 0, 4);
        g.gridx = x;
        JLabel l = new JLabel(f.label + (f.required ? " *" : ""));
        l.setLabelFor(f.input);
        panel.add(l, g);
        g.gridx = x + 1;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.weightx = 1.0;
        if (f.kind == Kind.AREA) {
            JScrollPane sp = new JScrollPane(f.input);
            sp.setPreferredSize(new Dimension(260, 64));
            panel.add(sp, g);
        } else {
            panel.add(f.input, g);
        }
        GridBagConstraints ge = new GridBagConstraints();
        ge.gridy = rowY + 1;
        ge.gridx = x + 1;
        ge.anchor = GridBagConstraints.WEST;
        ge.insets = new Insets(0, 4, 0, 4);
        panel.add(f.error, ge);
    }

    // ------------------------------------------------------------------ values
    /** Sets a field from server text. For combo boxes the matching choice is selected; unknown values are ignored. */
    public void set(String key, Object value) {
        Field f = byKey.get(key);
        if (f == null) {
            return;
        }
        String s = value == null ? "" : String.valueOf(value);
        if (f.kind == Kind.COMBO) {
            select((JComboBox) f.input, s);
        } else if (f.kind == Kind.CHECK) {
            ((JCheckBox) f.input).setSelected("1".equals(s) || "true".equalsIgnoreCase(s));
        } else if (f.input instanceof javax.swing.text.JTextComponent) {
            ((javax.swing.text.JTextComponent) f.input).setText(s);
        }
    }

    /** Prefills every field that has a key in the server row (for example a customer being edited). */
    public void fillFrom(Map<String, Object> row) {
        for (int i = 0; i < fields.size(); i++) {
            Field f = fields.get(i);
            if (row.containsKey(f.key)) {
                set(f.key, row.get(f.key));
            }
        }
    }

    /** Makes a field read-only (ids that identify the record being changed). */
    public void lock(String key) {
        Field f = byKey.get(key);
        if (f != null) {
            f.input.setEnabled(false);
        }
    }

    /** Client property holding a value to select once a combo box filled from a lookup has its items. */
    static final String PENDING_SELECTION = "pinsure.pendingSelection";

    /**
     * Selects the choice whose value equals the text, or whose number equals it (so "500.00" matches "500"). When no
     * item matches yet (the lookup is still loading) the value is kept and selected when the items arrive.
     */
    public static void select(JComboBox box, String text) {
        if (!selectNow(box, text)) {
            box.putClientProperty(PENDING_SELECTION, text);
        }
    }

    static boolean selectNow(JComboBox box, String text) {
        for (int i = 0; i < box.getItemCount(); i++) {
            Object o = box.getItemAt(i);
            if (o instanceof Choice && sameValue(((Choice) o).value(), text)) {
                box.setSelectedIndex(i);
                box.putClientProperty(PENDING_SELECTION, null);
                return true;
            }
        }
        return false;
    }

    static boolean sameValue(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        try {
            return new BigDecimal(a).compareTo(new BigDecimal(b)) == 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    public void clearErrors() {
        for (int i = 0; i < fields.size(); i++) {
            fields.get(i).error.setText(" ");
        }
        for (JLabel l : valueErrors.values()) {
            l.setText(" ");
        }
    }

    /** Clears all field text and combo selections back to the first entry. Passwords are wiped. */
    public void reset() {
        for (int i = 0; i < fields.size(); i++) {
            Field f = fields.get(i);
            if (f.kind == Kind.COMBO) {
                if (((JComboBox) f.input).getItemCount() > 0) {
                    ((JComboBox) f.input).setSelectedIndex(0);
                }
            } else if (f.kind == Kind.CHECK) {
                ((JCheckBox) f.input).setSelected(false);
            } else if (f.input instanceof javax.swing.text.JTextComponent) {
                ((javax.swing.text.JTextComponent) f.input).setText("");
            }
        }
        clearErrors();
    }

    /** Shows the server's text next to each named field. Names the form does not have are returned as one line. */
    public String showFieldErrors(Map<String, String> serverFields) {
        StringBuilder unknown = new StringBuilder();
        for (Map.Entry<String, String> e : serverFields.entrySet()) {
            Field f = byKey.get(e.getKey());
            JLabel valueError = valueErrors.get(e.getKey());
            if (f != null) {
                f.error.setText(e.getValue());
            } else if (valueError != null) {
                valueError.setText(e.getValue());
            } else {
                if (unknown.length() > 0) {
                    unknown.append("; ");
                }
                unknown.append(e.getKey()).append(": ").append(e.getValue());
            }
        }
        return unknown.toString();
    }

    /**
     * Validates and collects the values. Returns null (and shows the problems next to the fields) when a
     * client-side check fails. Blank optional fields are left out of the result.
     */
    public Map<String, Object> collect() {
        clearErrors();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        boolean ok = true;
        for (int i = 0; i < fields.size(); i++) {
            Field f = fields.get(i);
            String problem = read(f, out);
            if (problem != null) {
                f.error.setText(problem);
                ok = false;
            }
        }
        for (Map.Entry<String, Value> e : values.entrySet()) {
            String problem = e.getValue().problem();
            if (problem != null) {
                valueErrors.get(e.getKey()).setText(problem);
                ok = false;
            } else {
                out.put(e.getKey(), e.getValue().value());
            }
        }
        return ok ? out : null;
    }

    private String read(Field f, Map<String, Object> out) {
        if (f.kind == Kind.CHECK) {
            boolean on = ((JCheckBox) f.input).isSelected();
            out.put(f.key, f.numeric ? (Object) Long.valueOf(on ? 1L : 0L) : (Object) Boolean.valueOf(on));
            return null;
        }
        if (f.kind == Kind.COMBO) {
            Object sel = ((JComboBox) f.input).getSelectedItem();
            String v = sel instanceof Choice ? ((Choice) sel).value() : "";
            if (v.length() == 0) {
                return f.required ? "Required" : null;
            }
            out.put(f.key, v);
            return null;
        }
        String raw;
        if (f.kind == Kind.PASSWORD) {
            raw = new String(((JPasswordField) f.input).getPassword());
        } else {
            raw = ((javax.swing.text.JTextComponent) f.input).getText();
        }
        String t = f.kind == Kind.PASSWORD ? raw : raw.trim();
        if (t.length() == 0) {
            return f.required ? "Required" : null;
        }
        switch (f.kind) {
            case MONEY: {
                BigDecimal v = Money.parse(t);
                if (v == null) {
                    return "Amount with at most 2 decimals expected";
                }
                out.put(f.key, v);
                return null;
            }
            case DECIMAL: {
                BigDecimal v = parseDecimal(t, f.scale);
                if (v == null) {
                    return "Number with at most " + f.scale + " decimals expected";
                }
                out.put(f.key, v);
                return null;
            }
            case DATE:
                if (Dates.parse(t) == null) {
                    return "Date as yyyy-MM-dd expected";
                }
                out.put(f.key, t);
                return null;
            case INTEGER: {
                Long v = parseLong(t);
                if (v == null) {
                    return "Whole number expected";
                }
                if (v.longValue() < f.min || v.longValue() > f.max) {
                    return "Must be between " + f.min + " and " + f.max;
                }
                out.put(f.key, v);
                return null;
            }
            default:
                out.put(f.key, t);
                return null;
        }
    }

    /** Decimal text with at most {@code scale} fraction digits, or null. */
    static BigDecimal parseDecimal(String text, int scale) {
        try {
            BigDecimal v = new BigDecimal(text.trim());
            if (v.stripTrailingZeros().scale() > scale) {
                return null;
            }
            return v;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static Long parseLong(String text) {
        try {
            return Long.valueOf(text.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
