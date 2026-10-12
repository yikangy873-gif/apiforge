package com.lingye.server.datasource;

import com.lingye.server.RuleException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

public final class PgConnections {
    private PgConnections() {}

    public static String jdbcUrl(String host, int port, String database, Map<String, String> options) {
        StringBuilder url = new StringBuilder();
        url.append("jdbc:postgresql://").append(host).append(':').append(port).append('/').append(database);
        if (options != null && !options.isEmpty()) {
            url.append('?');
            boolean first = true;
            for (var entry : new TreeMap<>(options).entrySet()) {
                if (!first) url.append('&');
                first = false;
                url.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
                url.append('=');
                url.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
        }
        return url.toString();
    }

    public static Connection open(String host, int port, String database, String username, String password, Map<String, String> options) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", options != null && options.containsKey("connectTimeout") ? options.get("connectTimeout") : "5");
        properties.setProperty("ApplicationName", "lingye-server");
        // 密码只放在 Properties，不放进 URL。
        return DriverManager.getConnection(jdbcUrl(host, port, database, options), properties);
    }

    public static String redact(String message, String password) {
        if (message == null || message.isBlank()) return "连接失败";
        String redacted = message;
        if (password != null && !password.isEmpty()) redacted = redacted.replace(password, "***");
        redacted = redacted.replaceAll("(?i)(password=)[^\\s&]+", "$1***");
        redacted = redacted.replaceAll("://([^:/\\s]+):([^@\\s]+)@", "://$1:***@");
        return redacted;
    }

    public static void requireSafe(String host, int port, String database, String schema, String username) {
        if (host == null || host.isBlank() || host.chars().anyMatch(ch -> Character.isWhitespace(ch) || "/?#@:\\".indexOf(ch) >= 0)) {
            throw RuleException.bad("地址不合法");
        }
        if (port < 1 || port > 65535) throw RuleException.bad("端口不合法");
        if (database == null || !database.matches("[A-Za-z_][A-Za-z0-9_]*")) throw RuleException.bad("数据库名称不合法");
        if (schema == null || !schema.matches("[A-Za-z_][A-Za-z0-9_]*")) throw RuleException.bad("Schema 不合法");
        if (username == null || !username.matches("[A-Za-z_][A-Za-z0-9_]*")) throw RuleException.bad("用户名不合法");
    }
}
