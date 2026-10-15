package com.sharedagent.model;

/** A safe, classified model failure. Provider payloads and credentials must never be attached as causes. */
public final class ModelException extends RuntimeException {
    private final String code;

    public ModelException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() { return code; }
}
