package com.pinsure.server;

import java.util.Map;

/**
 * One API module. The dispatcher checks the permission named in {@link #actions()} before {@link #handle}
 * runs, and runs handle inside one database transaction (commit on return, rollback on any exception).
 */
public interface Module {
    /** Permission value for actions that need no session (only auth/login). */
    String PUBLIC = "*PUBLIC*";

    /** The module segment of the URL, for example "policy". */
    String name();

    /**
     * Action name to required permission code. A null value means any signed-in user, {@link #PUBLIC} means no
     * session. An action that is not a key here does not exist.
     */
    Map<String, String> actions();

    /** Executes one action and returns the response data object. Throw ApiException for business errors. */
    Map<String, Object> handle(Ctx ctx, String action, Params p) throws Exception;
}
