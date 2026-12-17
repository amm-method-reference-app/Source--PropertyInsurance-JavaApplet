package com.pinsure.applet;

import static org.junit.Assert.assertEquals;

import java.util.Map;

import org.junit.Test;

/** Conversion of a report/run result (headers[] and rows[][]) to table cells. */
public class GridTableModelTest {

    private static Map<String, Object> data(String json) {
        return ApiClient.parseEnvelope(200, "{\"ok\":true,\"data\":" + json + "}");
    }

    @Test
    public void headersAndRowsBecomeColumnsAndCells() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"Policy\",\"Premium\",\"Status\"],\"rows\":["
                + "[\"P-1\",\"500.00\",\"ACTIVE\"],[\"P-2\",\"750.25\",\"LAPSED\"]],\"rowCount\":2,\"truncated\":false}"));
        assertEquals(3, m.getColumnCount());
        assertEquals(2, m.getRowCount());
        assertEquals("Premium", m.getColumnName(1));
        assertEquals("P-2", m.getValueAt(1, 0));
        assertEquals("500.00", m.getValueAt(0, 1));
        assertEquals("LAPSED", m.getValueAt(1, 2));
    }

    @Test
    public void numbersNullsAndBooleansBecomeText() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"A\",\"B\",\"C\",\"D\"],\"rows\":[[1,null,true,2.50]]}"));
        assertEquals("1", m.getValueAt(0, 0));
        assertEquals("", m.getValueAt(0, 1));
        assertEquals("true", m.getValueAt(0, 2));
        assertEquals("2.50", m.getValueAt(0, 3));
    }

    @Test
    public void shortRowsArePaddedWithEmptyCells() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"A\",\"B\",\"C\"],\"rows\":[[\"x\"],[]]}"));
        assertEquals(2, m.getRowCount());
        assertEquals("x", m.getValueAt(0, 0));
        assertEquals("", m.getValueAt(0, 1));
        assertEquals("", m.getValueAt(0, 2));
        assertEquals("", m.getValueAt(1, 0));
    }

    @Test
    public void rowsThatAreNotListsAreEmptyRows() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"A\"],\"rows\":[\"oops\",[\"ok\"]]}"));
        assertEquals(2, m.getRowCount());
        assertEquals("", m.getValueAt(0, 0));
        assertEquals("ok", m.getValueAt(1, 0));
    }

    @Test
    public void missingOrMalformedDataGivesAnEmptyTable() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{}"));
        assertEquals(0, m.getColumnCount());
        assertEquals(0, m.getRowCount());
        m.setReport(data("{\"headers\":\"nope\",\"rows\":{\"a\":1}}"));
        assertEquals(0, m.getColumnCount());
        assertEquals(0, m.getRowCount());
        m.setReport(null);
        assertEquals(0, m.getColumnCount());
    }

    @Test
    public void columnNameOutOfRangeIsEmpty() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"A\"],\"rows\":[]}"));
        assertEquals("", m.getColumnName(5));
        assertEquals("", m.getColumnName(-1));
    }

    @Test
    public void clearDropsHeadersAndRows() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"A\"],\"rows\":[[\"1\"]]}"));
        m.clear();
        assertEquals(0, m.getColumnCount());
        assertEquals(0, m.getRowCount());
    }

    @Test
    public void newReportReplacesThePreviousOne() {
        GridTableModel m = new GridTableModel();
        m.setReport(data("{\"headers\":[\"A\",\"B\"],\"rows\":[[\"1\",\"2\"]]}"));
        m.setReport(data("{\"headers\":[\"Z\"],\"rows\":[[\"9\"],[\"8\"]]}"));
        assertEquals(1, m.getColumnCount());
        assertEquals(2, m.getRowCount());
        assertEquals("Z", m.getColumnName(0));
        assertEquals("8", m.getValueAt(1, 0));
    }
}
