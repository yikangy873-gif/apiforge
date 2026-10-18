package com.lingye.server.sql;

public final class SqlFault extends RuntimeException {
    public enum Kind { TIMEOUT, DISCONNECT, STATEMENT, COMMIT_UNCONFIRMED, RESULT_LIMIT }

    public final Kind kind;
    public final String limit;

    public SqlFault(Kind kind, String message) {
        this(kind, message, null);
    }

    public SqlFault(Kind kind, String message, String limit) {
        super(message);
        this.kind = kind;
        this.limit = limit;
    }
}
