package com.sharedagent.model;

/** A safe, classified model failure. Provider payloads and credentials must never be attached as causes. */
public final class ModelException extends RuntimeException {
    private final String code;
    // Bounded model text exists only in memory for one repair; never serialized, logged or used as a cause.
    private final transient String repairContent;

    public ModelException(String code, String message) {
        this(code, message, null);
    }

    ModelException(String code, String message, String repairContent) {
        super(message);
        this.code = code;
        this.repairContent = repairContent;
    }

    public String code() { return code; }
    public String repairContent() { return repairContent; }
}
