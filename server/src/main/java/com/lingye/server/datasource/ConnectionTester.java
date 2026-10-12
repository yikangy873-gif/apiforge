package com.lingye.server.datasource;

import java.util.Map;

public interface ConnectionTester {
    Probe test(Request request);

    record Request(String host, int port, String database, String schema, String username, String password, Map<String, String> options) {}

    record Probe(boolean ok, String error, String version, int major, boolean live) {
        public static Probe fail(String error) { return new Probe(false, error, null, 0, false); }
        public static Probe ok(String version, int major, boolean live) { return new Probe(true, null, version, major, live); }
    }
}
