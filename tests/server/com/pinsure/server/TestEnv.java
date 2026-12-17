package com.pinsure.server;

import java.io.File;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.pinsure.common.Json;

/**
 * Test fixture: a fresh embedded Derby database under build/testdb (schema and reference data loaded), a fixed
 * clock, and a dispatcher over the modules the test asks for. Every test gets its own database directory, so no
 * test depends on another test's data.
 */
public final class TestEnv {
    /** 2026-06-01 09:00:00 in the local zone. */
    static final long FIXED_START = new java.util.GregorianCalendar(2026, 5, 1, 9, 0, 0).getTimeInMillis();

    public final Env env;
    public final Clock.Fixed clock;
    public final Dispatcher dispatcher;
    private final String name;

    private TestEnv(Env env, Clock.Fixed clock, Dispatcher dispatcher, String name) {
        this.env = env;
        this.clock = clock;
        this.dispatcher = dispatcher;
        this.name = name;
    }

    /** A new, empty, schema-loaded database. Password iterations are the minimum the schema allows (1000). */
    public static TestEnv create(String testName, String... moduleNames) throws Exception {
        String dir = "build/testdb/" + testName + "-" + System.nanoTime();
        File base = new File(dir);
        base.mkdirs();
        String url = "jdbc:derby:" + base.getPath().replace('\\', '/') + "/db;create=true";
        Config config = Config.defaults().with("db.url", url).with("security.pbkdf2.iterations", "1000");
        Clock.Fixed clock = new Clock.Fixed(FIXED_START);
        Db db = new Db(url, "", "");
        Env env = new Env(config, clock, db);
        Connection c = db.open();
        try {
            SqlScript.run(c, new File("database/schema.sql"));
            SqlScript.run(c, new File("database/reference-data.sql"));
        } finally {
            Db.closeQuietly(c);
        }
        Map<String, Module> modules = new HashMap<String, Module>();
        ModuleRegistry registry = new ModuleRegistry();
        for (String m : moduleNames) {
            if (!registry.modules().containsKey(m)) {
                throw new IllegalStateException("module " + m + " is not registered: " + registry.problems());
            }
            modules.put(m, registry.modules().get(m));
        }
        return new TestEnv(env, clock, new Dispatcher(env, modules), testName);
    }

    /** Creates an ACTIVE user with the given roles through the production code path. */
    public void user(String username, String password, boolean mustChange, String... roles) throws Exception {
        Connection c = env.db().open();
        try {
            List<String> list = new ArrayList<String>(Arrays.asList(roles));
            Users.create(c, clock.now(), username, username + " (test)", null, list, password, 1000, mustChange);
            c.commit();
        } finally {
            Db.closeQuietly(c);
        }
    }

    /**
     * A request context for service-level and job tests: the named stored user ("batch" and other names that are
     * not in APP_USER get the system principal). The caller owns the connection and commits or rolls back.
     */
    public Ctx ctx(Connection c, String username) throws Exception {
        User u = Users.load(c, username);
        if (u == null) {
            u = User.system(username);
        }
        return new Ctx(env, c, u, "test-" + System.nanoTime(), null);
    }

    /** Runs one API call and returns the parsed envelope (keys ok, data or error, correlationId). */
    public Map<String, Object> call(String module, String action, String json, String token) {
        Dispatcher.Response r = dispatcher.dispatch(module, action, json, token, null);
        Map<String, Object> envelope = Json.parseObject(r.body);
        envelope.put("httpStatus", Integer.valueOf(r.status));
        return envelope;
    }

    /** Convenience: the error code of a failed envelope, or "OK". */
    public static String codeOf(Map<String, Object> envelope) {
        if (Boolean.TRUE.equals(envelope.get("ok"))) {
            return "OK";
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> err = (Map<String, Object>) envelope.get("error");
        return String.valueOf(err.get("code"));
    }

    /** Convenience: the data map of a successful envelope. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> dataOf(Map<String, Object> envelope) {
        return (Map<String, Object>) envelope.get("data");
    }

    public String name() {
        return name;
    }
}
