package com.pinsure.server;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.ApiProtocol;

/**
 * In-memory session table (the server is a single process). A session expires after
 * session.idleMinutes without a request or session.maxMinutes after login. Tokens are 192 random bits from
 * SecureRandom; they are never logged or written to the audit trail.
 */
public final class Sessions {
    /** One signed-in browser/applet session. */
    public static final class Session {
        private final String token;
        private final int userId;
        private final String username;
        private final long createdAt;
        private long lastSeen;

        Session(String token, int userId, String username, long now) {
            this.token = token;
            this.userId = userId;
            this.username = username;
            this.createdAt = now;
            this.lastSeen = now;
        }

        public String token() {
            return token;
        }

        public int userId() {
            return userId;
        }

        public String username() {
            return username;
        }

        public long createdAt() {
            return createdAt;
        }

        public long lastSeen() {
            return lastSeen;
        }
    }

    private final Config config;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new HashMap<String, Session>();

    public Sessions(Config config, Clock clock) {
        this.config = config;
        this.clock = clock;
    }

    public synchronized String create(int userId, String username) {
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        StringBuilder sb = new StringBuilder(48);
        for (int i = 0; i < raw.length; i++) {
            int v = raw[i] & 0xff;
            sb.append(Character.forDigit(v >> 4, 16)).append(Character.forDigit(v & 15, 16));
        }
        String token = sb.toString();
        sessions.put(token, new Session(token, userId, username, clock.millis()));
        return token;
    }

    /**
     * Finds the live session for a token and marks it as used now.
     *
     * @throws ApiException E_AUTH for a missing/unknown token, E_EXPIRED when the session timed out
     */
    public synchronized Session resolve(String token) {
        if (token == null || token.length() == 0) {
            throw new ApiException(ApiProtocol.E_AUTH, "Please sign in.");
        }
        Session s = sessions.get(token);
        if (s == null) {
            throw new ApiException(ApiProtocol.E_AUTH, "Please sign in.");
        }
        long now = clock.millis();
        long idle = config.getInt("session.idleMinutes", 20) * 60000L;
        long max = config.getInt("session.maxMinutes", 480) * 60000L;
        if (now - s.lastSeen > idle || now - s.createdAt > max) {
            sessions.remove(token);
            throw new ApiException(ApiProtocol.E_EXPIRED, "Your session has expired. Please sign in again.");
        }
        s.lastSeen = now;
        return s;
    }

    public synchronized void destroy(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /** Ends every session of one user (disabled, locked, password reset or role change). */
    public synchronized int destroyUser(String username) {
        List<String> gone = new ArrayList<String>();
        for (Session s : sessions.values()) {
            if (s.username.equals(username)) {
                gone.add(s.token);
            }
        }
        for (int i = 0; i < gone.size(); i++) {
            sessions.remove(gone.get(i));
        }
        return gone.size();
    }

    /** Ends every session of one user except the one that made the call (used after a password change). */
    public synchronized int destroyUserExcept(String username, String keepToken) {
        List<String> gone = new ArrayList<String>();
        for (Session s : sessions.values()) {
            if (s.username.equals(username) && !s.token.equals(keepToken)) {
                gone.add(s.token);
            }
        }
        for (int i = 0; i < gone.size(); i++) {
            sessions.remove(gone.get(i));
        }
        return gone.size();
    }

    public synchronized int count() {
        return sessions.size();
    }
}
