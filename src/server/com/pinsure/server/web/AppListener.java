package com.pinsure.server.web;

import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.servlet.ServletContext;
import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;

import com.pinsure.common.ApiProtocol;
import com.pinsure.server.Clock;
import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Dispatcher;
import com.pinsure.server.Env;
import com.pinsure.server.Job;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.jobs.Scheduler;
import com.pinsure.server.tools.DatabaseTool;

/**
 * Starts the server side of the application with the web application: loads the configuration, refuses to run
 * against a database that is not local or is not the demo database, builds the modules, the dispatcher and the
 * {@link Gateway} (stored in the servlet context for {@link ApiServlet}) and starts the {@link Scheduler} when
 * {@code scheduler.enabled} is true. On shutdown it stops the scheduler and waits for a running job.
 */
public final class AppListener implements ServletContextListener {
    /** Context parameter (web.xml) with the path of the configuration file. */
    public static final String PARAM_CONFIG = "pinsure.config";
    /** Servlet context attribute names. */
    public static final String ATTR_GATEWAY = "com.pinsure.server.gateway";
    public static final String ATTR_MAX_BODY = "com.pinsure.server.maxBody";
    public static final String ATTR_SCHEDULER = "com.pinsure.server.scheduler";

    private static final Logger LOG = Logger.getLogger(AppListener.class.getName());
    private static final int MAX_BODY_CEILING = 32 * 1024 * 1024;

    private Scheduler scheduler;

    @Override
    public void contextInitialized(ServletContextEvent event) {
        ServletContext ctx = event.getServletContext();
        String path = configPath(ctx.getInitParameter(PARAM_CONFIG));
        LOG.info("PropertyInsurance server starting, configuration file " + path);
        Config config;
        try {
            File file = new File(path);
            if (!file.isFile()) {
                LOG.warning("configuration file not found, using the built-in defaults: " + path);
            }
            config = Config.load(file);
        } catch (IOException ex) {
            throw new IllegalStateException("The configuration file cannot be read: " + path);
        }
        String refusal = startupProblem(config);
        if (refusal != null) {
            LOG.severe("startup refused: " + refusal);
            throw new IllegalStateException("Startup refused: " + refusal);
        }
        Env env = new Env(config, Clock.SYSTEM, new Db(config));
        ModuleRegistry registry = new ModuleRegistry();
        if (!registry.problems().isEmpty()) {
            String problems = registry.problems().toString();
            LOG.severe("startup refused, the application is incomplete: " + problems);
            throw new IllegalStateException("Startup refused, the application is incomplete: " + problems);
        }
        Gateway gateway = new Gateway(new Dispatcher(env, registry.modules()));
        ctx.setAttribute(ATTR_GATEWAY, gateway);
        ctx.setAttribute(ATTR_MAX_BODY, Integer.valueOf(maxBody(config)));
        if (config.getBool("scheduler.enabled", true)) {
            List<Job> jobs = new ArrayList<Job>(registry.jobs().values());
            scheduler = new Scheduler(env, jobs);
            scheduler.start();
            ctx.setAttribute(ATTR_SCHEDULER, scheduler);
            LOG.info("scheduler started for " + jobs.size() + " jobs");
        } else {
            LOG.info("scheduler is disabled (scheduler.enabled=false)");
        }
        LOG.info("PropertyInsurance server started, " + registry.modules().size() + " modules, database "
                + hostOf(config.get("db.url")));
    }

    @Override
    public void contextDestroyed(ServletContextEvent event) {
        ServletContext ctx = event.getServletContext();
        LOG.info("PropertyInsurance server stopping");
        if (scheduler != null) {
            boolean clean = scheduler.stop();
            if (!clean) {
                LOG.warning("a job was still running when the scheduler was stopped");
            }
            scheduler = null;
        }
        ctx.removeAttribute(ATTR_SCHEDULER);
        ctx.removeAttribute(ATTR_GATEWAY);
        ctx.removeAttribute(ATTR_MAX_BODY);
        LOG.info("PropertyInsurance server stopped");
    }

    /**
     * The configuration file path: the system property {@code pinsure.config} if set, else the context parameter,
     * else the default path. A relative path is relative to the working directory of the server process.
     */
    static String configPath(String contextParameter) {
        String sys = System.getProperty(PARAM_CONFIG);
        if (sys != null && sys.trim().length() > 0) {
            return sys.trim();
        }
        if (contextParameter != null && contextParameter.trim().length() > 0) {
            return contextParameter.trim();
        }
        return DatabaseTool.DEFAULT_CONFIG;
    }

    /**
     * Null when the database is local and carries the demo marker, otherwise the reason startup must be refused.
     * The reason never contains the connection string or credentials.
     */
    static String startupProblem(Config config) {
        String url = config.get("db.url");
        String local = DatabaseTool.localProblem(url);
        if (local != null) {
            return local;
        }
        Connection c = null;
        try {
            c = new Db(config).open();
            return DatabaseTool.demoProblem(c);
        } catch (SQLException ex) {
            return Db.describe(ex);
        } catch (RuntimeException ex) {
            return "the database could not be checked: " + ex.getClass().getSimpleName();
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** Largest request body: a base64 upload of {@code files.maxBytes} plus the JSON around it. */
    static int maxBody(Config config) {
        long files = config.getInt("files.maxBytes", 1048576);
        long encoded = ((files + 2) / 3) * 4 + 65536;
        long limit = Math.max(ApiProtocol.MAX_BODY_BYTES, encoded);
        return (int) Math.min(limit, MAX_BODY_CEILING);
    }

    /** Host and port of the database URL for the log, without database name, user or password. */
    private static String hostOf(String url) {
        if (url != null && url.startsWith("jdbc:derby://")) {
            String rest = url.substring("jdbc:derby://".length());
            int slash = rest.indexOf('/');
            return slash < 0 ? rest : rest.substring(0, slash);
        }
        return "embedded";
    }
}
