package com.pinsure.common;

import java.sql.Date;
import java.sql.Timestamp;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;

/** Date helpers on java.sql.Date (calendar days, no time zone arithmetic beyond the JVM default). */
public final class Dates {
    private Dates() {
    }

    /** Strict yyyy-MM-dd; returns null when the text is not a real calendar date. */
    public static Date parse(String text) {
        if (text == null || text.length() != 10) {
            return null;
        }
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd");
        f.setLenient(false);
        try {
            return new Date(f.parse(text).getTime());
        } catch (ParseException ex) {
            return null;
        }
    }

    public static String format(java.util.Date d) {
        return d == null ? "" : new SimpleDateFormat("yyyy-MM-dd").format(d);
    }

    public static String formatTime(java.util.Date d) {
        return d == null ? "" : new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(d);
    }

    public static Date addDays(Date d, int days) {
        Calendar c = Calendar.getInstance();
        c.setTime(d);
        c.add(Calendar.DAY_OF_MONTH, days);
        return new Date(c.getTimeInMillis());
    }

    public static Date addMonths(Date d, int months) {
        Calendar c = Calendar.getInstance();
        c.setTime(d);
        c.add(Calendar.MONTH, months);
        return new Date(c.getTimeInMillis());
    }

    /** Whole days from a to b (negative when b is earlier). */
    public static int daysBetween(Date a, Date b) {
        Calendar x = midnight(a);
        Calendar y = midnight(b);
        long ms = y.getTimeInMillis() - x.getTimeInMillis();
        return (int) Math.round(ms / 86400000.0);
    }

    public static Date startOfDay(java.util.Date d) {
        return new Date(midnight(d).getTimeInMillis());
    }

    public static Timestamp timestamp(java.util.Date d) {
        return new Timestamp(d.getTime());
    }

    public static int year(java.util.Date d) {
        Calendar c = Calendar.getInstance();
        c.setTime(d);
        return c.get(Calendar.YEAR);
    }

    private static Calendar midnight(java.util.Date d) {
        Calendar c = Calendar.getInstance();
        c.setTime(d);
        c.set(Calendar.HOUR_OF_DAY, 12);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }
}
