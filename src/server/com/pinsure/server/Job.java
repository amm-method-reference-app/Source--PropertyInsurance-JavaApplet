package com.pinsure.server;

import java.util.List;

/**
 * A repeatable batch job. The runner calls {@link #select} once, then {@link #process} for each item in its own
 * transaction, as the system user "batch". A job must be idempotent: select only items that still need work.
 */
public interface Job {
    String name();

    String description();

    /** The items that need work now (usually Integer ids). */
    List<Object> select(Ctx ctx) throws Exception;

    /** Handles one item. An exception rolls back this item only and is recorded in ERROR_LOG and JOB_RUN. */
    void process(Ctx ctx, Object item) throws Exception;
}
