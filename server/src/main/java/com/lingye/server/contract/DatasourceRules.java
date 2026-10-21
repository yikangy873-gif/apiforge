package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.PgConnections;
import com.lingye.server.datasource.SecretBox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * 数据源配置规则：请求解析与校验、实质变更判定、连接选项、配置指纹、快照复制、目录节点读取与视图。
 * 不持有状态；目录读写、加锁与审计留在 Platform。
 */
final class DatasourceRules {
    private static final Set<String> OPTION_KEYS = Set.of("sslmode", "connectTimeout", "socketTimeout", "ApplicationName", "tcpKeepAlive");

    private DatasourceRules() {}

    /** 校验后的待保存配置；口令为明文，仅在内存中使用。 */
    record Draft(String name, String dbType, String host, int port, String database, String schema, String username, String password, String options) {}

    /** 缺省字段沿用当前配置；未给出口令时沿用已保存口令。 */
    static Draft draft(JsonNode body, Platform.Source current, SecretBox secrets) {
        String name = Platform.requiredName(body, "数据源名称");
        String dbType = body.path("dbType").asString("postgresql").trim().toLowerCase();
        if (!dbType.equals("postgresql")) throw RuleException.bad("这一版只接 PostgreSQL", "dbType");
        String host = body.path("host").asString(current == null ? "" : current.host).trim();
        int port = body.path("port").isNumber() ? body.path("port").asInt() : current == null ? 5432 : current.port;
        String database = body.path("database").asString(current == null ? "" : current.database).trim();
        String schema = body.path("schema").asString(current == null ? "public" : current.schema).trim();
        String username = body.path("username").asString(current == null ? "" : current.username).trim();
        boolean passwordGiven = body.path("password").isString() && !body.path("password").asString().isEmpty();
        String password = passwordGiven ? body.path("password").asString() : current == null ? "" : secrets.decrypt(current.passwordCipher);
        if (password.isBlank()) throw RuleException.bad("口令不能为空", "password");
        String options = body.path("options").isString() || body.path("options").isMissingNode() || body.path("options").isNull() ? body.path("options").asString("") : throwOptions();
        PgConnections.requireSafe(host, port, database, schema, username);
        parseOptions(options);
        return new Draft(name, dbType, host, port, database, schema, username, password, options.trim());
    }

    private static String throwOptions() { throw RuleException.bad("选项要写成 key=value", "options"); }

    /** 连接参数（含口令）是否实质变化；名称变化不算。 */
    static boolean changed(Platform.Source source, Draft draft, SecretBox secrets) {
        boolean passwordSame = draft.password().equals(secrets.decrypt(source.passwordCipher));
        return !source.host.equals(draft.host()) || source.port != draft.port() || !source.database.equals(draft.database())
                || !source.schema.equals(draft.schema()) || !source.username.equals(draft.username())
                || !source.options.equals(draft.options()) || !source.dbType.equals(draft.dbType()) || !passwordSame;
    }

    static Map<String, String> parseOptions(String raw) {
        Map<String, String> options = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return options;
        for (String part : raw.split("[,;\\n]")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            if (eq <= 0) throw RuleException.bad("选项要写成 key=value", "options");
            String key = item.substring(0, eq).trim();
            String value = item.substring(eq + 1).trim();
            if (!OPTION_KEYS.contains(key)) throw RuleException.bad("不接受这个连接选项", "options");
            options.put(key, value);
        }
        return options;
    }

    /** 连接配置指纹（含口令），用于把连接测试证明对应到具体配置。 */
    static String fingerprint(Draft draft) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String material = String.join("\n", draft.dbType(), draft.host(), String.valueOf(draft.port()), draft.database(),
                    draft.schema(), draft.username(), draft.password(), draft.options());
            return Base64.getEncoder().encodeToString(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 与目录中对象脱钩的副本，修改失败可整体回退。 */
    static Platform.Source copy(Platform.Source current) {
        Platform.Source copy = new Platform.Source(current.id, current.name, current.dbType, current.host, current.port, current.database,
                current.schema, current.username, current.options, current.status, current.connectedAt, current.createdAt, current.updatedAt);
        copy.passwordCipher = current.passwordCipher;
        copy.configVersion = current.configVersion;
        copy.rowVersion = current.rowVersion;
        copy.forceStale = current.forceStale;
        copy.invalidatedAt = current.invalidatedAt;
        return copy;
    }

    static Platform.Source fromNode(JsonNode node) {
        Platform.Source source = new Platform.Source(node.path("id").asString(), node.path("name").asString(), node.path("dbType").asString(),
                node.path("host").asString(), node.path("port").asInt(), node.path("database").asString(), node.path("schema").asString(),
                node.path("username").asString(), node.path("options").asString(""), node.path("status").asString(),
                node.path("connectedAt").isNull() ? null : node.path("connectedAt").asString(), node.path("createdAt").asString(), node.path("updatedAt").asString());
        source.passwordCipher = node.path("passwordCipher").asString();
        source.forceStale = node.path("forceStale").asBoolean(false);
        source.configVersion = node.path("configVersion").asLong(1);
        source.rowVersion = Platform.storedRowVersion(node, source.configVersion);
        source.invalidatedAt = node.path("invalidatedAt").isNull() || node.path("invalidatedAt").asString().isBlank() ? null : Instant.parse(node.path("invalidatedAt").asString());
        return source;
    }

    /** 管理接口视图：不含口令与密文。 */
    static Map<String, Object> view(Platform.Source source, List<Map<String, Object>> references) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("rowVersion", source.rowVersion);
        view.put("id", source.id); view.put("name", source.name); view.put("dbType", source.dbType);
        view.put("host", source.host); view.put("port", source.port); view.put("database", source.database);
        view.put("schema", source.schema); view.put("username", source.username); view.put("options", source.options);
        view.put("status", source.status); view.put("connectedAt", source.connectedAt); view.put("references", references);
        view.put("createdAt", source.createdAt); view.put("updatedAt", source.updatedAt);
        return view;
    }
}
