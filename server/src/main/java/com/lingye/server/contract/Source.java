package com.lingye.server.contract;

import java.time.Instant;

/** 数据源配置（口令只以密文保存）。status/configVersion 等反映连接验证与配置变更。 */
public final class Source {
    public final String id; public String name; public String dbType; public String host; public int port; public String database; public String schema; public String username; public String options; public long configVersion = 1; public long rowVersion = 1L; public String passwordCipher = ""; public String status = "untested"; public boolean forceStale; public Instant invalidatedAt; public String connectedAt; public final String createdAt; public String updatedAt;
    Source(String id, DatasourceRules.Draft draft, String now) { this(id, draft.name(), draft.dbType(), draft.host(), draft.port(), draft.database(), draft.schema(), draft.username(), draft.options(), "untested", null, now, now); }
    Source(String id, String name, String dbType, String host, int port, String database, String schema, String username, String options, String status, String connectedAt, String createdAt, String updatedAt) { this.id = id; this.name = name; this.dbType = dbType; this.host = host; this.port = port; this.database = database; this.schema = schema; this.username = username; this.options = options; this.status = status; this.connectedAt = connectedAt; this.createdAt = createdAt; this.updatedAt = updatedAt; }
}
