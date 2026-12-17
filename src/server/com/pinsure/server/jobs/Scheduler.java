package com.pinsure.server.jobs;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pinsure.server.Env;
import com.pinsure.server.Job;

/**
 * Starts the batch jobs on their configured schedules. One daemon {@link Timer} thread runs the jobs one after
 * the other, so two jobs never overlap and a job that is still running is never started a second time. The
 * schedule of a job comes from the configuration key {@code job.<NAME>.schedule}:
 * {@code daily HH:mm}, {@code weekly MON HH:mm} or {@code monthly D HH:mm} (day 1 to 28). A job without a valid
 * schedule is logged and not scheduled.
 */
public final class Scheduler {
    private static final Logger LOG = Logger.getLogger(Scheduler.class.getName());
    private static final String[] DAYS = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};
    private static final Pattern DAILY = Pattern.compile("daily (\\d{1,2}):(\\d{2})");
    private static final Pattern WEEKLY = Pattern.compile("weekly ([A-Za-z]{3}) (\\d{1,2}):(\\d{2})");
    private static final Pattern MONTHLY = Pattern.compile("monthly (\\d{1,2}) (\\d{1,2}):(\\d{2})");

    private final Env env;
    private final List<Job> jobs;
    private final Set<String> running = new HashSet<String>();
    private final Object lock = new Object();
    private Timer timer;
    private boolean stopped;

    public Scheduler(Env env, List<Job> jobs) {
        this.env = env;
        this.jobs = new ArrayList<Job>(jobs);
    }

    /** Schedules every job that has a valid schedule key. Safe to call once; a second call does nothing. */
    public void start() {
        synchronized (lock) {
            if (timer != null || stopped) {
                return;
            }
            timer = new Timer("pinsure-scheduler", true);
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                String text = env.config().get("job." + job.name() + ".schedule");
                if (text.length() == 0) {
                    LOG.warning("job " + job.name() + " has no schedule (job." + job.name() + ".schedule); not scheduled");
                    continue;
                }
                Date next = nextRun(text, System.currentTimeMillis());
                if (next == null) {
                    LOG.warning("job " + job.name() + " has an invalid schedule; not scheduled");
                    continue;
                }
                arm(job, text, next);
                LOG.info("job " + job.name() + " scheduled (" + text + "), next run " + next);
            }
        }
    }

    /** Number of jobs that were given a timer entry (for tests and the start-up log). */
    public int scheduledCount() {
        synchronized (lock) {
            int n = 0;
            for (int i = 0; i < jobs.size(); i++) {
                String text = env.config().get("job." + jobs.get(i).name() + ".schedule");
                if (text.length() > 0 && nextRun(text, System.currentTimeMillis()) != null) {
                    n++;
                }
            }
            return n;
        }
    }

    /** Puts one run of the job on the timer at {@code when}; after it ran the next run is armed from the schedule. */
    void arm(final Job job, final String scheduleText, Date when) {
        synchronized (lock) {
            if (timer == null || stopped) {
                return;
            }
            timer.schedule(new TimerTask() {
                @Override
                public void run() {
                    runJob(job);
                    synchronized (lock) {
                        if (stopped || timer == null) {
                            return;
                        }
                        try {
                            Date next = nextRun(scheduleText, System.currentTimeMillis() + 1000L);
                            if (next != null) {
                                arm(job, scheduleText, next);
                            }
                        } catch (RuntimeException ex) {
                            LOG.log(Level.SEVERE, "job " + job.name() + " could not be scheduled again", ex);
                        }
                    }
                }
            }, when);
        }
    }

    /** Runs one job now on the calling thread unless it is already running. Returns true when it was run. */
    boolean runJob(Job job) {
        String name = job.name();
        synchronized (lock) {
            if (stopped || !running.add(name)) {
                LOG.warning("job " + name + " skipped: already running or scheduler stopped");
                return false;
            }
        }
        try {
            JobRunner.run(env, job, "scheduler");
            return true;
        } catch (Throwable ex) {
            LOG.log(Level.WARNING, "scheduled run of job " + name + " failed: " + ex.getMessage(), ex);
            return false;
        } finally {
            synchronized (lock) {
                running.remove(name);
                lock.notifyAll();
            }
        }
    }

    /** Cancels all schedules and waits for the job that is running now (at most {@code waitMillis}). */
    public boolean stop(long waitMillis) {
        long end = System.currentTimeMillis() + waitMillis;
        synchronized (lock) {
            stopped = true;
            if (timer != null) {
                timer.cancel();
            }
            while (!running.isEmpty()) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    LOG.warning("scheduler stopped while " + running + " is still running");
                    return false;
                }
                try {
                    lock.wait(left);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            timer = null;
        }
        return true;
    }

    /** Waits up to 60 seconds for a running job. */
    public boolean stop() {
        return stop(60000L);
    }

    /**
     * The first run time after {@code fromMillis} for a schedule text, or null when the text is not valid. Times are
     * in the server's zone.
     */
    public static Date nextRun(String schedule, long fromMillis) {
        if (schedule == null) {
            return null;
        }
        String text = schedule.trim();
        Matcher m = DAILY.matcher(text);
        if (m.matches()) {
            int h = Integer.parseInt(m.group(1));
            int min = Integer.parseInt(m.group(2));
            if (!validTime(h, min)) {
                return null;
            }
            Calendar c = at(fromMillis, h, min);
            if (c.getTimeInMillis() <= fromMillis) {
                c.add(Calendar.DAY_OF_MONTH, 1);
            }
            return c.getTime();
        }
        m = WEEKLY.matcher(text);
        if (m.matches()) {
            int day = dayIndex(m.group(1));
            int h = Integer.parseInt(m.group(2));
            int min = Integer.parseInt(m.group(3));
            if (day < 0 || !validTime(h, min)) {
                return null;
            }
            Calendar c = at(fromMillis, h, min);
            int diff = (day + 1) - c.get(Calendar.DAY_OF_WEEK);
            c.add(Calendar.DAY_OF_MONTH, diff);
            while (c.getTimeInMillis() <= fromMillis) {
                c.add(Calendar.DAY_OF_MONTH, 7);
            }
            return c.getTime();
        }
        m = MONTHLY.matcher(text);
        if (m.matches()) {
            int dom = Integer.parseInt(m.group(1));
            int h = Integer.parseInt(m.group(2));
            int min = Integer.parseInt(m.group(3));
            if (dom < 1 || dom > 28 || !validTime(h, min)) {
                return null;
            }
            Calendar c = at(fromMillis, h, min);
            c.set(Calendar.DAY_OF_MONTH, dom);
            if (c.getTimeInMillis() <= fromMillis) {
                c.set(Calendar.DAY_OF_MONTH, 1);
                c.add(Calendar.MONTH, 1);
                c.set(Calendar.DAY_OF_MONTH, dom);
            }
            return c.getTime();
        }
        return null;
    }

    private static boolean validTime(int hour, int minute) {
        return hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59;
    }

    private static Calendar at(long millis, int hour, int minute) {
        Calendar c = new GregorianCalendar();
        c.setTimeInMillis(millis);
        c.set(Calendar.HOUR_OF_DAY, hour);
        c.set(Calendar.MINUTE, minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }

    private static int dayIndex(String text) {
        for (int i = 0; i < DAYS.length; i++) {
            if (DAYS[i].equalsIgnoreCase(text)) {
                return i;
            }
        }
        return -1;
    }
}
