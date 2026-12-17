package com.pinsure.server;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Process-wide services shared by all requests and jobs: configuration, clock, database and sessions. */
public final class Env {
    public static final String VERSION = "1.0.0";

    private final Config config;
    private final Clock clock;
    private final Db db;
    private final Sessions sessions;
    private final long startedAt;
    private final Set<String> failPoints = Collections.synchronizedSet(new HashSet<String>());

    public Env(Config config, Clock clock, Db db) {
        this.config = config;
        this.clock = clock;
        this.db = db;
        this.sessions = new Sessions(config, clock);
        this.startedAt = System.currentTimeMillis();
    }

    public Config config() {
        return config;
    }

    public Clock clock() {
        return clock;
    }

    public Db db() {
        return db;
    }

    public Sessions sessions() {
        return sessions;
    }

    public long startedAt() {
        return startedAt;
    }

    /** Tests arm a named failure point; Ctx.failPoint(name) then throws once armed. */
    public void injectFailure(String name) {
        failPoints.add(name);
    }

    public void clearFailures() {
        failPoints.clear();
    }

    public boolean isArmed(String name) {
        return failPoints.contains(name);
    }
}
