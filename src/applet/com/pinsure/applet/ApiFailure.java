package com.pinsure.applet;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.pinsure.common.ApiProtocol;

/**
 * A failed API call: the error envelope returned by the server, or an applet-side transport failure.
 * Only {@link #getMessage()} is meant for the user; the other values drive how the applet reacts.
 */
public final class ApiFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Applet-side code: the server could not be reached or did not answer in time. Not a server code. */
    public static final String E_NETWORK = "E_NETWORK";
    /** Applet-side code: the response was not a valid envelope. Not a server code. */
    public static final String E_BAD_RESPONSE = "E_BAD_RESPONSE";

    private final String code;
    private final Map<String, String> fields;
    private final int httpStatus;

    public ApiFailure(String code, String message, Map<String, String> fields, int httpStatus) {
        super(message == null || message.length() == 0 ? "The request failed." : message);
        this.code = code == null ? ApiProtocol.E_INTERNAL : code;
        Map<String, String> copy = new LinkedHashMap<String, String>();
        if (fields != null) {
            copy.putAll(fields);
        }
        this.fields = Collections.unmodifiableMap(copy);
        this.httpStatus = httpStatus;
    }

    public String getCode() {
        return code;
    }

    /** Field name to message, empty when the server named no fields. */
    public Map<String, String> getFields() {
        return fields;
    }

    /** HTTP status of the response, 0 when no response was received. */
    public int getHttpStatus() {
        return httpStatus;
    }

    public boolean isSessionEnded() {
        return ApiProtocol.E_AUTH.equals(code) || ApiProtocol.E_EXPIRED.equals(code);
    }
}
