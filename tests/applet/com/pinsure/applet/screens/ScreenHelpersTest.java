package com.pinsure.applet.screens;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/** Conversion helpers of screens that need no window. */
public class ScreenHelpersTest {

    @Test
    public void reportFiltersMayBeNamesOrObjects() {
        List<Object> filters = new ArrayList<Object>();
        filters.add("fromDate");
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", "agentId");
        m.put("label", "Agent");
        filters.add(m);
        filters.add(null);
        filters.add(new LinkedHashMap<String, Object>());
        assertEquals(Arrays.asList("fromDate", "agentId"), ReportScreen.filterNames(filters));
        assertTrue(ReportScreen.filterNames(null).isEmpty());
        assertTrue(ReportScreen.filterNames("fromDate").isEmpty());
    }

    @Test
    public void userRolesMayBeCodesOrRoleRows() {
        List<Object> roles = new ArrayList<Object>();
        roles.add("ADJUSTER");
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("roleCode", "UNDERWRITER");
        roles.add(m);
        roles.add(null);
        assertEquals(Arrays.asList("ADJUSTER", "UNDERWRITER"), AdminScreen.codesOf(roles));
        assertTrue(AdminScreen.codesOf(null).isEmpty());
        assertTrue(AdminScreen.codesOf("ADJUSTER").isEmpty());
    }

    @Test
    public void codeChooserNeedsASelectionAndReturnsCodesInOrder() {
        CodeChooser c = new CodeChooser(new String[] {"A", "B", "C"}, "Choose one.");
        assertEquals("Choose one.", c.problem());
        c.select(Arrays.asList("C", "A", "Z"));
        assertNull(c.problem());
        assertEquals(Arrays.asList("A", "C"), c.value());
        c.select(null);
        assertEquals("Choose one.", c.problem());
    }
}
