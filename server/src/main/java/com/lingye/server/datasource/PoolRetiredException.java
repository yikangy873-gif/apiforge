package com.lingye.server.datasource;

/** A cache entry retired before this caller acquired a connection; SQL has not started. */
public final class PoolRetiredException extends java.sql.SQLException {
    public PoolRetiredException() { super("连接池已退役，尚未获取业务连接"); }
    public PoolRetiredException(Throwable cause) { super("连接池已退役，尚未获取业务连接", cause); }
}
