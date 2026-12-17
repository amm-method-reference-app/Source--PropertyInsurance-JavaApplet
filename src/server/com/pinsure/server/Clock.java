package com.pinsure.server;

import java.sql.Date;
import java.sql.Timestamp;

import com.pinsure.common.Dates;

/** Time source. Tests and batch runs can substitute a fixed clock. */
public abstract class Clock {
    public abstract long millis();

    public Timestamp now() {
        return new Timestamp(millis());
    }

    public Date today() {
        return Dates.startOfDay(new java.util.Date(millis()));
    }

    public static final Clock SYSTEM = new Clock() {
        @Override
        public long millis() {
            return System.currentTimeMillis();
        }
    };

    /** A clock whose time can be set and advanced by hand. */
    public static final class Fixed extends Clock {
        private long now;

        public Fixed(long now) {
            this.now = now;
        }

        @Override
        public synchronized long millis() {
            return now;
        }

        public synchronized void advanceMinutes(int minutes) {
            now += minutes * 60000L;
        }

        public synchronized void set(long millis) {
            now = millis;
        }
    }
}
