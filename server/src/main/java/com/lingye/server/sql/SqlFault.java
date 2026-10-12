package com.lingye.server.sql;

public final class SqlFault extends RuntimeException {
    public enum Kind { TIMEOUT, DISCONNECT, STATEMENT, COMMIT_UNCONFIRMED }

    public final Kind kind;

    public SqlFault(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }
}
