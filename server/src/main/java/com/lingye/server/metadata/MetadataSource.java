package com.lingye.server.metadata;

import java.util.Map;

/** Backend-only connection snapshot. Never return this object from an API. */
public record MetadataSource(String id, long revision, String host, int port, String database,
                             String schema, String username, String password, Map<String, String> options) {
    public MetadataSource { options = options == null ? Map.of() : Map.copyOf(options); }
    @Override public String toString() { return "MetadataSource[id=" + id + ", revision=" + revision + "]"; }
}
