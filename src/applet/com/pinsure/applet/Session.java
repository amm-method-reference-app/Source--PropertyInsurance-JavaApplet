package com.pinsure.applet;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-memory session state: the token, the signed-in user and the idle timer. Nothing here is written to disk,
 * logged or shown. Permission checks here only control menu visibility; the server enforces every permission.
 */
public final class Session {
    private static final int DEFAULT_IDLE_MINUTES = 20;

    private String token;
    private String username = "";
    private String displayName = "";
    private boolean mustChangePassword;
    private final Set<String> roles = new HashSet<String>();
    private final Set<String> permissions = new HashSet<String>();
    private int idleMinutes = DEFAULT_IDLE_MINUTES;
    private long lastContact;

    /** Starts a session from the auth/login response. */
    public synchronized void start(String newToken, int idle, Map<String, Object> user, long now) {
        token = newToken;
        idleMinutes = idle > 0 ? idle : DEFAULT_IDLE_MINUTES;
        lastContact = now;
        applyUser(user);
    }

    /** Refreshes the user from an auth/me response (permissions may have changed). */
    public synchronized void updateUser(Map<String, Object> user, int idle, long now) {
        if (idle > 0) {
            idleMinutes = idle;
        }
        lastContact = now;
        applyUser(user);
    }

    /** Forgets everything. Used on sign-out, on session expiry and when the applet stops. */
    public synchronized void clear() {
        token = null;
        username = "";
        displayName = "";
        mustChangePassword = false;
        roles.clear();
        permissions.clear();
        lastContact = 0L;
    }

    public synchronized String token() {
        return token;
    }

    public synchronized boolean isSignedIn() {
        return token != null;
    }

    public synchronized boolean hasPermission(String code) {
        return token != null && code != null && permissions.contains(code);
    }

    public synchronized boolean hasAnyPermission(String... codes) {
        if (codes == null) {
            return false;
        }
        for (int i = 0; i < codes.length; i++) {
            if (hasPermission(codes[i])) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean hasRole(String role) {
        return token != null && role != null && roles.contains(role);
    }

    public synchronized boolean mustChangePassword() {
        return token != null && mustChangePassword;
    }

    public synchronized String username() {
        return username;
    }

    public synchronized String displayName() {
        return displayName;
    }

    public synchronized Set<String> permissions() {
        return Collections.unmodifiableSet(new HashSet<String>(permissions));
    }

    public synchronized int idleMinutes() {
        return idleMinutes;
    }

    /** Records a successful server response, which also resets the server side idle timer. */
    public synchronized void touch(long now) {
        lastContact = now;
    }

    /** Whole minutes since the last successful server response. */
    public synchronized long idleMinutesElapsed(long now) {
        if (token == null || lastContact == 0L) {
            return 0L;
        }
        return Math.max(0L, (now - lastContact) / 60000L);
    }

    private void applyUser(Map<String, Object> user) {
        roles.clear();
        permissions.clear();
        if (user == null) {
            username = "";
            displayName = "";
            mustChangePassword = false;
            return;
        }
        username = textOf(user.get("username"));
        displayName = textOf(user.get("displayName"));
        mustChangePassword = Boolean.TRUE.equals(user.get("mustChangePassword"));
        roles.addAll(stringSet(user.get("roles")));
        permissions.addAll(stringSet(user.get("permissions")));
    }

    /** Converts a JSON array of strings to a set; anything else gives an empty set. */
    static Set<String> stringSet(Object list) {
        Set<String> out = new HashSet<String>();
        if (list instanceof List) {
            for (Object o : (List<?>) list) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        }
        return out;
    }

    private static String textOf(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
