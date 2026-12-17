package com.pinsure.server;

import java.util.LinkedHashMap;
import java.util.Map;

import com.pinsure.common.ApiProtocol;

/** A business or protocol failure that is safe to show to the caller. */
public class ApiException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;
    private final Map<String, String> fields;

    public ApiException(String code, String message) {
        super(message);
        this.code = code;
        this.fields = new LinkedHashMap<String, String>();
    }

    public ApiException(String code, String message, Map<String, String> fields) {
        super(message);
        this.code = code;
        this.fields = fields == null ? new LinkedHashMap<String, String>() : fields;
    }

    public String getCode() {
        return code;
    }

    public Map<String, String> getFields() {
        return fields;
    }

    public int httpStatus() {
        if (ApiProtocol.E_VALIDATION.equals(code)) {
            return 400;
        }
        if (ApiProtocol.E_AUTH.equals(code) || ApiProtocol.E_EXPIRED.equals(code)) {
            return 401;
        }
        if (ApiProtocol.E_DENIED.equals(code) || ApiProtocol.E_LOCKED.equals(code)) {
            return 403;
        }
        if (ApiProtocol.E_NOT_FOUND.equals(code)) {
            return 404;
        }
        if (ApiProtocol.E_INTERNAL.equals(code)) {
            return 500;
        }
        return 409;
    }

    public static ApiException validation(String message) {
        return new ApiException(ApiProtocol.E_VALIDATION, message);
    }

    public static ApiException notFound(String what) {
        return new ApiException(ApiProtocol.E_NOT_FOUND, what + " was not found.");
    }

    public static ApiException state(String message) {
        return new ApiException(ApiProtocol.E_STATE, message);
    }

    public static ApiException conflict(String message) {
        return new ApiException(ApiProtocol.E_CONFLICT, message);
    }

    public static ApiException denied(String message) {
        return new ApiException(ApiProtocol.E_DENIED, message);
    }

    public static ApiException limit(String message) {
        return new ApiException(ApiProtocol.E_LIMIT, message);
    }
}
