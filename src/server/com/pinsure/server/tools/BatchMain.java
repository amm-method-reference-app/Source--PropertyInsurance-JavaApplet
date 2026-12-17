package com.pinsure.server.tools;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.pinsure.server.ApiException;
import com.pinsure.server.Clock;
import com.pinsure.server.Config;
import com.pinsure.server.Db;
import com.pinsure.server.Env;
import com.pinsure.server.Job;
import com.pinsure.server.jobs.JobRunner;

/**
 * Command line runner for the batch jobs: {@code BatchMain <JobName|ALL> [config-file]}. The configuration file
 * is the same one the web application uses. It prints one line per job and ends with exit code 0 when every job
 * finished SUCCESS and 1 otherwise: a job that was PARTIAL, FAILED or refused, a usage error, an unknown job, or a
 * start-up refusal (database not local, not the demo database). The reason is printed on the error stream.
 */
public final class BatchMain {
    public static final int EXIT_OK = 0;
    public static final int EXIT_JOB_PROBLEM = 1;
    public static final int EXIT_USAGE = 1;
    public static final String TRIGGER = "batch-cli";

    private BatchMain() {
    }

    public static void main(String[] args) {
        int rc = run(args, System.out, System.err);
        System.exit(rc);
    }

    /** The whole program without System.exit, so tests can call it. */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length < 1 || args.length > 2) {
            err.println("Usage: BatchMain <JobName|ALL> [config-file]");
            return EXIT_USAGE;
        }
        String which = args[0].trim();
        String path = args.length > 1 ? args[1] : DatabaseTool.DEFAULT_CONFIG;
        Config config;
        try {
            File file = new File(path);
            if (!file.isFile()) {
                err.println("Config file not found, using built-in defaults: " + path);
            }
            config = Config.load(file);
        } catch (IOException ex) {
            err.println("The configuration file cannot be read: " + path);
            return EXIT_USAGE;
        }
        String problem = databaseProblem(config);
        if (problem != null) {
            err.println("Refused: " + problem);
            return EXIT_USAGE;
        }
        return execute(new Env(config, Clock.SYSTEM, new Db(config)), which, out, err);
    }

    /** Runs the named job or all configured jobs against an open environment. */
    public static int execute(Env env, String which, PrintStream out, PrintStream err) {
        List<String> problems = new ArrayList<String>();
        List<Job> jobs = JobRunner.loadJobs(problems);
        return execute(env, jobs, problems, which, out, err);
    }

    /**
     * Runs the named job, or every job in the list in order for "ALL". {@code problems} are jobs that could not be
     * loaded; each is reported as NOT AVAILABLE and makes the exit code 1 when ALL was asked for.
     */
    public static int execute(Env env, List<Job> jobs, List<String> problems, String which, PrintStream out,
            PrintStream err) {
        List<Job> selected = new ArrayList<Job>();
        boolean all = "ALL".equals(which);
        for (int i = 0; i < jobs.size(); i++) {
            if (all || jobs.get(i).name().equals(which)) {
                selected.add(jobs.get(i));
            }
        }
        if (!all && selected.isEmpty()) {
            err.println("Unknown job: " + printable(which));
            return EXIT_USAGE;
        }
        int rc = EXIT_OK;
        if (all) {
            for (int i = 0; i < problems.size(); i++) {
                out.println("NOT AVAILABLE " + problems.get(i));
                rc = EXIT_JOB_PROBLEM;
            }
        }
        for (int i = 0; i < selected.size(); i++) {
            if (!runOne(env, selected.get(i), out)) {
                rc = EXIT_JOB_PROBLEM;
            }
        }
        return rc;
    }

    private static boolean runOne(Env env, Job job, PrintStream out) {
        try {
            JobRunner.Result r = JobRunner.run(env, job, TRIGGER);
            out.println(r.jobName + " " + r.statusCode + " read=" + r.itemsRead + " ok=" + r.itemsOk + " failed="
                    + r.itemsFailed + " run=" + r.runId);
            return r.isSuccess();
        } catch (ApiException ex) {
            out.println(job.name() + " REFUSED " + ex.getMessage());
        } catch (SQLException ex) {
            out.println(job.name() + " FAILED " + Db.describe(ex));
        } catch (RuntimeException ex) {
            out.println(job.name() + " FAILED " + ex.getClass().getSimpleName());
        }
        return false;
    }

    /** Null when the database is local and holds the demo marker; otherwise the reason (no URL, no credentials). */
    static String databaseProblem(Config config) {
        String local = DatabaseTool.localProblem(config.get("db.url"));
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

    /** Argument text that is safe to echo: printable ASCII only, at most 40 characters. */
    private static String printable(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && i < 40; i++) {
            char c = s.charAt(i);
            sb.append(c >= 32 && c < 127 ? c : '?');
        }
        return sb.toString();
    }
}
