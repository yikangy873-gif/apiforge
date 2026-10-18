package com.lingye.server.support;

import java.util.LinkedHashMap;
import java.util.Map;

/** Restores every runtime result setting even when a PostgreSQL assertion fails. */
public final class ResultBudgetProperties implements AutoCloseable {
    private final Map<String, String> previous = new LinkedHashMap<>();

    public ResultBudgetProperties() {
        set("maxFieldBytes", 1024 * 1024);
        set("maxResultBytes", 4 * 1024 * 1024);
        set("maxRequestBytes", 8 * 1024 * 1024);
        set("maxResponseBytes", 4 * 1024 * 1024);
        set("maxResultNodes", 100_000);
        set("maxRequestNodes", 200_000);
        set("maxDepth", 32);
        set("fetchSize", 16);
        set("driverMaxResultBufferBytes", 8 * 1024 * 1024);
    }

    public ResultBudgetProperties set(String name, long value) {
        String key = "lingye.result." + name;
        if (!previous.containsKey(key)) previous.put(key, System.getProperty(key));
        System.setProperty(key, Long.toString(value));
        return this;
    }

    @Override public void close() {
        previous.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
    }
}
