package com.pinsure.common;

/** Wire-protocol constants shared by the applet and the servlet. See docs/api-contract.md. */
public final class ApiProtocol {
    public static final String CONTEXT_PATH = "/pinsure";
    public static final String API_PATH = "/pinsure/api";
    public static final String TOKEN_HEADER = "X-Session-Token";
    public static final String CORRELATION_HEADER = "X-Correlation-Id";
    public static final int MAX_BODY_BYTES = 1048576;

    public static final String E_AUTH = "E_AUTH";
    public static final String E_EXPIRED = "E_EXPIRED";
    public static final String E_LOCKED = "E_LOCKED";
    public static final String E_DENIED = "E_DENIED";
    public static final String E_VALIDATION = "E_VALIDATION";
    public static final String E_NOT_FOUND = "E_NOT_FOUND";
    public static final String E_CONFLICT = "E_CONFLICT";
    public static final String E_DUPLICATE = "E_DUPLICATE";
    public static final String E_STATE = "E_STATE";
    public static final String E_LIMIT = "E_LIMIT";
    public static final String E_MORATORIUM = "E_MORATORIUM";
    public static final String E_INTERNAL = "E_INTERNAL";

    private ApiProtocol() {
    }
}
