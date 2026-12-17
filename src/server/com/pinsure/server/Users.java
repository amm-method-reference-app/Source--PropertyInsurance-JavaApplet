package com.pinsure.server;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Loads and creates application users. Roles and permissions are read from the database on every request. */
public final class Users {
    private Users() {
    }

    public static User load(Connection c, String username) throws SQLException {
        Map<String, Object> row = Sql.one(c, "SELECT USER_ID, USERNAME, DISPLAY_NAME, EMAIL, STATUS_CODE, "
                + "MUST_CHANGE_PASSWORD FROM APP_USER WHERE USERNAME = ?", username);
        return row == null ? null : build(c, row);
    }

    public static User loadById(Connection c, int userId) throws SQLException {
        Map<String, Object> row = Sql.one(c, "SELECT USER_ID, USERNAME, DISPLAY_NAME, EMAIL, STATUS_CODE, "
                + "MUST_CHANGE_PASSWORD FROM APP_USER WHERE USER_ID = ?", Integer.valueOf(userId));
        return row == null ? null : build(c, row);
    }

    private static User build(Connection c, Map<String, Object> row) throws SQLException {
        int id = ((Number) row.get("userId")).intValue();
        List<String> roles = new ArrayList<String>();
        for (Map<String, Object> r : Sql.list(c, "SELECT ROLE_CODE FROM USER_ROLE WHERE USER_ID = ? ORDER BY ROLE_CODE",
                Integer.valueOf(id))) {
            roles.add((String) r.get("roleCode"));
        }
        TreeSet<String> perms = new TreeSet<String>();
        for (Map<String, Object> r : Sql.list(c, "SELECT DISTINCT RP.PERM_CODE FROM USER_ROLE UR JOIN ROLE_PERMISSION RP "
                + "ON RP.ROLE_CODE = UR.ROLE_CODE WHERE UR.USER_ID = ?", Integer.valueOf(id))) {
            perms.add((String) r.get("permCode"));
        }
        return new User(id, (String) row.get("username"), (String) row.get("displayName"),
                (String) row.get("email"), (String) row.get("statusCode"),
                ((Number) row.get("mustChangePassword")).intValue() == 1, roles, perms);
    }

    /** Inserts a user with a freshly salted PBKDF2 hash and the given roles. Returns the new user id. */
    public static int create(Connection c, Timestamp now, String username, String displayName, String email,
            List<String> roles, String password, int iterations, boolean mustChange) throws SQLException {
        String salt = Passwords.newSalt();
        String hash = Passwords.hash(password, salt, iterations);
        int id = Sql.insert(c, "INSERT INTO APP_USER (USERNAME, DISPLAY_NAME, EMAIL, PASSWORD_HASH, PASSWORD_SALT, "
                + "HASH_ITERATIONS, STATUS_CODE, FAILED_ATTEMPTS, MUST_CHANGE_PASSWORD, CREATED_AT, UPDATED_AT) "
                + "VALUES (?,?,?,?,?,?,'ACTIVE',0,?,?,?)", username, displayName, email, hash, salt,
                Integer.valueOf(iterations), Integer.valueOf(mustChange ? 1 : 0), now, now);
        for (int i = 0; i < roles.size(); i++) {
            Sql.update(c, "INSERT INTO USER_ROLE (USER_ID, ROLE_CODE) VALUES (?,?)", Integer.valueOf(id), roles.get(i));
        }
        return id;
    }

    /** Replaces the password with a new salt and hash, clears lockout counters. */
    public static void setPassword(Connection c, Timestamp now, int userId, String password, int iterations,
            boolean mustChange) throws SQLException {
        String salt = Passwords.newSalt();
        String hash = Passwords.hash(password, salt, iterations);
        Sql.update(c, "UPDATE APP_USER SET PASSWORD_HASH = ?, PASSWORD_SALT = ?, HASH_ITERATIONS = ?, "
                + "FAILED_ATTEMPTS = 0, LOCKED_UNTIL = NULL, MUST_CHANGE_PASSWORD = ?, UPDATED_AT = ? WHERE USER_ID = ?",
                hash, salt, Integer.valueOf(iterations), Integer.valueOf(mustChange ? 1 : 0), now, Integer.valueOf(userId));
    }
}
