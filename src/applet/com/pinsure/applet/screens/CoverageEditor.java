package com.pinsure.applet.screens;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.table.DefaultTableModel;

import com.pinsure.applet.Choice;
import com.pinsure.applet.Form;
import com.pinsure.applet.Lookups;
import com.pinsure.applet.Ui;
import com.pinsure.common.Money;

/**
 * Edits the {@code coverages[{coverageCode,limitAmt}]} list of a quote. Coverage codes come from lookup/coverages;
 * limits are parsed with Money.parse and sent as JSON strings. The server checks the limits against the rate table.
 * Used as a {@link Form.Value} so the list is collected with the other quote fields.
 */
final class CoverageEditor extends JPanel implements Form.Value {
    private static final long serialVersionUID = 1L;

    private final DefaultTableModel model = new DefaultTableModel(new Object[] {"Coverage", "Limit"}, 0) {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable table = new JTable(model);
    private final JComboBox code = new JComboBox();
    private final JTextField limit = new JTextField(10);

    CoverageEditor(Lookups lookups) {
        super(new BorderLayout(4, 4));
        lookups.coverages(code, false);
        JButton add = Ui.button("Add / replace", 'd', new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                addLine();
            }
        });
        JButton remove = Ui.button("Remove", 'v', new java.awt.event.ActionListener() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                int r = table.getSelectedRow();
                if (r >= 0) {
                    model.removeRow(r);
                }
            }
        });
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        bar.add(code);
        bar.add(limit);
        bar.add(add);
        bar.add(remove);
        add(bar, BorderLayout.NORTH);
        JPanel holder = new JPanel(new BorderLayout());
        holder.add(Ui.scroll(table), BorderLayout.CENTER);
        holder.setPreferredSize(new java.awt.Dimension(420, 110));
        add(holder, BorderLayout.CENTER);
    }

    private void addLine() {
        Object sel = code.getSelectedItem();
        BigDecimal amt = Money.parse(limit.getText());
        if (!(sel instanceof Choice) || amt == null) {
            limit.setToolTipText("Limit with at most 2 decimals");
            limit.selectAll();
            limit.requestFocusInWindow();
            return;
        }
        String c = ((Choice) sel).value();
        for (int i = 0; i < model.getRowCount(); i++) {
            if (c.equals(model.getValueAt(i, 0))) {
                model.setValueAt(Money.format(amt), i, 1);
                limit.setText("");
                return;
            }
        }
        model.addRow(new Object[] {c, Money.format(amt)});
        limit.setText("");
    }

    /** Prefills from coverage rows of policy/get (coverageCode, limitAmt). */
    void setFrom(List<Map<String, Object>> rows) {
        model.setRowCount(0);
        for (Map<String, Object> r : rows) {
            model.addRow(new Object[] {Ui.text(r.get("coverageCode")), Ui.text(r.get("limitAmt"))});
        }
    }

    boolean isEmpty() {
        return model.getRowCount() == 0;
    }

    /** The coverages as the API expects them. */
    public List<Map<String, Object>> value() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < model.getRowCount(); i++) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("coverageCode", String.valueOf(model.getValueAt(i, 0)));
            m.put("limitAmt", Money.parse(String.valueOf(model.getValueAt(i, 1))));
            out.add(m);
        }
        return out;
    }

    public String problem() {
        return isEmpty() ? "Add at least one coverage." : null;
    }
}
