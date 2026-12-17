package com.pinsure.applet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JTextField;

import org.junit.Test;

/** Form collection: values are sent with the API's field names and types. Only plain Swing components are built. */
public class FormTest {

    @Test
    public void collectsTypedValuesUnderTheirApiNames() {
        Form f = new Form();
        JTextField name = f.text("lastName", "Last name", true);
        JTextField amount = f.money("lossEstimate", "Loss estimate", true);
        JTextField date = f.date("lossDate", "Loss date", true);
        JTextField term = f.integer("termMonths", "Term", false, 1, 24);
        JTextField rate = f.decimal("ratePct", "Rate", false, 4);
        JCheckBox approve = f.check("approve", "Approve");
        JCheckBox police = f.flag("policeReportFlag", "Police report");
        name.setText("  Rivera ");
        amount.setText("1250.5");
        date.setText("2024-02-29");
        term.setText("12");
        rate.setText("7.5");
        approve.setSelected(true);
        police.setSelected(true);

        Map<String, Object> out = f.collect();
        assertNotNull(out);
        assertEquals("Rivera", out.get("lastName"));
        assertEquals(new BigDecimal("1250.50"), out.get("lossEstimate"));
        assertEquals("2024-02-29", out.get("lossDate"));
        assertEquals(Long.valueOf(12), out.get("termMonths"));
        assertEquals(new BigDecimal("7.5"), out.get("ratePct"));
        assertEquals(Boolean.TRUE, out.get("approve"));
        assertEquals(Long.valueOf(1), out.get("policeReportFlag"));
    }

    @Test
    public void blankOptionalFieldsAreLeftOut() {
        Form f = new Form();
        f.text("lastName", "Last name", true).setText("Lee");
        f.text("email", "Email", false);
        f.money("deposit", "Deposit", false);
        Map<String, Object> out = f.collect();
        assertNotNull(out);
        assertEquals(1, out.size());
        assertFalse(out.containsKey("email"));
    }

    @Test
    public void requiredAndMalformedFieldsStopTheSend() {
        Form f = new Form();
        f.text("lastName", "Last name", true);
        f.money("lossEstimate", "Loss estimate", false).setText("12.345");
        f.date("lossDate", "Loss date", false).setText("2023-02-30");
        f.integer("termMonths", "Term", false, 1, 24).setText("36");
        assertNull(f.collect());
    }

    @Test
    public void integerRangeIsChecked() {
        Form f = new Form();
        JTextField n = f.integer("credit", "Credit", true, 300, 850);
        n.setText("299");
        assertNull(f.collect());
        n.setText("850");
        assertEquals(Long.valueOf(850), f.collect().get("credit"));
        n.setText("12a");
        assertNull(f.collect());
    }

    @Test
    public void decimalScaleIsChecked() {
        Form f = new Form();
        JTextField r = f.decimal("ratePct", "Rate", true, 2);
        r.setText("1.234");
        assertNull(f.collect());
        r.setText("1.230");
        assertNotNull(f.collect());
    }

    @Test
    public void comboSendsTheChoiceValueAndRequiredComboNeedsOne() {
        Form f = new Form();
        JComboBox lossType = f.combo("lossType", "Loss type", true, "FIRE", "THEFT");
        lossType.setSelectedIndex(1);
        assertEquals("THEFT", f.collect().get("lossType"));

        Form g = new Form();
        g.combo("status", "Status", false, "OPEN", "CLOSED");
        Map<String, Object> out = g.collect();
        assertNotNull(out);
        assertFalse("blank choice is not sent", out.containsKey("status"));

        Form h = new Form();
        JComboBox empty = new JComboBox();
        empty.addItem(new Choice("", ""));
        h.combo("agentId", "Agent", true, empty);
        assertNull(h.collect());
    }

    @Test
    public void setAndFillFromPrefillFields() {
        Form f = new Form();
        JTextField first = f.text("firstName", "First", false);
        JComboBox state = f.combo("state", "State", false, "CA", "NY");
        JCheckBox active = f.flag("activeFlag", "Active");
        f.fillFrom(row("firstName", "Ana", "state", "NY", "activeFlag", Long.valueOf(1), "unknown", "x"));
        assertEquals("Ana", first.getText());
        assertEquals("NY", ((Choice) state.getSelectedItem()).value());
        assertTrue(active.isSelected());
        f.set("activeFlag", Long.valueOf(0));
        assertFalse(active.isSelected());
        f.set("noSuchField", "ignored");
    }

    @Test
    public void numericComboSelectionMatchesEqualNumbers() {
        JComboBox box = new JComboBox();
        box.addItem(new Choice("250", "250"));
        box.addItem(new Choice("500", "500"));
        Form.select(box, "500.00");
        assertEquals("500", ((Choice) box.getSelectedItem()).value());
    }

    @Test
    public void selectionSetBeforeTheLookupArrivesIsAppliedOnFill() {
        JComboBox box = new JComboBox();
        Form.select(box, "PL-M");
        assertEquals(0, box.getItemCount());
        Ui.fill(box, Ui.choicesOf(Arrays.asList("PL-A", "PL-M")), false);
        assertEquals("PL-M", ((Choice) box.getSelectedItem()).value());
        Ui.fill(box, Ui.choicesOf(Arrays.asList("PL-A", "PL-M")), true);
        assertEquals("a blank entry comes first and is selected", "", ((Choice) box.getSelectedItem()).value());
        assertEquals(3, box.getItemCount());
    }

    @Test
    public void lockedFieldIsDisabledButStillCollected() {
        Form f = new Form();
        JTextField id = f.text("customerId", "Customer id", true);
        id.setText("12");
        f.lock("customerId");
        assertFalse(id.isEnabled());
        assertEquals("12", f.collect().get("customerId"));
    }

    @Test
    public void serverFieldErrorsAreShownAndUnknownNamesReturned() {
        Form f = new Form();
        f.text("lastName", "Last name", true);
        Map<String, String> fields = new LinkedHashMap<String, String>();
        fields.put("lastName", "Too long");
        fields.put("other", "Odd");
        assertEquals("other: Odd", f.showFieldErrors(fields));
    }

    @Test
    public void valueComponentsContributeAndCanBlockTheSend() {
        Form f = new Form();
        f.text("name", "Name", true).setText("x");
        final boolean[] bad = {true};
        f.component("roles", "Roles", new javax.swing.JPanel(), new Form.Value() {
            public Object value() {
                return Arrays.asList("ADMIN");
            }

            public String problem() {
                return bad[0] ? "Choose at least one role." : null;
            }
        });
        assertNull(f.collect());
        bad[0] = false;
        Map<String, Object> out = f.collect();
        assertEquals(Arrays.asList("ADMIN"), out.get("roles"));
        assertEquals("x", out.get("name"));
    }

    @Test
    public void passwordIsNotTrimmedAndResetWipesFields() {
        Form f = new Form();
        javax.swing.JPasswordField pw = f.password("newPassword", "New password", true);
        pw.setText(" a b ");
        assertEquals(" a b ", f.collect().get("newPassword"));
        f.reset();
        assertEquals(0, pw.getPassword().length);
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
