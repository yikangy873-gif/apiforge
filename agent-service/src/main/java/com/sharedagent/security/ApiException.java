package com.sharedagent.security;

/** Domain rejection with a deliberately safe public message; never pass raw exception text here. */
public final class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }
    public int status() { return status; }
    public String code() { return code; }
}
