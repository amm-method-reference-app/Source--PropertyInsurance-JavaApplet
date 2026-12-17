package com.pinsure.applet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.event.TableModelEvent;
import javax.swing.event.TableModelListener;

import org.junit.Test;

import com.pinsure.common.Json;

/** Conversion of server rows (lowerCamelCase maps) to table cells. */
public class RowTableModelTest {

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static RowTableModel model() {
        return new RowTableModel(new String[] {"Claim", "Status", "Paid"},
                new String[] {"claimNo", "status|statusCode", "totalPaid"});
    }

    @Test
    public void columnsComeFromTheHeaders() {
        RowTableModel m = model();
        assertEquals(3, m.getColumnCount());
        assertEquals("Claim", m.getColumnName(0));
        assertEquals("Paid", m.getColumnName(2));
        assertEquals(0, m.getRowCount());
    }

    @Test
    public void valuesAreShownByTheirStringForm() {
        RowTableModel m = model();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        rows.add(row("claimNo", "CLM-1", "status", "OPEN", "totalPaid", new BigDecimal("1250.50")));
        rows.add(row("claimNo", Long.valueOf(42), "status", "CLOSED", "totalPaid", "0.00"));
        m.setRows(rows);
        assertEquals(2, m.getRowCount());
        assertEquals("CLM-1", m.getValueAt(0, 0));
        assertEquals("1250.50", m.getValueAt(0, 2));
        assertEquals("42", m.getValueAt(1, 0));
        assertEquals("0.00", m.getValueAt(1, 2));
    }

    @Test
    public void nullAndMissingValuesAreEmptyCells() {
        RowTableModel m = model();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        rows.add(row("claimNo", null, "status", "OPEN"));
        m.setRows(rows);
        assertEquals("", m.getValueAt(0, 0));
        assertEquals("", m.getValueAt(0, 2));
        assertEquals("", RowTableModel.cell(null));
    }

    @Test
    public void alternativeKeysUseTheFirstPresentValue() {
        RowTableModel m = model();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        rows.add(row("claimNo", "A", "statusCode", "SETTLED"));
        rows.add(row("claimNo", "B", "status", "OPEN", "statusCode", "IGNORED"));
        rows.add(row("claimNo", "C"));
        m.setRows(rows);
        assertEquals("SETTLED", m.getValueAt(0, 1));
        assertEquals("OPEN", m.getValueAt(1, 1));
        assertEquals("", m.getValueAt(2, 1));
    }

    @Test
    public void rowAtReturnsTheServerMapOrNull() {
        RowTableModel m = model();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        Map<String, Object> first = row("claimId", Long.valueOf(7), "claimNo", "CLM-7");
        rows.add(first);
        m.setRows(rows);
        assertSame(first, m.rowAt(0));
        assertNull(m.rowAt(1));
        assertNull(m.rowAt(-1));
    }

    @Test
    public void setRowsCopiesTheCallersList() {
        RowTableModel m = model();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        rows.add(row("claimNo", "A"));
        m.setRows(rows);
        rows.clear();
        assertEquals(1, m.getRowCount());
        m.setRows(null);
        assertEquals(0, m.getRowCount());
    }

    @Test
    public void setRowsTellsTheTable() {
        RowTableModel m = model();
        final int[] events = new int[1];
        m.addTableModelListener(new TableModelListener() {
            public void tableChanged(TableModelEvent e) {
                events[0]++;
            }
        });
        m.setRows(new ArrayList<Map<String, Object>>());
        assertEquals(1, events[0]);
    }

    @Test
    public void rowsViewIsReadOnly() {
        RowTableModel m = model();
        try {
            m.rows().add(row("claimNo", "X"));
            fail("rows() must not allow changes");
        } catch (UnsupportedOperationException expected) {
            assertTrue(m.rows().isEmpty());
        }
    }

    @Test
    public void headerAndKeyCountsMustMatch() {
        try {
            new RowTableModel(new String[] {"A", "B"}, new String[] {"a"});
            fail("mismatch must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
        try {
            new RowTableModel(null, new String[0]);
            fail("null headers must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
    }

    @Test
    public void rowsParsedFromAnEnvelopeConvertToCells() {
        Map<String, Object> data = ApiClient.parseEnvelope(200,
                "{\"ok\":true,\"data\":{\"rows\":[{\"claimNo\":\"CLM-9\",\"status\":\"OPEN\","
                + "\"totalPaid\":\"12.30\",\"lossDate\":\"2024-03-01\"},{\"claimNo\":\"CLM-10\",\"status\":null,"
                + "\"totalPaid\":5}],\"count\":2,\"truncated\":false,\"limit\":200}}");
        RowTableModel m = model();
        m.setRows(Ui.rows(data));
        assertEquals(2, m.getRowCount());
        assertEquals("CLM-9", m.getValueAt(0, 0));
        assertEquals("OPEN", m.getValueAt(0, 1));
        assertEquals("12.30", m.getValueAt(0, 2));
        assertEquals("", m.getValueAt(1, 1));
        assertEquals("5", m.getValueAt(1, 2));
        assertEquals("2 rows.", Ui.resultLine(data));
    }

    @Test
    public void jsonRoundTripKeepsMoneyAsText() {
        Map<String, Object> r = row("amount", new BigDecimal("10.50"));
        Map<String, Object> back = Json.parseObject(Json.stringify(r));
        assertEquals("10.50", RowTableModel.cell(back.get("amount")));
    }
}
