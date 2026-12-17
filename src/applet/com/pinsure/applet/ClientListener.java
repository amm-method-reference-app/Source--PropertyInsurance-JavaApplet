package com.pinsure.applet;

/**
 * What the shell (the applet) wants to know about API traffic. All methods are called on the Event Dispatch Thread.
 */
public interface ClientListener {
    /** True when the number of requests in flight went from zero to one, false when it returned to zero. */
    void busyChanged(boolean busy);

    /** The server could be reached (true) or not (false) on the most recent request. */
    void reachabilityChanged(boolean reachable);

    /** E_AUTH or E_EXPIRED came back: the token was dropped and the login screen must be shown. */
    void sessionEnded(String message);

    /** A failure that no screen handled itself: show it to the user. */
    void showFailure(ApiFailure failure);
}
