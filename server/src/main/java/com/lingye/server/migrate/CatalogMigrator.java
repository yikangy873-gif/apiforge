package com.lingye.server.migrate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

        ObjectNode normalized = ((ObjectNode) root).deepCopy();
        normalized.put("schemaVersion", 2);
        if (!normalized.has("sqlAssets")) normalized.putArray("sqlAssets");
        for (JsonNode app : normalized.path("apps")) normalizeRowVersion((ObjectNode)app, 1);
        for (JsonNode source : normalized.path("sources")) normalizeRowVersion((ObjectNode)source, Math.max(1L, source.path("configVersion").asLong(1)));
        for (JsonNode endpoint : normalized.path("endpoints")) normalizeRowVersion((ObjectNode)endpoint, 1);
        Map<String, JsonNode> sourceMap = new LinkedHashMap<>();
        for (JsonNode source : normalized.path("sources")) sourceMap.put(source.path("id").asString(), source);
        for (JsonNode item : normalized.path("endpoints")) {
            ObjectNode ep = (ObjectNode) item;
            normalizeRevision(ep);
            for (JsonNode history : ep.path("revisionHistory")) if (history.isObject()) normalizeRevision((ObjectNode) history);
            ep.put("testStatus", "untested");
            ep.putNull("testedStamp"); ep.putNull("testedAt"); ep.putNull("testedRevisionId");
            if (ep.path("published").asBoolean(false)) {
                ObjectNode snap = ep.path("publishedSnapshot").isObject() ? ((ObjectNode)ep.path("publishedSnapshot")).deepCopy() : ep.deepCopy();
                if (!snap.path("revisionId").isString() || snap.path("revisionId").asString().isBlank()) snap.put("revisionId", ep.path("publishedRevisionId").asString(ep.path("revisionId").asString()));
                if (!snap.path("stamp").isString() || snap.path("stamp").asString().isBlank()) snap.put("stamp", ep.path("publishedStamp").asString());
                if (root.path("schemaVersion").asInt(1) < 2) {
                    for (String field : List.of("successCode", "successMessage", "failureCode", "failureMessage"))
                        if (ep.has(field)) snap.set(field, ep.get(field));
                }
                if (!ep.path("publishedRevisionId").isString() || ep.path("publishedRevisionId").asString().isBlank()) ep.set("publishedRevisionId", snap.get("revisionId"));
                normalizeRevision(snap);
                JsonNode source = sourceMap.get(snap.path("datasourceId").asString());
                if (!snap.path("frozenSource").isObject() && source != null) snap.set("frozenSource", source.deepCopy());
                ep.set("publishedSnapshot", snap);
            }
        }
        try (var repository = new com.lingye.server.store.PostgresCatalogRepository(url, user, password);
             var transaction = repository.begin()) {
            ObjectNode existing = transaction.read();
            boolean empty = existing.path("apps").isEmpty() && existing.path("sources").isEmpty() && existing.path("endpoints").isEmpty() && existing.path("sqlAssets").isEmpty();
            if (!empty && !canonical(existing).equals(canonical(normalized))) throw new IllegalStateException("目标元库非空且内容不一致；拒绝覆盖，请选择空的隔离目标库");
            if (empty) transaction.save(normalized);
            ObjectNode actual = transaction.read();
            if (!canonical(actual).equals(canonical(normalized))) throw new IllegalStateException("迁移回读校验失败：" + differencePath(canonical(normalized), canonical(actual), ""));
            report.metaApps = report.dbApps = actual.path("apps").size();
            report.metaSources = report.dbSources = actual.path("sources").size();
            report.metaEndpoints = report.dbEndpoints = actual.path("endpoints").size();
            report.metaRoutes = report.dbRoutes = report.jsonPublished;
            report.ok = true;
            if (!dryRun) transaction.commit();
        }
        report.notes.add(dryRun ? "dry-run：已在目标库执行完整事务与回读校验，事务已回滚。" : "迁移完成；相同输入可重复执行，非空冲突目标不会被覆盖。");
        report.notes.add("保留草稿、发布快照和历史修订；旧测试状态需重新测试，不导入为 passed。");
        return report;
    }

    private void normalizeRowVersion(ObjectNode entity, long fallback) {
        if (!entity.has("rowVersion") || entity.path("rowVersion").isNull()) entity.put("rowVersion", fallback);
        JsonNode version = entity.path("rowVersion");
        if (!version.isIntegralNumber() || version.bigIntegerValue().signum() <= 0
                || version.bigIntegerValue().compareTo(java.math.BigInteger.valueOf(9007199254740991L)) > 0)
            throw new IllegalStateException("目录 rowVersion 超出安全整数范围");
    }

    /** Apply the same legacy defaults used by runtime loading and relational projection. */
    private void normalizeRevision(ObjectNode revision) {
        Map<String, String> defaults = Map.ofEntries(
            Map.entry("method", "POST"), Map.entry("path", "/"), Map.entry("contentType", "application/json"),
            Map.entry("sql", ""), Map.entry("responseShape", "rows"), Map.entry("responseTemplate", ""),
            Map.entry("successCode", "0000"), Map.entry("successMessage", "成功"),
            Map.entry("failureCode", "9999"), Map.entry("failureMessage", "失败"), Map.entry("responseEncoding", "legacy"));
        defaults.forEach((field, value) -> { if (!revision.has(field) || revision.path(field).isNull()) revision.put(field, value); });
        if (revision.has("workflow") && !revision.path("workflow").isObject()) revision.putObject("workflow");
        if (!revision.path("params").isArray()) revision.putArray("params");
        if (!revision.has("datasourceId")) revision.putNull("datasourceId");
        if (!revision.has("timeoutSec")) revision.put("timeoutSec", 5);
        if (!revision.has("maxReturnRows")) revision.put("maxReturnRows", 1000);
        if (!revision.has("maxAffectedRows")) revision.put("maxAffectedRows", 1);
    }

    private String differencePath(JsonNode expected, JsonNode actual, String path) {
        if (expected.equals(actual)) return "";
        if (expected.isObject() && actual.isObject()) {
            var keys = new java.util.LinkedHashSet<String>();
            expected.properties().forEach(e -> keys.add(e.getKey()));
            actual.properties().forEach(e -> keys.add(e.getKey()));
            for (String key : keys) if (!expected.path(key).equals(actual.path(key))) return differencePath(expected.path(key), actual.path(key), path + "/" + key);
        } else if (expected.isArray() && actual.isArray() && expected.size() == actual.size()) {
            for (int i = 0; i < expected.size(); i++) if (!expected.get(i).equals(actual.get(i))) return differencePath(expected.get(i), actual.get(i), path + "/" + i);
        }
        return path;
    }

    private ObjectNode canonical(ObjectNode root) {
        // JDBC bigint projection and legacy JSON can represent the same integer with
        // different Jackson node widths. Compare their JSON values, not node subclasses.
        ObjectNode copy=(ObjectNode)mapper.readTree(mapper.writeValueAsString(root));
        for(String field:List.of("apps","sources","endpoints","sqlAssets")) {
            List<JsonNode> items=list(copy.path(field));
            items.sort(java.util.Comparator.comparing(n->n.path("id").asString()));
            var array=copy.putArray(field);for(JsonNode item:items)array.add(item);
        }
        return copy;
    }

    private static List<JsonNode> list(JsonNode arr) {
        List<JsonNode> out = new ArrayList<>();
        if (arr != null && arr.isArray()) for (JsonNode n : arr) out.add(n);
        return out;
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
