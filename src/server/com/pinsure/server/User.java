package com.pinsure.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** The signed-in principal for one request: identity, roles and the permissions those roles grant. */
public final class User {
    private final int userId;
    private final String username;
    private final String displayName;
    private final String email;
    private final String status;
    private final boolean mustChangePassword;
    private final List<String> roles;
    private final Set<String> permissions;
    private final boolean system;

    public User(int userId, String username, String displayName, String email, String status,
            boolean mustChangePassword, List<String> roles, Set<String> permissions) {
        this(userId, username, displayName, email, status, mustChangePassword, roles, permissions, false);
    }

    private User(int userId, String username, String displayName, String email, String status,
            boolean mustChangePassword, List<String> roles, Set<String> permissions, boolean system) {
        this.userId = userId;
        this.username = username;
        this.displayName = displayName;
        this.email = email;
        this.status = status;
        this.mustChangePassword = mustChangePassword;
        this.roles = Collections.unmodifiableList(new ArrayList<String>(roles));
        this.permissions = Collections.unmodifiableSet(new TreeSet<String>(permissions));
        this.system = system;
    }

    /** The principal used by batch jobs. It holds every permission and is never created by a login. */
    public static User system(String username) {
        List<String> r = new ArrayList<String>();
        r.add("SYSTEM");
        return new User(0, username, "System job", null, "ACTIVE", false, r, new TreeSet<String>(), true);
    }

    /** The principal for requests that need no session (login). It holds no permission. */
    public static User anonymous() {
        return new User(0, "(anonymous)", "Anonymous", null, "ACTIVE", false, new ArrayList<String>(),
                new TreeSet<String>(), false);
    }

    public int userId() {
        return userId;
    }

    public String username() {
        return username;
    }

    public String displayName() {
        return displayName;
    }

    public String email() {
        return email;
    }

    public String status() {
        return status;
    }

    public boolean mustChangePassword() {
        return mustChangePassword;
    }

    public List<String> roles() {
        return roles;
    }

    public Set<String> permissions() {
        return permissions;
    }

    public boolean isSystem() {
        return system;
    }

    public boolean has(String permission) {
        return system || permissions.contains(permission);
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    /** The shape returned by auth/login and auth/me. */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("userId", Integer.valueOf(userId));
        m.put("username", username);
        m.put("displayName", displayName);
        m.put("email", email);
        m.put("roles", new ArrayList<String>(roles));
        m.put("permissions", new ArrayList<String>(permissions));
        m.put("mustChangePassword", Boolean.valueOf(mustChangePassword));
        return m;
    }
}
