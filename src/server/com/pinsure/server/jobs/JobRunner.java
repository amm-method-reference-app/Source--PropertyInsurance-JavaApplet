package com.pinsure.server.jobs;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import com.pinsure.server.ApiException;
import com.pinsure.server.Audit;
import com.pinsure.server.Ctx;
import com.pinsure.server.Db;
import com.pinsure.server.Env;
import com.pinsure.server.Job;
import com.pinsure.server.ModuleRegistry;
import com.pinsure.server.Sql;
import com.pinsure.server.User;

/**
 * Runs one {@link Job}: records the run in JOB_RUN, selects the items once, then processes every item in its own
 * connection and transaction as the system user "batch". A failing item is rolled back and recorded in ERROR_LOG
 * with a reference id; the other items are not affected. The same job cannot run twice at the same time.
 */
public final class JobRunner {
    public static final String BATCH_USER = "batch";

    private static final Logger LOG = Logger.getLogger(JobRunner.class.getName());
    private static final Pattern JOB_NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,39}");
    private static final Set<String> ACTIVE = new HashSet<String>();

    /** The outcome of one run (the JOB_RUN row in short form). */
    public static final class Result {
        public final int runId;
        public final String jobName;
        public final String statusCode;
        public final int itemsRead;
        public final int itemsOk;
        public final int itemsFailed;
        public final String message;
        public final String triggeredBy;

        Result(int runId, String jobName, String statusCode, int itemsRead, int itemsOk, int itemsFailed,
                String message, String triggeredBy) {
            this.runId = runId;
            this.jobName = jobName;
            this.statusCode = statusCode;
            this.itemsRead = itemsRead;
            this.itemsOk = itemsOk;
            this.itemsFailed = itemsFailed;
            this.message = message;
            this.triggeredBy = triggeredBy;
        }

        public boolean isSuccess() {
            return "SUCCESS".equals(statusCode);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("runId", Integer.valueOf(runId));
            m.put("jobName", jobName);
            m.put("statusCode", statusCode);
            m.put("itemsRead", Integer.valueOf(itemsRead));
            m.put("itemsOk", Integer.valueOf(itemsOk));
            m.put("itemsFailed", Integer.valueOf(itemsFailed));
            m.put("messageText", message);
            m.put("triggeredBy", triggeredBy);
            return m;
        }
    }

    private JobRunner() {
    }

    /**
     * Creates the jobs named in {@link ModuleRegistry#JOB_CLASSES}, in that order. A class that cannot be loaded is
     * not skipped silently: the reason is added to {@code problems}.
     */
    public static List<Job> loadJobs(List<String> problems) {
        List<Job> jobs = new ArrayList<Job>();
        for (int i = 0; i < ModuleRegistry.JOB_CLASSES.length; i++) {
            String className = ModuleRegistry.JOB_CLASSES[i];
            try {
                Object o = Class.forName(className).newInstance();
                if (o instanceof Job) {
                    jobs.add((Job) o);
                } else {
                    problems.add(className + " does not implement Job");
                }
            } catch (ClassNotFoundException ex) {
                problems.add("missing class " + className);
            } catch (Exception ex) {
                problems.add("cannot create " + className + ": " + ex);
            } catch (LinkageError ex) {
                problems.add("cannot load " + className + ": " + ex);
            }
        }
        return jobs;
    }

    /** The job with this name from the configured job classes, or null when the name is not valid or unknown. */
    public static Job find(String jobName) {
        if (jobName == null || !JOB_NAME.matcher(jobName).matches()) {
            return null;
        }
        List<Job> jobs = loadJobs(new ArrayList<String>());
        for (int i = 0; i < jobs.size(); i++) {
            if (jobName.equals(jobs.get(i).name())) {
                return jobs.get(i);
            }
        }
        return null;
    }

    /** Runs the configured job with this name. */
    public static Result run(Env env, String jobName, String trigger) throws SQLException {
        if (jobName == null || !JOB_NAME.matcher(jobName).matches()) {
            throw ApiException.validation("The job name is not valid.");
        }
        Job job = find(jobName);
        if (job == null) {
            throw ApiException.notFound("Job " + jobName);
        }
        return run(env, job, trigger);
    }

    /** Runs the given job instance. Refuses (E_STATE) when a run of the same job is still in progress. */
    public static Result run(Env env, Job job, String trigger) throws SQLException {
        String name = Audit.trunc(job.name(), 40);
        synchronized (ACTIVE) {
            if (!ACTIVE.add(name)) {
                throw ApiException.state("Job " + name + " is already running.");
            }
        }
        try {
            return execute(env, job, name, trigger);
        } finally {
            synchronized (ACTIVE) {
                ACTIVE.remove(name);
            }
        }
    }

    private static Result execute(Env env, Job job, String name, String trigger) throws SQLException {
        String who = Audit.trunc(trigger == null || trigger.trim().length() == 0 ? "unknown" : trigger.trim(), 30);
        int runId = startRun(env, name, who);
        String ref = "J" + runId;
        int read = 0;
        int ok = 0;
        int failed = 0;
        String status = "FAILED";
        String message = "The run ended unexpectedly. Reference " + ref + ".";
        boolean finished = false;
        try {
            List<Object> items = new ArrayList<Object>();
            boolean selected = true;
            Connection c = null;
            try {
                c = env.db().open();
                List<Object> found = job.select(new Ctx(env, c, User.system(BATCH_USER), ref + "-S"));
                c.commit();
                if (found != null) {
                    items = found;
                }
            } catch (Exception ex) {
                selected = false;
                recordError(env, name, ref + "-S", "Selecting the items failed", ex);
            } finally {
                Db.rollbackQuietly(c); // no-op after the commit above; releases locks after a failure
                Db.closeQuietly(c);
            }
            if (!selected) {
                status = "FAILED";
                message = "Selecting the items failed. Reference " + ref + "-S.";
            } else {
                read = items.size();
                String firstFailure = null;
                for (int i = 0; i < items.size(); i++) {
                    String itemRef = ref + "-" + (i + 1);
                    if (processOne(env, job, name, items.get(i), itemRef)) {
                        ok++;
                    } else {
                        failed++;
                        if (firstFailure == null) {
                            firstFailure = itemRef;
                        }
                    }
                }
                if (failed == 0) {
                    status = "SUCCESS";
                } else if (ok == 0) {
                    status = "FAILED";
                } else {
                    status = "PARTIAL";
                }
                message = "Read " + read + ", ok " + ok + ", failed " + failed + "."
                        + (firstFailure == null ? "" : " First failure: reference " + firstFailure + ".");
            }
            finishRun(env, runId, name, status, read, ok, failed, message, who, ref);
            finished = true;
            LOG.info("job " + name + " run " + runId + " finished " + status + " read=" + read + " ok=" + ok
                    + " failed=" + failed);
            return new Result(runId, name, status, read, ok, failed, message, who);
        } finally {
            if (!finished) {
                try {
                    finishRun(env, runId, name, "FAILED", read, ok, failed,
                            "The run ended unexpectedly. Reference " + ref + ".", who, ref);
                } catch (SQLException ex) {
                    LOG.log(Level.SEVERE, "job " + name + " run " + runId + " could not be closed", ex);
                }
            }
        }
    }

    /** One item in its own connection: commit on success, rollback and ERROR_LOG on any exception. */
    private static boolean processOne(Env env, Job job, String name, Object item, String itemRef) {
        Connection c = null;
        boolean settled = false; // true once the item was committed or rolled back
        try {
            c = env.db().open();
            job.process(new Ctx(env, c, User.system(BATCH_USER), itemRef), item);
            c.commit();
            settled = true;
            return true;
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
            settled = true;
            recordError(env, name, itemRef, "Item " + Audit.trunc(String.valueOf(item), 60) + " failed", ex);
            return false;
        } finally {
            if (!settled) {
                // an Error (not an Exception) is leaving: release the item's locks before the run is closed as FAILED
                Db.rollbackQuietly(c);
            }
            Db.closeQuietly(c);
        }
    }

    /** Inserts the RUNNING row. Rows left RUNNING by a crash long ago are closed first (job.staleRunHours). */
    private static int startRun(Env env, String name, String who) throws SQLException {
        Connection c = env.db().open();
        try {
            // One starter at a time across processes (the command line and the web application), so the check for a
            // RUNNING row and the insert of ours cannot interleave. The lock is released by the commit below.
            java.sql.Statement lock = c.createStatement();
            try {
                lock.execute("LOCK TABLE JOB_RUN IN EXCLUSIVE MODE");
            } finally {
                lock.close();
            }
            Timestamp now = env.clock().now();
            int hours = env.config().getInt("job.staleRunHours", 12);
            Timestamp cutoff = new Timestamp(env.clock().millis() - hours * 3600000L);
            List<Map<String, Object>> stale = Sql.list(c,
                    "SELECT RUN_ID FROM JOB_RUN WHERE JOB_NAME = ? AND STATUS_CODE = 'RUNNING' AND STARTED_AT < ?",
                    name, cutoff);
            for (int i = 0; i < stale.size(); i++) {
                Object id = stale.get(i).get("runId");
                Sql.update(c, "UPDATE JOB_RUN SET STATUS_CODE = 'FAILED', FINISHED_AT = ?, MESSAGE_TEXT = ? "
                        + "WHERE RUN_ID = ?", now, "Marked failed: the run never finished.", id);
                Audit.write(c, now, BATCH_USER, "job/abandon", "JOB_RUN", String.valueOf(id), Audit.SUCCESS,
                        name + " marked FAILED, it was RUNNING for more than " + hours + " hours", null);
            }
            long running = Sql.count(c, "SELECT COUNT(*) FROM JOB_RUN WHERE JOB_NAME = ? AND STATUS_CODE = 'RUNNING'",
                    name);
            if (running > 0) {
                c.commit();
                throw ApiException.state("Job " + name + " is already running.");
            }
            int id = Sql.insert(c, "INSERT INTO JOB_RUN (JOB_NAME, STARTED_AT, STATUS_CODE, ITEMS_READ, ITEMS_OK, "
                    + "ITEMS_FAILED, TRIGGERED_BY) VALUES (?,?,?,?,?,?,?)", name, now, "RUNNING", Integer.valueOf(0),
                    Integer.valueOf(0), Integer.valueOf(0), who);
            c.commit();
            return id;
        } catch (SQLException ex) {
            Db.rollbackQuietly(c);
            throw ex;
        } catch (RuntimeException ex) {
            Db.rollbackQuietly(c);
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
    }

    private static void finishRun(Env env, int runId, String name, String status, int read, int ok, int failed,
            String message, String who, String ref) throws SQLException {
        Connection c = env.db().open();
        try {
            Timestamp now = env.clock().now();
            Sql.update(c, "UPDATE JOB_RUN SET FINISHED_AT = ?, STATUS_CODE = ?, ITEMS_READ = ?, ITEMS_OK = ?, "
                    + "ITEMS_FAILED = ?, MESSAGE_TEXT = ? WHERE RUN_ID = ?", now, status, Integer.valueOf(read),
                    Integer.valueOf(ok), Integer.valueOf(failed), Audit.trunc(message, 500), Integer.valueOf(runId));
            Audit.write(c, now, BATCH_USER, "job/run", "JOB_RUN", String.valueOf(runId),
                    "SUCCESS".equals(status) ? Audit.SUCCESS : Audit.FAILURE,
                    name + " " + status + " read=" + read + " ok=" + ok + " failed=" + failed + " by " + who, ref);
            c.commit();
        } catch (SQLException ex) {
            Db.rollbackQuietly(c);
            throw ex;
        } finally {
            Db.closeQuietly(c);
        }
    }

    /** ERROR_LOG row in its own transaction, so it survives the rollback of the failed item. */
    private static void recordError(Env env, String name, String ref, String what, Exception error) {
        LOG.log(Level.WARNING, "job " + name + ": " + what + ", reference " + ref, error);
        Connection c = null;
        try {
            c = env.db().open();
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            Sql.update(c, "INSERT INTO ERROR_LOG (EVENT_TIME, SOURCE_NAME, MESSAGE_TEXT, STACK_TEXT, USERNAME, "
                    + "CORRELATION_ID) VALUES (?,?,?,?,?,?)", env.clock().now(), Audit.trunc("job " + name, 60),
                    Audit.trunc("Reference " + ref + ". " + what + ": " + error, 500),
                    Audit.trunc(sw.toString(), 4000), BATCH_USER, Audit.trunc(ref, 40));
            c.commit();
        } catch (Exception ex) {
            Db.rollbackQuietly(c);
            LOG.log(Level.SEVERE, "could not record error " + ref, ex);
        } finally {
            Db.closeQuietly(c);
        }
    }
}
