package com.pinsure.server;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

/** Everything one request (or one batch item) needs: connection, signed-in user, services and helpers. */
public final class Ctx {
    private final Env env;
    private final Connection connection;
    private final User user;
    private final String correlationId;
    private final String token;

    public Ctx(Env env, Connection connection, User user, String correlationId) {
        this(env, connection, user, correlationId, null);
    }

    public Ctx(Env env, Connection connection, User user, String correlationId, String token) {
        this.env = env;
        this.connection = connection;
        this.user = user;
        this.correlationId = correlationId;
        this.token = token;
    }

    /** The session token of this request (null for batch work); only auth/logout and auth/me use it. */
    public String token() {
        return token;
    }

    public Env env() {
        return env;
    }

    public Connection connection() {
        return connection;
    }

    public User user() {
        return user;
    }

    public String username() {
        return user.username();
    }

    public String correlationId() {
        return correlationId;
    }

    public Timestamp now() {
        return env.clock().now();
    }

    public java.sql.Date today() {
        return env.clock().today();
    }

    public String setting(String key, String def) throws SQLException {
        return Settings.get(connection, key, def);
    }

    public BigDecimal settingDecimal(String key, BigDecimal def) throws SQLException {
        return Settings.decimal(connection, key, def);
    }

    public int settingInt(String key, int def) throws SQLException {
        return Settings.integer(connection, key, def);
    }

    /** Writes a SUCCESS audit row in this transaction (it rolls back together with the business change). */
    public void audit(String action, String entityType, Object entityId, String detail) throws SQLException {
        Audit.write(connection, now(), user.username(), action, entityType,
                entityId == null ? null : entityId.toString(), Audit.SUCCESS, detail, correlationId);
    }

    public String nextNumber(String sequence) throws SQLException {
        return Numbers.next(connection, sequence);
    }

    public boolean hasPermission(String code) {
        return user.has(code);
    }

    public void requirePermission(String code) {
        if (!user.has(code)) {
            throw ApiException.denied("You are not allowed to do this (" + code + ").");
        }
    }

    /** Throws when a test armed this failure point; used to prove that a late failure leaves no partial update. */
    public void failPoint(String name) {
        if (env.isArmed(name)) {
            throw new IllegalStateException("Injected failure at " + name);
        }
    }

    /**
     * Commits the work done so far. Only auth/login uses this, to keep the failed-attempt counter when it then
     * throws E_AUTH (which would otherwise roll the counter back).
     */
    public void commit() throws SQLException {
        connection.commit();
    }
}
