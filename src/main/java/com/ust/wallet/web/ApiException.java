package com.ust.wallet.web;

import java.util.LinkedHashMap;
import java.util.Map;

/** A business error that maps to one HTTP status and one JSON error shape: {code, message, request_id}. */
public class ApiException extends RuntimeException {
    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }

    public Map<String, Object> body(String requestId) {
        return errorBody(code, getMessage(), requestId);
    }

    public static Map<String, Object> errorBody(String code, String message, String requestId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("request_id", requestId);
        return m;
    }

    public static ApiException notFound(String what) { return new ApiException(404, "NOT_FOUND", what + " not found"); }
    public static ApiException forbidden(String msg) { return new ApiException(403, "FORBIDDEN", msg); }
    public static ApiException insufficientFunds() { return new ApiException(422, "INSUFFICIENT_FUNDS", "wallet balance is too low for this transfer"); }
    /** Same condition, reported as 409 when it is a conflict with existing state (release / reversal) rather than a bad request. */
    public static ApiException insufficientFundsConflict() { return new ApiException(409, "INSUFFICIENT_FUNDS", "the wallet no longer has enough money for this"); }
    public static ApiException invalidState(String msg) { return new ApiException(409, "INVALID_STATE", msg); }
    public static ApiException validation(String msg) { return new ApiException(422, "VALIDATION_ERROR", msg); }
    public static ApiException unauthenticated(String msg) { return new ApiException(401, "UNAUTHENTICATED", msg); }
}
