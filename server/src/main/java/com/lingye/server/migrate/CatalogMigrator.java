package com.lingye.server.migrate;

import com.lingye.server.datasource.CredentialStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * JSON contract-catalog → lingye_meta 迁移。
 * 旧 testStatus=passed <b>不会</b>写成已验证 test_run（需重测）。
 *
 * 用法：
 *   java ... CatalogMigrator --data DIR --url JDBC --user U --password-env LINGYE_META_PASSWORD [--dry-run] [--report PATH]
 */
public final class CatalogMigrator {
    private final ObjectMapper mapper = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parse(args);
        Path dataDir = Path.of(required(opts, "data"));
        String url = required(opts, "url");
        String user = required(opts, "user");
        String passEnv = opts.getOrDefault("password-env", "LINGYE_META_PASSWORD");
        String password = System.getenv(passEnv);
        if (password == null || password.isBlank()) {
            System.err.println("缺少环境变量 " + passEnv + "（勿把口令写进命令行或文档）");
            System.exit(2);
        }
        boolean dryRun = opts.containsKey("dry-run");
        Path reportPath = Path.of(opts.getOrDefault("report", dataDir.resolve("../docs/改造/reports/migrate-" + (dryRun ? "dryrun" : "apply") + ".md").normalize().toString()));

