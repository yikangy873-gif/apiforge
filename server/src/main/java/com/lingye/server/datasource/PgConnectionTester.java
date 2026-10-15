package com.lingye.server.datasource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** 连上即成功。只执行 SELECT 1，不扫描目录、表或字段。 */
public final class PgConnectionTester implements ConnectionTester {
    @Override
    public Probe test(Request request) {
        var options = new java.util.HashMap<String, String>();
        if (request.options() != null) options.putAll(request.options());
        options.put("connectTimeout", "3");
        options.put("loginTimeout", "3");
        options.put("socketTimeout", "4");
        options.put("cancelSignalTimeout", "1");
        try (Connection connection = PgConnections.open(request.host(), request.port(), request.database(), request.username(), request.password(), options)) {
            connection.setNetworkTimeout(Runnable::run, 4000);
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(3);
                statement.execute("SELECT 1");
            }
            var meta = connection.getMetaData();
            String product = meta.getDatabaseProductName() == null ? "" : meta.getDatabaseProductName();
            if (!product.toLowerCase().contains("postgresql")) return Probe.fail("只支持 PostgreSQL");
            int major = meta.getDatabaseMajorVersion();
            String version = meta.getDatabaseProductVersion();
            if (major < 12) return Probe.fail("数据库版本 " + version + " 低于 PostgreSQL 12");
            return Probe.ok(version, major, true);
        } catch (SQLException e) {
            return Probe.fail(PgConnections.redact(e.getMessage(), request.password()));
        }
    }
}
