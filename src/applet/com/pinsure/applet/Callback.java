package com.pinsure.applet;

import java.util.Map;

/**
 * Receives the outcome of one API request. {@link #success} runs on the Event Dispatch Thread with the parsed
 * response data. {@link #failed} runs first on failure; returning true means the callback handled the failure
 * and the default handling (dialog, field highlighting, session end) is skipped.
 */
public abstract class Callback {
    public abstract void success(Map<String, Object> data);

    public boolean failed(ApiFailure failure) {
        return false;
    }
}