        CatalogMigrator migrator = new CatalogMigrator();
        Report report = migrator.run(dataDir, url, user, password, dryRun);
        Files.createDirectories(reportPath.getParent());
        Files.writeString(reportPath, report.toMarkdown());
        System.out.println(report.summaryLine());
        System.out.println("report=" + reportPath.toAbsolutePath());
        if (!report.ok) System.exit(1);
    }

    public Report run(Path dataDir, String url, String user, String password, boolean dryRun) throws Exception {
        Path catalog = dataDir.resolve("contract-catalog.json");
        if (!Files.exists(catalog)) throw new IllegalStateException("缺少 " + catalog);
        JsonNode root = mapper.readTree(Files.readString(catalog));
        Report report = new Report(dryRun);
        report.catalogPath = catalog.toAbsolutePath().toString();

        List<JsonNode> apps = list(root.path("apps"));
        List<JsonNode> sources = list(root.path("sources"));
        List<JsonNode> endpoints = list(root.path("endpoints"));
        report.jsonApps = apps.size();
        report.jsonSources = sources.size();
        report.jsonEndpoints = endpoints.size();
        report.jsonPublished = (int) endpoints.stream().filter(n -> n.path("published").asBoolean(false)).count();
        for (JsonNode ep : endpoints) {
            if ("passed".equals(ep.path("testStatus").asString(""))) {
                report.formerPassed.add(ep.path("name").asString() + " (" + ep.path("id").asString() + ")");
            }
        }

        if (dryRun) {
            report.ok = true;
            report.notes.add("dry-run：未写库。旧 testStatus=passed 共 " + report.formerPassed.size() + " 条，迁移后需按新修订重测，不会自动 verified。");
            return report;
        }

        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            conn.setAutoCommit(false);
            try {
                clearMeta(conn);
                Map<String, UUID> sourceIds = new LinkedHashMap<>();
                for (JsonNode src : sources) {
                    UUID dsId = uuid(src.path("id").asString());
                    sourceIds.put(src.path("id").asString(), dsId);
                    UUID credId = UUID.randomUUID();
                    String secretRef = CredentialStore.FILE_REF_PREFIX + "source:" + dsId;
                    exec(conn, "INSERT INTO ly_credential(id, kind, name, secret_ref) VALUES (?,?,?,?)",
                            credId, "db_password", "ds-" + dsId, secretRef);
                    // 密文仍留在 catalog / SecretBox；写旁路文件供运维定位（非明文）
                    Path cipherFile = dataDir.resolve("credentials");
                    Files.createDirectories(cipherFile);
                    Files.writeString(cipherFile.resolve(dsId + ".cipher"), src.path("passwordCipher").asString(""));

                    exec(conn, "INSERT INTO ly_datasource(id, name, db_type, row_version) VALUES (?,?,?,1)",
                            dsId, src.path("name").asString(), src.path("dbType").asString("postgresql"));
                    UUID revId = UUID.randomUUID();
                    exec(conn, """
                            INSERT INTO ly_datasource_revision(id, datasource_id, revision_no, host, port, database_name, schema_name, username, options, credential_id, status, tested_at)
                            VALUES (?,?,1,?,?,?,?,?,?,?,?,?)
                            """,
                            revId, dsId,
                            src.path("host").asString(), src.path("port").asInt(5432),
                            src.path("database").asString(), src.path("schema").asString("public"),
                            src.path("username").asString(), src.path("options").asString(""),
                            credId, src.path("status").asString("untested"),
                            src.path("connectedAt").isNull() || src.path("connectedAt").asString().isBlank() ? null : Timestamp.from(Instant.now()));
                    exec(conn, "INSERT INTO ly_datasource_active(datasource_id, revision_id) VALUES (?,?)", dsId, revId);
                    report.metaSources++;
                }

                Map<String, UUID> appIds = new LinkedHashMap<>();
                for (JsonNode app : apps) {
                    UUID id = uuid(app.path("id").asString());
                    appIds.put(app.path("id").asString(), id);
                    exec(conn, "INSERT INTO ly_app(id, name, code, row_version) VALUES (?,?,?,1)",
                            id, app.path("name").asString(), app.path("code").asString());
                    report.metaApps++;
                }

                for (JsonNode ep : endpoints) {
                    UUID epId = uuid(ep.path("id").asString());
                    UUID appId = appIds.get(ep.path("appId").asString());
                    if (appId == null) throw new IllegalStateException("endpoint 缺少 app: " + epId);
                    exec(conn, "INSERT INTO ly_endpoint(id, app_id, name, row_version) VALUES (?,?,?,1)",
                            epId, appId, ep.path("name").asString());
                    UUID revId = UUID.randomUUID();
                    String fingerprint = fingerprint(ep);
                    String dsIdRaw = ep.path("datasourceId").isNull() ? null : ep.path("datasourceId").asString(null);
                    UUID dsId = dsIdRaw == null || dsIdRaw.isBlank() ? null : sourceIds.get(dsIdRaw);
                    String paramsJson = mapper.writeValueAsString(ep.path("params"));
                    exec(conn, """
                            INSERT INTO ly_endpoint_revision(
                              id, endpoint_id, revision_no, method, path, content_type, sql_text, params_json,
                              response_shape, response_template, success_code, success_message, failure_code, failure_message,
                              datasource_id, timeout_sec, max_return_rows, max_affected_rows, config_fingerprint)
                            VALUES (?,?,1,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?,?,?)
                            """,
                            revId, epId,
                            ep.path("method").asString("POST"), ep.path("path").asString("/"),
                            ep.path("contentType").asString("application/json"),
                            ep.path("sql").asString(""), paramsJson,
                            ep.path("responseShape").asString("rows"),
                            ep.path("responseTemplate").asString(""),
                            ep.path("successCode").asString("0000"), ep.path("successMessage").asString("成功"),
                            ep.path("failureCode").asString("9999"), ep.path("failureMessage").asString("失败"),
                            dsId,
                            ep.path("timeoutSec").asInt(5), ep.path("maxReturnRows").asInt(1000), ep.path("maxAffectedRows").asInt(1),
                            fingerprint);
                    exec(conn, "INSERT INTO ly_endpoint_draft(endpoint_id, revision_id, row_version) VALUES (?,?,1)", epId, revId);
                    report.metaEndpoints++;

                    if (ep.path("published").asBoolean(false)) {
                        // 迁移占位 test_run：outcome 非 passed，发布门禁不得当作已验证
                        UUID testRunId = UUID.randomUUID();
                        exec(conn, """
                                INSERT INTO ly_test_run(id, revision_id, outcome, transaction_status, committed, rolled_back, message)
                                VALUES (?,?,?,?,false,false,?)
                                """,
                                testRunId, revId, "migrated_needs_retest", "unknown",
                                "从旧 catalog 迁移：旧 testStatus 不得自动视为已验证，请重测后再发布。");
                        UUID releaseId = UUID.randomUUID();
                        ObjectNode snap = buildSnapshot(ep, revId, fingerprint);
                        CredentialStore.assertNoPlainInSnapshot(snap.toString());
                        exec(conn, """
                                INSERT INTO ly_release(id, endpoint_id, revision_id, test_run_id, action, result, block_reasons)
                                VALUES (?,?,?,?, 'publish', 'success', '[]'::jsonb)
                                """,
                                releaseId, epId, revId, testRunId);
                        String appCode = findAppCode(apps, ep.path("appId").asString());
                        exec(conn, """
                                INSERT INTO ly_active_route(id, app_id, app_code, method, path_normalized, endpoint_id, release_id, revision_id, snapshot_json)
                                VALUES (?,?,?,?,?,?,?,?,?::jsonb)
                                """,
                                UUID.randomUUID(), appId, appCode,
                                ep.path("method").asString("POST"), ep.path("path").asString("/"),
                                epId, releaseId, revId, mapper.writeValueAsString(snap));
                        report.metaRoutes++;
                        report.notes.add("已发布路由保留（需重测）：" + ep.path("name").asString());
                    }
                }

                conn.commit();
                verify(conn, report);
                report.ok = report.metaApps == report.jsonApps
                        && report.metaSources == report.jsonSources
                        && report.metaEndpoints == report.jsonEndpoints
                        && report.metaRoutes == report.jsonPublished;
            } catch (Exception e) {
                conn.rollback();
                report.ok = false;
                report.notes.add("失败已回滚：" + e.getMessage());
                throw e;
            }
        }
        report.notes.add("旧 testStatus=passed 共 " + report.formerPassed.size() + " 条未导入为 verified；请按修订重测。");
        return report;
    }

    private void verify(Connection conn, Report report) throws Exception {
        report.dbApps = count(conn, "SELECT count(*) FROM ly_app");
        report.dbSources = count(conn, "SELECT count(*) FROM ly_datasource");
        report.dbEndpoints = count(conn, "SELECT count(*) FROM ly_endpoint");
        report.dbRoutes = count(conn, "SELECT count(*) FROM ly_active_route");
        report.dbPassedTests = count(conn, "SELECT count(*) FROM ly_test_run WHERE outcome = 'passed'");
        if (report.dbPassedTests != 0) {
            report.notes.add("警告：出现 outcome=passed 的 test_run，迁移不应自动产生");
            report.ok = false;
        }
    }

    private static void clearMeta(Connection conn) throws Exception {
        // 仅清空业务配置表，保留 flyway_schema_history
        String[] tables = {
                "ly_invoke_log", "ly_audit_log", "ly_active_route", "ly_release", "ly_test_run",
                "ly_endpoint_draft", "ly_endpoint_revision", "ly_endpoint",
                "ly_datasource_active", "ly_datasource_revision", "ly_datasource",
                "ly_credential", "ly_app_acl", "ly_principal", "ly_app"
        };
        for (String table : tables) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM " + table)) {
                ps.executeUpdate();
            }
        }
    }

    private ObjectNode buildSnapshot(JsonNode ep, UUID revId, String fingerprint) {
        ObjectNode snap = mapper.createObjectNode();
        snap.put("revisionId", revId.toString());
        snap.put("stamp", fingerprint);
        snap.put("method", ep.path("method").asString("POST"));
        snap.put("path", ep.path("path").asString("/"));
        snap.put("sql", ep.path("sql").asString(""));
        snap.set("params", ep.path("params"));
        snap.put("datasourceId", ep.path("datasourceId").asString(""));
        snap.put("timeoutSec", ep.path("timeoutSec").asInt(5));
        snap.put("maxReturnRows", ep.path("maxReturnRows").asInt(1000));
        snap.put("maxAffectedRows", ep.path("maxAffectedRows").asInt(1));
        snap.put("responseShape", ep.path("responseShape").asString("rows"));
        snap.put("responseTemplate", ep.path("responseTemplate").asString(""));
        snap.put("successCode", ep.path("successCode").asString("0000"));
        snap.put("failureCode", ep.path("failureCode").asString("9999"));
        return snap;
    }

    private static String findAppCode(List<JsonNode> apps, String appId) {
        for (JsonNode app : apps) {
            if (appId.equals(app.path("id").asString())) return app.path("code").asString();
        }
        throw new IllegalStateException("app not found: " + appId);
    }

    private static String fingerprint(JsonNode ep) throws Exception {
        String blob = String.join("\n",
                ep.path("method").asString(),
                ep.path("path").asString(),
                ep.path("sql").asString(),
                String.valueOf(ep.path("timeoutSec").asInt()),
                String.valueOf(ep.path("maxReturnRows").asInt()),
                String.valueOf(ep.path("maxAffectedRows").asInt()),
                ep.path("jsonExample").asString(""),
                ep.path("datasourceId").asString(""),
                ep.path("params").toString());
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return Base64.getEncoder().encodeToString(digest.digest(blob.getBytes(StandardCharsets.UTF_8)));
    }

    private static List<JsonNode> list(JsonNode arr) {
        List<JsonNode> out = new ArrayList<>();
        if (arr != null && arr.isArray()) for (JsonNode n : arr) out.add(n);
        return out;
    }

    private static UUID uuid(String raw) {
        return UUID.fromString(raw);
    }

    private static int count(Connection conn, String sql) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void exec(Connection conn, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                Object v = args[i];
                if (v == null) ps.setObject(i + 1, null);
                else if (v instanceof UUID u) ps.setObject(i + 1, u);
                else if (v instanceof Integer n) ps.setInt(i + 1, n);
                else if (v instanceof Timestamp ts) ps.setTimestamp(i + 1, ts);
                else ps.setString(i + 1, String.valueOf(v));
            }
            ps.executeUpdate();
        }
    }

    private static String required(Map<String, String> opts, String key) {
        String v = opts.get(key);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("缺少 --" + key);
        return v;
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) continue;
            String key = a.substring(2);
            if ("dry-run".equals(key)) {
                opts.put(key, "true");
                continue;
            }
            if (i + 1 >= args.length) throw new IllegalArgumentException("缺少值：" + a);
            opts.put(key, args[++i]);
        }
        return opts;
    }

    public static final class Report {
        public final boolean dryRun;
        public boolean ok;
        public String catalogPath;
        public int jsonApps, jsonSources, jsonEndpoints, jsonPublished;
        public int metaApps, metaSources, metaEndpoints, metaRoutes;
        public int dbApps, dbSources, dbEndpoints, dbRoutes, dbPassedTests;
        public final List<String> formerPassed = new ArrayList<>();
        public final List<String> notes = new ArrayList<>();

        Report(boolean dryRun) { this.dryRun = dryRun; }

        String summaryLine() {
            return (ok ? "OK" : "FAIL") + " dryRun=" + dryRun
                    + " apps=" + jsonApps + "/" + (dryRun ? "-" : dbApps)
                    + " sources=" + jsonSources + "/" + (dryRun ? "-" : dbSources)
                    + " endpoints=" + jsonEndpoints + "/" + (dryRun ? "-" : dbEndpoints)
                    + " routes=" + jsonPublished + "/" + (dryRun ? "-" : dbRoutes)
                    + " passedTestsImported=" + (dryRun ? "n/a" : dbPassedTests);
        }

        String toMarkdown() {
            StringBuilder sb = new StringBuilder();
            sb.append("# JSON→元库迁移核对报告\n\n");
            sb.append("- 时间：").append(Instant.now()).append("（UTC；请按 Asia/Taipei 阅读）\n");
            sb.append("- dry-run：").append(dryRun).append('\n');
            sb.append("- 结果：").append(ok ? "通过" : "失败").append('\n');
            sb.append("- catalog：`").append(catalogPath).append("`\n\n");
            sb.append("## 计数\n\n");
            sb.append("| 项 | JSON | 元库 |\n| --- | --- | --- |\n");
            sb.append("| 应用 | ").append(jsonApps).append(" | ").append(dryRun ? "-" : dbApps).append(" |\n");
            sb.append("| 数据源 | ").append(jsonSources).append(" | ").append(dryRun ? "-" : dbSources).append(" |\n");
            sb.append("| 接口 | ").append(jsonEndpoints).append(" | ").append(dryRun ? "-" : dbEndpoints).append(" |\n");
            sb.append("| 已发布路由 | ").append(jsonPublished).append(" | ").append(dryRun ? "-" : dbRoutes).append(" |\n");
            sb.append("| outcome=passed 的 test_run | （不导入） | ").append(dryRun ? "-" : dbPassedTests).append(" |\n\n");
            sb.append("## 曾标记 passed 的接口（需重测）\n\n");
            if (formerPassed.isEmpty()) sb.append("（无）\n");
            else for (String line : formerPassed) sb.append("- ").append(line).append('\n');
            sb.append("\n## 备注\n\n");
            for (String n : notes) sb.append("- ").append(n).append('\n');
            return sb.toString();
        }
    }
}
