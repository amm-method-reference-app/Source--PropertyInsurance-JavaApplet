package com.pinsure.applet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/** Session state and permission checks (menu visibility). */
public class SessionTest {

    private static Map<String, Object> user(boolean mustChange, String... permissions) {
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        u.put("username", "adj1");
        u.put("displayName", "Adjuster One");
        List<Object> roles = new ArrayList<Object>();
        roles.add("ADJUSTER");
        u.put("roles", roles);
        List<Object> perms = new ArrayList<Object>();
        for (int i = 0; i < permissions.length; i++) {
            perms.add(permissions[i]);
        }
        u.put("permissions", perms);
        u.put("mustChangePassword", Boolean.valueOf(mustChange));
        return u;
    }

    @Test
    public void newSessionIsNotSignedIn() {
        Session s = new Session();
        assertFalse(s.isSignedIn());
        assertNull(s.token());
        assertFalse(s.hasPermission("CLAIM_VIEW"));
        assertFalse(s.hasAnyPermission("CLAIM_VIEW", "CLAIM_EDIT"));
        assertFalse(s.mustChangePassword());
        assertEquals(0L, s.idleMinutesElapsed(System.currentTimeMillis()));
        assertTrue(s.permissions().isEmpty());
    }

    @Test
    public void startKeepsTokenUserAndPermissions() {
        Session s = new Session();
        s.start("tok-1", 15, user(false, "CLAIM_VIEW", "CLAIM_EDIT"), 1000L);
        assertTrue(s.isSignedIn());
        assertEquals("tok-1", s.token());
        assertEquals("adj1", s.username());
        assertEquals("Adjuster One", s.displayName());
        assertEquals(15, s.idleMinutes());
        assertTrue(s.hasRole("ADJUSTER"));
        assertFalse(s.hasRole("ADMIN"));
        assertTrue(s.hasPermission("CLAIM_VIEW"));
        assertTrue(s.hasPermission("CLAIM_EDIT"));
        assertFalse(s.hasPermission("CLAIM_APPROVE"));
        assertFalse(s.hasPermission(null));
        assertEquals(2, s.permissions().size());
    }

    @Test
    public void anyPermissionNeedsOnlyOneMatch() {
        Session s = new Session();
        s.start("t", 20, user(false, "AUDIT_VIEW"), 1L);
        assertTrue(s.hasAnyPermission("ADMIN_USERS", "AUDIT_VIEW"));
        assertFalse(s.hasAnyPermission("ADMIN_USERS", "ADMIN_CONFIG"));
        assertFalse(s.hasAnyPermission());
        assertFalse(s.hasAnyPermission((String[]) null));
    }

    @Test
    public void mustChangePasswordFollowsTheUserFlag() {
        Session s = new Session();
        s.start("t", 20, user(true, "DASHBOARD"), 1L);
        assertTrue(s.mustChangePassword());
        s.updateUser(user(false, "DASHBOARD"), 20, 2L);
        assertFalse(s.mustChangePassword());
    }

    @Test
    public void updateUserReplacesPermissions() {
        Session s = new Session();
        s.start("t", 20, user(false, "CLAIM_VIEW"), 1L);
        s.updateUser(user(false, "POLICY_VIEW"), 30, 2L);
        assertFalse(s.hasPermission("CLAIM_VIEW"));
        assertTrue(s.hasPermission("POLICY_VIEW"));
        assertEquals(30, s.idleMinutes());
        assertEquals("t", s.token());
    }

    @Test
    public void clearForgetsEverything() {
        Session s = new Session();
        s.start("secret-token", 20, user(true, "CLAIM_VIEW"), 5L);
        s.clear();
        assertFalse(s.isSignedIn());
        assertNull(s.token());
        assertFalse(s.hasPermission("CLAIM_VIEW"));
        assertFalse(s.mustChangePassword());
        assertFalse(s.hasRole("ADJUSTER"));
        assertEquals("", s.username());
        assertEquals("", s.displayName());
        assertTrue(s.permissions().isEmpty());
    }

    @Test
    public void permissionsViewCannotChangeTheSession() {
        Session s = new Session();
        s.start("t", 20, user(false, "CLAIM_VIEW"), 1L);
        try {
            s.permissions().add("ADMIN_USERS");
        } catch (UnsupportedOperationException expected) {
            // expected: the returned set is read-only
        }
        assertFalse(s.hasPermission("ADMIN_USERS"));
    }

    @Test
    public void idleMinutesCountFromTheLastContact() {
        Session s = new Session();
        s.start("t", 20, user(false), 60000L);
        assertEquals(0L, s.idleMinutesElapsed(60000L + 59999L));
        assertEquals(3L, s.idleMinutesElapsed(60000L + 3L * 60000L + 10L));
        s.touch(10L * 60000L);
        assertEquals(1L, s.idleMinutesElapsed(11L * 60000L));
        assertEquals(0L, s.idleMinutesElapsed(0L));
    }

    @Test
    public void missingIdleMinutesFallBackToTheDefault() {
        Session s = new Session();
        s.start("t", 0, user(false), 1L);
        assertEquals(20, s.idleMinutes());
    }

    @Test
    public void nullUserLeavesNoPermissions() {
        Session s = new Session();
        s.start("t", 20, null, 1L);
        assertTrue(s.isSignedIn());
        assertFalse(s.hasPermission("CLAIM_VIEW"));
        assertEquals("", s.username());
    }

    @Test
    public void stringSetIgnoresNonLists() {
        assertTrue(Session.stringSet("not a list").isEmpty());
        assertTrue(Session.stringSet(null).isEmpty());
        List<Object> mixed = new ArrayList<Object>();
        mixed.add("A");
        mixed.add(null);
        mixed.add(Long.valueOf(7));
        assertEquals(2, Session.stringSet(mixed).size());
        assertTrue(Session.stringSet(mixed).contains("7"));
    }
}
