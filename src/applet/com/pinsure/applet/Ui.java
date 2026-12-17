package com.pinsure.applet;

import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.AbstractAction;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;

/** Factories and dialogs shared by the screens. Everything here runs on the Event Dispatch Thread. */
public final class Ui {
    private Ui() {
    }

    public static JButton button(String text, char mnemonic, ActionListener listener) {
        JButton b = new JButton(text);
        if (mnemonic != 0) {
            b.setMnemonic(mnemonic);
        }
        if (listener != null) {
            b.addActionListener(listener);
        }
        return b;
    }

    public static JPanel toolbar(JComponent... items) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        for (int i = 0; i < items.length; i++) {
            p.add(items[i]);
        }
        return p;
    }

    /** Single-selection table with the given model; the screens read the selected row through the model. */
    public static JTable table(RowTableModel model) {
        JTable t = new JTable(model);
        t.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        t.setFillsViewportHeight(true);
        t.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        return t;
    }

    public static JScrollPane scroll(Component c) {
        return new JScrollPane(c);
    }

    public static JLabel note(String text) {
        return new JLabel(text == null ? " " : text);
    }

    /** Enter inside the area clicks the button, when the button is enabled. */
    public static void defaultButton(JComponent area, final JButton button) {
        area.registerKeyboardAction(new AbstractAction() {
            private static final long serialVersionUID = 1L;

            public void actionPerformed(ActionEvent e) {
                if (button.isEnabled()) {
                    button.doClick();
                }
            }
        }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT);
    }

    public static void info(Component parent, String title, String message) {
        JOptionPane.showMessageDialog(parent, message, title, JOptionPane.INFORMATION_MESSAGE);
    }

    public static void error(Component parent, String message) {
        JOptionPane.showMessageDialog(parent, message, "Pinsure", JOptionPane.ERROR_MESSAGE);
    }

    /** Asks a yes/no question and returns true only on Yes. */
    public static boolean confirm(Component parent, String message) {
        return JOptionPane.showConfirmDialog(parent, message, "Please confirm", JOptionPane.YES_NO_OPTION,
                JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION;
    }

    public static Map<String, Object> body() {
        return new LinkedHashMap<String, Object>();
    }

    /** The {@code rows} list of a list response; never null. */
    public static List<Map<String, Object>> rows(Map<String, Object> data) {
        return list(data, "rows");
    }

    /** The strings of the {@code data[key]} list (for example {@code allowedTransitions[]}); never null. */
    public static List<String> strings(Map<String, Object> data, String key) {
        List<String> out = new ArrayList<String>();
        Object r = data == null ? null : data.get(key);
        if (r instanceof List) {
            for (Object o : (List<?>) r) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        }
        return out;
    }

    /** The maps of the {@code data[key]} list (for example {@code reserves[]} of claim/get); never null. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> list(Map<String, Object> data, String key) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        Object r = data == null ? null : data.get(key);
        if (r instanceof List) {
            for (Object o : (List<Object>) r) {
                if (o instanceof Map) {
                    out.add((Map<String, Object>) o);
                }
            }
        }
        return out;
    }

    /** The {@code data[key]} object when it is a map, otherwise an empty map. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Map<String, Object> data, String key) {
        Object o = data == null ? null : data.get(key);
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<String, Object>();
    }

    /** Text of a value from the server (null becomes an empty string). */
    public static String text(Object o) {
        return RowTableModel.cell(o);
    }

    /** Result line for a list response: the count and, when the server truncated it, a hint to narrow the search. */
    public static String resultLine(Map<String, Object> data) {
        return resultLine(data, rows(data).size());
    }

    /** As {@link #resultLine(Map)} for a response whose rows are not under {@code rows}; {@code shown} is their number. */
    public static String resultLine(Map<String, Object> data, int shown) {
        int count = shown;
        Object c = data == null ? null : data.get("count");
        if (c != null) {
            try {
                count = Integer.parseInt(String.valueOf(c));
            } catch (NumberFormatException ex) {
                count = shown;
            }
        }
        if (count == 0) {
            return "No matches for these criteria.";
        }
        boolean truncated = Boolean.TRUE.equals(data.get("truncated"));
        String line = count + (count == 1 ? " row." : " rows.");
        if (truncated) {
            line = line + " The list is truncated: narrow the search to see every match.";
        }
        return line;
    }

    /**
     * Replaces the items of a combo box. A value set before the lookup arrived (Form.set) is selected now; otherwise
     * the first entry is selected.
     */
    public static void fill(JComboBox box, List<Choice> choices, boolean blank) {
        box.removeAllItems();
        if (blank) {
            box.addItem(new Choice("", ""));
        }
        for (Choice c : choices) {
            box.addItem(c);
        }
        Object pending = box.getClientProperty(Form.PENDING_SELECTION);
        if (pending == null || !Form.selectNow(box, String.valueOf(pending))) {
            if (box.getItemCount() > 0) {
                box.setSelectedIndex(0);
            }
        }
    }

    /** Choices whose label equals the value. */
    public static List<Choice> choicesOf(List<String> values) {
        List<Choice> out = new ArrayList<Choice>();
        for (String v : values) {
            out.add(new Choice(v, v));
        }
        return out;
    }

    /** Choices for a combo box from rows that carry a value key and a label key. */
    public static List<Choice> choices(List<Map<String, Object>> rows, String valueKey, String labelKey) {
        List<Choice> out = new ArrayList<Choice>();
        for (Map<String, Object> r : rows) {
            out.add(new Choice(text(r.get(valueKey)), text(r.get(labelKey))));
        }
        return out;
    }
}
