package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.workflow.WorkflowEngine;
import com.lingye.server.sqlasset.SqlAssetLibrary;
import com.lingye.server.datasource.AuditLog;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.engine.RequestPath;
import com.lingye.server.engine.TransactionStatus;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.PgConnections;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.ExecutionReport;
import com.lingye.server.sql.ResultSelector;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.sql.SqlText;
import com.lingye.server.sql.SqlAnalysis;
import com.lingye.server.sql.ParameterPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Set;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 页面实际调用的目录。连接口令只进密文，任何查询视图都不带 password。
 */
public final class Platform implements AutoCloseable {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_\\-]{1,40}");
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9/_\\-]{0,120}");
    private static final TypeReference<LinkedHashMap<String, Object>> OBJECT_MAP = new TypeReference<>() {};

    private final com.lingye.server.store.CatalogRepository repository;
    private com.lingye.server.store.CatalogRepository.Session catalogSession;
    private ObjectNode catalogExtras;
    private final com.lingye.server.datasource.HikariBusinessDataSourcePool.SimpleRegistry pools = new com.lingye.server.datasource.HikariBusinessDataSourcePool.SimpleRegistry();
    private final Path file;
    private final SecretBox secrets;
    private final AuditLog audit;
    private final ConnectionTester connections;
    private final VersionRegistry versions;
    private final SessionOpener sessions;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResponseRenderer renderer = new ResponseRenderer(mapper);
    private final List<App> apps = new ArrayList<>();
    private final List<Source> sources = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final List<Proof> proofs = new ArrayList<>();
    private final Path dataDir;
    private final Path callsFile;
    private final Path errorLog;
    private final int callLogMax;
    private final List<Map<String, Object>> openCalls = new ArrayList<>();
    private int listenPort = 18080;
    private Platform callOwner;

    public Platform(Path dataDir, ConnectionTester connections, VersionRegistry versions, SessionOpener sessions) {
        this(dataDir, connections, versions, sessions, null);
    }

    public Platform(Path dataDir, ConnectionTester connections, VersionRegistry versions, SessionOpener sessions, com.lingye.server.store.CatalogRepository repository) {
        this.repository = repository;
        try {
            Files.createDirectories(dataDir);
            this.dataDir = dataDir;
            this.file = dataDir.resolve("contract-catalog.json");
            this.callsFile = dataDir.resolve("open-calls.json");
            this.errorLog = dataDir.resolve("error.log");
            this.callLogMax = callLogMaxFromEnv();
            this.secrets = SecretBox.load(dataDir);
            this.audit = new AuditLog();
            this.connections = connections;
            this.versions = versions;
            this.sessions = sessions == null ? this::openPooled : sessions;
            if (repository == null) load();
            else try (var transaction = repository.begin()) { loadRoot(transaction.read()); transaction.commit(); }
            loadCalls();
        } catch (RuleException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("无法打开目录", e);
        }
    }

    public static Platform open(Path dataDir) {
        if ("postgres".equalsIgnoreCase(System.getenv("LINGYE_CATALOG_MODE"))) {
            return openPostgres(dataDir, requiredEnv("LINGYE_META_URL"), requiredEnv("LINGYE_META_USER"), requiredEnv("LINGYE_META_PASSWORD"));
        }
        return new Platform(dataDir, new PgConnectionTester(), new VersionRegistry(dataDir.resolve("tested-versions.json")), null);
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少环境变量 " + name);
        return value;
    }

    public static Platform openPostgres(Path dataDir, String url, String user, String password) {
        return new Platform(dataDir, new PgConnectionTester(), new VersionRegistry(dataDir.resolve("tested-versions.json")), null,
                new com.lingye.server.store.PostgresCatalogRepository(url, user, password));
    }

    @Override public void close() { pools.closeAll(); }

    private <T> T catalogOperation(java.util.function.Supplier<T> action) {
        if (repository == null) return action.get();
        synchronized (this) {
        if (catalogSession != null) return action.get();
        try (var transaction = repository.begin()) {
            catalogSession = transaction;
            loadRoot(transaction.read());
            T result = action.get();
            transaction.commit();
            return result;
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("无法读取元库", e); }
        finally { catalogSession = null; }
        }
    }

    /** Business execution uses a detached request snapshot; no metadata lock is held while SQL runs. */
    private <T> T executionOperation(java.util.function.Function<Platform,T> action) {
        if (repository == null) return action.apply(this);
        Platform request = new Platform(dataDir, connections, versions, sessions, repository);
        request.listenPort = listenPort;
        request.callOwner = callOwner == null ? this : callOwner;
        return action.apply(request);
    }

    private SqlSession openPooled(Source source, SecretBox secrets, int timeoutSec) {
        String password = secrets.decrypt(source.passwordCipher);
        try {
            PgConnections.requireSafe(source.host, source.port, source.database, source.schema, source.username);
            var config = new com.lingye.server.datasource.BusinessDataSourcePool.PoolConfig(
                PgConnections.jdbcUrl(source.host, source.port, source.database, parseOptions(source.options)),
                source.username, password, source.schema, 8, 0, Math.min(5000L, timeoutSec * 1000L));
            return new JdbcSqlSession(pools.getOrCreate(source.id + "@" + source.configVersion, config).borrow(), source.schema);
        } catch (Exception e) {
            throw RuleException.coded(503, "数据库连接失败：" + PgConnections.redact(e.getMessage(), password));
        }
    }

    /** 实际监听端口，供 callUrl 使用；ContractServer.start 绑定后写入。 */
    public void setListenPort(int listenPort) {
        this.listenPort = listenPort;
    }

    public interface SessionOpener {
        SqlSession open(Source source, SecretBox secrets, int timeoutSec);
    }

    private static int callLogMaxFromEnv() {
        String raw = System.getenv("LINGYE_CALL_LOG_MAX");
        if (raw == null || raw.isBlank()) return 1000;
        try {
            int value = Integer.parseInt(raw.trim());
            return value < 1 ? 1000 : Math.min(value, 100_000);
        } catch (NumberFormatException e) {
            return 1000;
        }
    }

    private void loadCalls() {
        try {
            if (!Files.exists(callsFile)) return;
            JsonNode root = mapper.readTree(Files.readString(callsFile));
            if (!root.isArray()) return;
            for (JsonNode node : root) {
                if (!node.isObject()) continue;
                Map<String, Object> row = mapper.convertValue(node, OBJECT_MAP);
                openCalls.add(row);
            }
        } catch (Exception ignored) {
        }
    }

    private void saveCalls() {
        try {
            Files.writeString(callsFile, mapper.writeValueAsString(openCalls));
        } catch (Exception ignored) {
        }
    }

    private synchronized void recordOpenCall(App app, Endpoint endpoint, String clientAddress, Map<String, Object> requestParams, String outcome, String resultCode, int httpStatus, long durationMs, Integer rowCount, String errorMessage, String errorId) {
        if (callOwner != null) {
            callOwner.recordOpenCall(app, endpoint, clientAddress, requestParams, outcome, resultCode, httpStatus, durationMs, rowCount, errorMessage, errorId);
            return;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id());
        row.put("at", now());
        row.put("appId", app == null ? null : app.id);
        row.put("appCode", app == null ? null : app.code);
        row.put("endpointId", endpoint == null ? null : endpoint.id);
        row.put("endpointName", endpoint == null ? null : endpoint.name);
        row.put("method", endpoint == null ? null : endpoint.method);
        row.put("path", endpoint == null ? null : endpoint.path);
        row.put("clientAddress", clientAddress == null ? "" : clientAddress);
        row.put("requestParams", requestParams == null ? Map.of() : requestParams);
        row.put("outcome", outcome);
        row.put("resultCode", resultCode);
        row.put("httpStatus", httpStatus);
        row.put("durationMs", durationMs);
        row.put("rowCount", rowCount);
        row.put("errorMessage", errorMessage);
        row.put("errorId", errorId);
        row.put("test", false);
        openCalls.add(0, row);
        while (openCalls.size() > callLogMax) openCalls.remove(openCalls.size() - 1);
        saveCalls();
    }

    private Map<String, Object> listCallsLocal(String appId, String endpointId, int limit, int offset) {
        requireEndpoint(appId, endpointId);
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        int safeOffset = Math.max(0, offset);
        List<Map<String, Object>> matched = new ArrayList<>();
        synchronized (this) {
            for (Map<String, Object> row : openCalls) {
                if (!endpointId.equals(String.valueOf(row.get("endpointId")))) continue;
                if (!appId.equals(String.valueOf(row.get("appId")))) continue;
                matched.add(row);
            }
        }
        int total = matched.size();
        List<Map<String, Object>> items = safeOffset >= total ? List.of() : matched.subList(safeOffset, Math.min(total, safeOffset + safeLimit));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", total);
        body.put("items", items);
        return body;
    }

    static Map<String, Object> maskParams(Map<String, Object> payload) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (payload == null) return out;
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey();
            String lower = key.toLowerCase();
            if (lower.contains("password") || lower.contains("pwd") || lower.contains("token") || lower.contains("secret")) {
                out.put(key, "***");
            } else {
                out.put(key, entry.getValue());
            }
        }
        return out;
    }


    private static int countOf(ExecutionReport report, List<Map<String, Object>> rows) {
        if (rows != null && !rows.isEmpty()) return rows.size();
        int affected = 0;
        boolean any = false;
        for (ExecutionReport.Step step : report.steps()) {
            if (step.affected() != null) {
                any = true;
                affected += step.affected();
            }
        }
        return any ? affected : 0;
    }

    private static String resultCodeOf(Object presented, boolean success, Endpoint endpoint) {
        if (presented instanceof ObjectNode object && object.has("code") && !object.path("code").isNull()) {
            return object.path("code").asString();
        }
        return success ? shown(endpoint.successCode, "0000") : shown(endpoint.failureCode, "9999");
    }

    private void note(String action, String name, String status) {
        String line = action + " " + name + " " + status;
        audit.add(line);
        try {
            Files.writeString(file.getParent().resolve("audit.log"), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 审计写失败不影响本次请求，也不把口令补进去
        }
    }

    private List<Map<String, Object>> listAppsLocal() { return apps.stream().map(this::appView).toList(); }
    private Map<String, Object> getAppLocal(String id) { return appView(requireApp(id)); }

    private Map<String, Object> createAppLocal(JsonNode body) {
        String name = requiredName(body, "应用名称");
        String code = requiredCode(body, null);
        App app = new App(id(), name, code, now());
        apps.add(app);
        note("app.create", name, "created");
        save();
        return appView(app);
    }

    private Map<String, Object> updateAppLocal(String id, JsonNode body) {
        App app = requireApp(id);
        app.name = requiredName(body, "应用名称");
        app.code = requiredCode(body, id);
        app.updatedAt = now();
        note("app.update", app.name, "updated");
        save();
        return appView(app);
    }

    private synchronized void deleteAppLocal(String id) {
        App app = requireApp(id);
        endpoints.removeIf(endpoint -> endpoint.appId.equals(id));
        ArrayNode assets=sqlAssets(); for(int i=assets.size()-1;i>=0;i--)if(assets.get(i).path("appId").asString().equals(id))assets.remove(i);
        apps.remove(app);
        note("app.delete", app.name, "deleted");
        save();
    }

    private List<Map<String, Object>> listSourcesLocal() { return sources.stream().map(this::sourceView).toList(); }
    private Map<String, Object> getSourceLocal(String id) { return sourceView(requireSource(id)); }
    private List<Map<String, Object>> referencesLocal(String id) { return referenceViews(requireSource(id)); }

    private Map<String, Object> testConnectionLocal(JsonNode body) {
        String existingId = body.path("id").asString("").trim();
        Draft draft;
        synchronized (this) { draft = draft(body, existingId.isBlank() ? null : requireSource(existingId)); }
        String label = draft.name.isBlank() ? draft.host : draft.name;
        ConnectionTester.Probe probe = connections.test(new ConnectionTester.Request(draft.host, draft.port, draft.database, draft.schema, draft.username, draft.password, parseOptions(draft.options)));
        if (!probe.ok() || !probe.live()) {
            note("datasource.test", label, "failed");
            String reason = probe.error() == null || probe.error().isBlank() ? "连接失败" : probe.error();
            return Map.of("ok", false, "reason", reason);
        }
        versions.recordLive(probe.major());
        synchronized (this) { proofs.add(new Proof(fingerprint(draft), Instant.now())); }
        note("datasource.test", label, "connected");
        return Map.of("ok", true);
    }

    private synchronized Map<String, Object> createSourceLocal(JsonNode body) {
        Draft draft = draft(body, null);
        Source source = new Source(id(), draft, now());
        source.passwordCipher = secrets.encrypt(draft.password);
        applyProof(source, draft);
        sources.add(source);
        note("datasource.create", source.name, source.status);
        save();
        return sourceView(source);
    }

    private synchronized Map<String, Object> updateSourceLocal(String id, JsonNode body) {
        Source source = requireSource(id);
        Draft draft = draft(body, source);
        boolean materialChanged = changed(source, draft);
        if (materialChanged) source.configVersion++;
        source.name = draft.name;
        source.dbType = draft.dbType;
        source.host = draft.host;
        source.port = draft.port;
        source.database = draft.database;
        source.schema = draft.schema;
        source.username = draft.username;
        source.options = draft.options;
        source.passwordCipher = secrets.encrypt(draft.password);
        source.updatedAt = now();
        if (!materialChanged) {
            Proof proof = proofAfter(draft, source.invalidatedAt);
            if (proof != null) {
                source.status = "connected";
                source.connectedAt = now();
                source.forceStale = false;
            } else if (source.forceStale) source.status = "stale";
        } else {
            Proof proof = proofAfter(draft, source.invalidatedAt);
            if (proof == null) {
                boolean hadSuccess = source.connectedAt != null || "connected".equals(source.status) || source.forceStale;
                source.status = hadSuccess ? "stale" : "untested";
            } else {
                source.status = "connected";
                source.connectedAt = now();
                source.forceStale = false;
            }
        }
        note("datasource.update", source.name, source.status);
        save();
        return sourceView(source);
    }

    /**
     * 兼容旧前端「输入即 invalidate」。S02：不再改生效连接状态；线上继续用已保存配置。
     * 显式作废生效证明请调 {@link #invalidateActive(String)}。
     */
    private Map<String, Object> invalidateLocal(String id) {
        Source source = requireSource(id);
        note("datasource.invalidate", source.name, "ignored-active-preserved");
        Map<String, Object> view = sourceView(source);
        view.put("invalidateApplied", false);
        view.put("message", "编辑草稿不应失效线上配置；生效状态未改动");
        return view;
    }

    /** 显式作废生效连接证明（保存新配置或运维操作）。 */
    private synchronized Map<String, Object> invalidateActiveLocal(String id) {
        Source source = requireSource(id);
        source.configVersion++;
        source.forceStale = true;
        source.status = "stale";
        source.invalidatedAt = Instant.now();
        source.updatedAt = now();
        note("datasource.invalidateActive", source.name, "stale");
        save();
        return sourceView(source);
    }

    /** 正式调用与选源门禁使用的生效状态。 */
    static String activeStatus(Source source) {
        return source.status;
    }

    private synchronized Map<String, Object> deleteSourceLocal(String id, boolean force) {
        Source source = requireSource(id);
        List<Map<String, Object>> refs = referenceViews(source);
        if(refs.stream().anyMatch(ref->"sqlAsset".equals(ref.get("kind"))||"workflow".equals(ref.get("mode"))))
            throw RuleException.conflict("SQL 资产或流程修订仍引用此数据源",Map.of("deleted",false,"references",refs));
        if (!refs.isEmpty() && !force) throw RuleException.conflict("还有接口在用这个数据源", Map.of("deleted", false, "references", refs));
        if (force) {
            for (Endpoint endpoint : endpoints) {
                if (id.equals(endpoint.datasourceId)) {
                    endpoint.datasourceId = null;
                    endpoint.testStatus = "untested";
                    endpoint.testedStamp = null;
                    endpoint.outputFields = List.of();
                    endpoint.lastTest = null;
                    clearPublished(endpoint);
                }
            }
        }
        sources.remove(source);
        note("datasource.delete", source.name, force ? "forced" : "deleted");
        save();
        return Map.of("deleted", true, "references", refs);
    }

    private List<Map<String, Object>> listEndpointsLocal(String appId) {
        requireApp(appId);
        return endpoints.stream().filter(endpoint -> endpoint.appId.equals(appId)).map(this::endpointSummary).toList();
    }

    private Map<String, Object> getEndpointLocal(String appId, String id) { return endpointView(requireEndpoint(appId, id)); }

    private synchronized Map<String, Object> createEndpointLocal(String appId, JsonNode body) {
        requireApp(appId);
        Endpoint endpoint = endpointFrom(appId, id(), body, null);
        endpoint.revisionId = id();
        endpoints.add(endpoint);
        note("endpoint.create", endpoint.name, endpoint.testStatus);
        save();
        return endpointView(endpoint);
    }

    private synchronized Map<String, Object> updateEndpointLocal(String appId, String id, JsonNode body) {
        Endpoint current = requireEndpoint(appId, id);
        Long expectedVersion = readOptionalRowVersion(body);
        if (expectedVersion != null && expectedVersion.longValue() != current.rowVersion) {
            throw RuleException.versionConflict(
                    "配置已被他人更新，请刷新后重试（期望 rowVersion=" + expectedVersion + "，服务端=" + current.rowVersion + "）",
                    current.rowVersion);
        }
        Endpoint next = endpointFrom(appId, id, body, current);
        boolean changed = !Objects.equals(configStamp(current), configStamp(next));
        next.createdAt = current.createdAt;
        // 发布快照独立保存：改草稿不影响线上（修 S04）
        copyPublished(current, next);
        next.revisionHistory = copyHistory(current.revisionHistory);
        if (changed) {
            rememberRevision(next, current); // 归档变更前修订（不可变）
            next.revisionId = id();
            next.testStatus = "untested";
            next.testedStamp = null;
            next.testedAt = null;
            next.testedRevisionId = null;
            next.outputFields = List.of();
            next.lastTest = null;
        } else {
            next.revisionId = current.revisionId == null ? id() : current.revisionId;
            next.testStatus = current.testStatus;
            next.testedStamp = current.testedStamp;
            next.testedAt = current.testedAt;
            next.testedRevisionId = current.testedRevisionId;
            next.testedSourceVersion = current.testedSourceVersion;
            next.outputFields = current.outputFields;
            next.lastTest = current.lastTest;
        }
        next.rowVersion = current.rowVersion + 1;
        endpoints.set(endpoints.indexOf(current), next);
        note("endpoint.update", next.name, next.testStatus);
        save();
        Map<String, Object> view = endpointView(next);
        boolean draftDiffers = next.published && next.publishedStamp != null && !publishedConfigMatches(next);
        view.put("willUnpublish", false); // 兼容旧前端字段：保存草稿不再下线
        view.put("draftDiffersFromPublished", draftDiffers);
        view.put("revisionId", next.revisionId);
        return view;
    }

    private synchronized void deleteEndpointLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        endpoints.remove(endpoint);
        note("endpoint.delete", endpoint.name, "deleted");
        save();
    }

    public SqlAnalysis.Analysis analyzeSql(JsonNode body) {
        SqlAnalysis.Analysis result = SqlAnalysis.analyze(body.path("sql").asString(""), body.path("method").asString("POST"));
        if (body.path("params").isArray()) {
            try { ParameterPolicy.validate(body.path("sql").asString(""), body.path("method").asString("POST"), params(body.path("params"))); }
            catch (RuleException e) {
                List<SqlAnalysis.Diagnostic> diagnostics = new ArrayList<>(result.diagnostics());
                diagnostics.add(new SqlAnalysis.Diagnostic("PARAM_CAST_MISMATCH", "error", e.getMessage(), null, null, e.field));
                return new SqlAnalysis.Analysis(result.parameters(), result.statements(), diagnostics, "invalid");
            }
        }
        return result;
    }

    private Map<String,Object> testEndpointLocal(String appId,String id,JsonNode body) {return testEndpointLocal(appId,id,body,null);}
    private Map<String, Object> testEndpointLocal(String appId, String id, JsonNode body,String requestId) {
        Endpoint endpoint = testConfiguration(appId, id);
        if("workflow".equals(text(body,"mode",endpoint.mode))) return testWorkflow(appId,id,body,endpoint,requestId);
        String sql = text(body, "sql", endpoint.sql);
        String method = text(body, "method", endpoint.method).toUpperCase();
        List<Param> params = body.path("params").isArray() ? params(body.path("params")) : endpoint.params;
        int timeout = number(body, "timeoutSec", endpoint.timeoutSec, 1, 3600, "超时秒数");
        int maxReturn = number(body, "maxReturnRows", endpoint.maxReturnRows, 1, 100_000, "返回条数");
        int maxAffected = number(body, "maxAffectedRows", endpoint.maxAffectedRows, 1, 100_000, "影响行数");
        Map<String, Object> payload = payload(body.path("payload"));
        String datasourceId = text(body, "datasourceId", endpoint.datasourceId);
        ResponseRenderer.Config response = responseConfig(body, endpoint);
        long sourceVersion = -1;
        Map<String, Object> result;
        try {
            if (datasourceId == null || datasourceId.isBlank()) throw RuleException.bad("请先选择数据源");
            Source source = sourceSnapshot(datasourceId);
            sourceVersion = source.configVersion;
            if (!"connected".equals(source.status)) throw RuleException.bad("数据源还没连接成功，不能测");
            result = execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response);
        } catch (RuleException e) {
            result = failedBody(sql, method, e.getMessage());
            result.put("responsePreview", failurePreview(response, e));
            if (e.field != null) result.put("field", e.field);
        }
        // 试跑只用请求里的临时配置；绝不改已保存的 sql/params/method/limits/datasourceId/published。
        // 仅当试跑指纹与已保存版本一致时，才把 testStatus 等写回已保存版本（发布门禁只认已保存版本）。
        long testedSourceVersion = sourceVersion;
        final Map<String, Object> completed = result;
        return catalogOperation(() -> {
        synchronized (this) {
        String draftStamp = configStamp(method, endpoint.path, sql, timeout, maxReturn, maxAffected, endpoint.jsonExample, datasourceId, params) + "\n" + response;
        Endpoint current = requireEndpoint(appId, id);
        boolean matchesSaved = Objects.equals(current.revisionId, endpoint.revisionId)
                && sources.stream().anyMatch(item -> item.id.equals(datasourceId) && item.configVersion == testedSourceVersion && "connected".equals(item.status))
                && draftStamp.equals(configStamp(current))
                && response.equals(responseConfig(endpoint))
                && !body.path("draft").asBoolean(false)
                && (!body.has("revisionId") || Objects.equals(body.path("revisionId").asString(), endpoint.revisionId))
                && (!body.has("path") || Objects.equals(body.path("path").asString(), endpoint.path))
                && (!body.has("jsonExample") || Objects.equals(body.path("jsonExample").asString(), endpoint.jsonExample));
        completed.put("draft", !matchesSaved);
        completed.put("revisionId", endpoint.revisionId);
        if (matchesSaved) {
            current.testStatus = String.valueOf(completed.get("outcome"));
            current.testedAt = String.valueOf(completed.get("testedAt"));
            current.testedRevisionId = current.revisionId;
            current.testedSourceVersion = testedSourceVersion;
            // testedStamp = 配置指纹/修订 ID，禁止再写时间（修 S03）
            current.testedStamp = current.revisionId;
            current.outputFields = "passed".equals(completed.get("outcome")) ? strings(completed.get("outputFields")) : List.of();
            Map<String, Object> summary = new LinkedHashMap<>(completed);
            summary.remove("result");
            summary.remove("responsePreview");
            current.lastTest = mapper.writeValueAsString(summary);
            current.updatedAt = now();
            completed.put("testedRevisionId", current.testedRevisionId);
            note("current.test", current.name, current.testStatus);
            save();
        } else {
            completed.put("testedRevisionId", null);
            note("endpoint.test", endpoint.name, "draft:" + completed.get("outcome"));
        }
        return completed;
        }
        });
    }

    private synchronized Map<String, Object> publishLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        String message;
        boolean ok = false;
        List<Map<String, Object>> blockReasons = new ArrayList<>();
        if (!"passed".equals(endpoint.testStatus)) {
            message = switch (endpoint.testStatus) {
                case "failed" -> "整份脚本没有测试通过，不能发布。";
                case "unknown" -> "上次测试结果未知，不能发布。";
                default -> "整份脚本还没测过，不能发布。";
            };
            blockReasons.add(Map.of("code", switch (endpoint.testStatus) {
                case "failed" -> "TEST_FAILED";
                case "unknown" -> "TEST_UNKNOWN";
                default -> "TEST_REQUIRED";
            }, "message", message));
        } else if (endpoint.testedRevisionId == null || !endpoint.testedRevisionId.equals(endpoint.revisionId)) {
            message = "测试结果不属于当前修订，不能发布。";
            blockReasons.add(Map.of("code", "TEST_REVISION_MISMATCH", "message", message));
        } else if (!hasCurrentTest(endpoint)) {
            message = "数据源配置已变化，请重新测试后发布。";
            blockReasons.add(Map.of("code", "TEST_DATASOURCE_CHANGED", "message", message));
        } else {
            ok = true;
            message = "发布成功。";
        }
        String callUrl = null;
        if (ok) {
            rememberRevision(endpoint, endpoint); // 发布瞬间归档当前修订
            endpoint.published = true;
            endpoint.publishedAt = now();
            endpoint.publishedStamp = configStamp(endpoint);
            endpoint.publishedRevisionId = endpoint.revisionId;
            endpoint.publishedSnapshot = snapshotOf(endpoint);
            endpoint.updatedAt = endpoint.publishedAt;
            callUrl = buildCallUrl(endpoint);
            message = "发布成功。正式调用地址：" + callUrl;
            save();
        }
        note("endpoint.publish", endpoint.name, ok ? "opened" : "blocked");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        body.put("blocked", !ok);
        body.put("message", message);
        body.put("revisionId", endpoint.revisionId);
        if (!ok) body.put("blockReasons", blockReasons);
        if (ok) {
            body.put("callUrl", callUrl);
            body.put("method", endpoint.method);
            body.put("path", endpoint.path);
            body.put("publishedRevisionId", endpoint.publishedRevisionId);
            body.put("publishedAt", endpoint.publishedAt);
            body.put("publishedContract", publishedContract(endpoint));
        }
        return body;
    }

    /** 下线：移除生效路由/快照；草稿保留。在途已取快照的请求仍可跑完。 */
    private synchronized Map<String, Object> offlineLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        boolean was = endpoint.published;
        clearPublished(endpoint);
        endpoint.updatedAt = now();
        note("endpoint.offline", endpoint.name, was ? "off" : "noop");
        save();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("wasPublished", was);
        body.put("message", was ? "已下线，新请求不可调用。" : "本来就未发布。");
        return body;
    }

    /**
     * 回退到历史 revisionId：把该修订的不可变快照复制为「新草稿」（新 revisionId、未测），
     * 不改写历史快照，也不立刻切换线上；需再测再发。
     * 必须传历史 revisionId（兼容 releaseId 别名）；不允许借回退入口隐式发布。
     */
    private synchronized Map<String, Object> rollbackLocal(String appId, String id, JsonNode body) {
        Endpoint endpoint = requireEndpoint(appId, id);
        String targetRev = body == null ? "" : body.path("revisionId").asString("").trim();
        if (targetRev.isEmpty() && body != null && body.has("releaseId")) {
            targetRev = body.path("releaseId").asString("").trim();
        }
        if (targetRev.isEmpty()) {
            throw RuleException.bad("请选择要恢复的历史修订；发布请使用 publish 并提供 expectedRevisionId", "revisionId");
        }
        PublishedSnapshot snap = findRevisionSnapshot(endpoint, targetRev);
        if (snap == null) {
            throw RuleException.notFound("找不到修订 " + targetRev);
        }
        // 归档当前草稿（若尚未在历史中），再套用历史快照为新草稿
        rememberRevision(endpoint, endpoint);
        applySnapshotAsNewDraft(endpoint, snap);
        endpoint.rowVersion = endpoint.rowVersion + 1;
        endpoint.updatedAt = now();
        note("endpoint.rollback", endpoint.name, "from:" + targetRev + "->draft:" + endpoint.revisionId);
        save();
        Map<String, Object> view = endpointView(endpoint);
        view.put("ok", true);
        view.put("rolledBackFromRevisionId", targetRev);
        view.put("message", "已回退为新草稿（revisionId=" + endpoint.revisionId + "），请测试后再发布。线上快照未改。");
        return view;
    }

    /** 修订历史列表（含当前草稿与已归档快照）。 */
    private List<Map<String, Object>> listRevisionsLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (PublishedSnapshot snap : endpoint.revisionHistory) {
            if (snap == null || snap.revisionId == null || !seen.add(snap.revisionId)) continue;
            rows.add(revisionSummary(snap, snap.revisionId.equals(endpoint.publishedRevisionId), false));
        }
        if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null
                && seen.add(endpoint.publishedSnapshot.revisionId)) {
            rows.add(revisionSummary(endpoint.publishedSnapshot, true, false));
        }
        if (endpoint.revisionId != null && seen.add(endpoint.revisionId)) {
            rows.add(revisionSummary(snapshotOf(endpoint), endpoint.revisionId.equals(endpoint.publishedRevisionId), true));
        }
        return rows;
    }

    /** 已发布接口的正式调用。请求体就是业务 JSON，不是测试用的 payload 包裹。成功才提交。外形只影响成功时的正文。 */
    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body) {
        return openInvokeLocal(httpMethod, appCodeAndPath, body, null, null);
    }

    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress) {
        return openInvokeLocal(httpMethod, appCodeAndPath, body, clientAddress, null);
    }

    /**
     * @param queryString GET 时从 query 绑定同名参数（契约 03 §3）；POST 等仍用 body。
     */
    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress, String queryString) {
        return openInvokeLocal(httpMethod,appCodeAndPath,body,clientAddress,queryString,Map.of());
    }
    private Object openInvokeLocal(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers) {
        return openInvokeLocal(httpMethod,appCodeAndPath,body,clientAddress,queryString,headers,null);
    }
    private Object openInvokeLocal(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers,String requestId) {
        long started = System.currentTimeMillis();
        App app = null;
        Endpoint endpoint = null;
        Map<String, Object> requestParams = Map.of();
        try {
            int slash = appCodeAndPath.indexOf('/');
            if (slash <= 0 || slash == appCodeAndPath.length() - 1) throw RuleException.coded(400, "没有这个接口");
            String code = appCodeAndPath.substring(0, slash);
            String endpointPath = appCodeAndPath.substring(slash);
            App foundApp = apps.stream().filter(item -> item.code.equals(code)).findFirst().orElse(null);
            if (foundApp == null) throw RuleException.coded(400, "没有这个接口");
            app = foundApp;
            List<Endpoint> matches = endpoints.stream().filter(item -> item.appId.equals(foundApp.id) && routePathMatches(item, endpointPath)).toList();
            if (matches.isEmpty()) throw RuleException.coded(400, "没有这个接口");
            List<Endpoint> live = matches.stream().filter(item -> item.published && item.publishedSnapshot != null).toList();
            if (live.isEmpty()) {
                if (matches.stream().anyMatch(item -> item.published)) throw RuleException.coded(400, "接口发布快照缺失，请重新发布。");
                throw RuleException.coded(400, "接口还没发布，不能调用。");
            }
            if (live.size() > 1) throw RuleException.coded(400, "有多条已发布接口，不能确定调用哪一条。");
            endpoint = live.get(0);
            PublishedSnapshot snap = endpoint.publishedSnapshot;
            if (snap.stamp == null || !snap.stamp.equals(endpoint.publishedStamp)) {
                throw RuleException.coded(400, "接口发布快照不一致，请重新发布。");
            }
            if (!snap.method.equalsIgnoreCase(httpMethod)) throw RuleException.coded(400, "这个接口要用 " + snap.method + " 调用。");
            if (snap.datasourceId == null || snap.datasourceId.isBlank()) throw RuleException.coded(400, "请先选择数据源");
            Source source = snap.frozenSource != null ? sourceNode(snap.frozenSource) : sourceSnapshot(snap.datasourceId);
            // 正式调用用生效数据源配置（active）；草稿编辑不污染此处（S02）
            if (!"connected".equals(activeStatus(source))) throw RuleException.coded(503, "数据库不可用：数据源还没连接成功");
            if("workflow".equals(snap.mode)) {
                long deadline=System.nanoTime()+snap.timeoutSec*1_000_000_000L;
                var result=WorkflowEngine.execute(snap.frozenWorkflow,new WorkflowEngine.Request(payload(body),rawQuery(queryString),headers,workflowContext(requestId,httpMethod,"/api/open/"+appCodeAndPath)),new ScriptExecutor.Limits(snap.timeoutSec,snap.maxReturnRows,snap.maxAffectedRows),sessions.open(source,secrets,snap.timeoutSec),true,snap.responseEncoding,deadline);
                if(!result.ok())throw new RuleException("TIMEOUT".equals(result.code())?504:"unknown".equals(result.transactionStatus())?500:400,result.error(),result.failedStep(),null,"unknown".equals(result.transactionStatus())?"未知":null,null,result.code());
                recordOpenCall(app,endpoint,clientAddress,Map.of(),"success","0000",200,System.currentTimeMillis()-started,null,null,null);
                return result.body();
            }
            Map<String, Object> payload;
            if ("GET".equalsIgnoreCase(httpMethod)) {
                // GET：参数来自 query（忽略 body），按声明类型从字符串转换
                payload = ParamBinder.payloadFromQuery(snap.params, queryString);
            } else {
                payload = payload(body);
            }
            requestParams = maskParams(payload);
            Map<String, Object> values = ParamBinder.bind(snap.params, payload);
            try {
                ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(snap.sql, snap.method, secrets.decrypt(source.passwordCipher));
                requireReliableAffectedCount(prepared);
                ParameterPolicy.validate(snap.sql, snap.method, snap.params);
                try (SqlSession session = sessions.open(source, secrets, snap.timeoutSec)) {
                    session.setResponseEncoding(snap.responseEncoding);
                    ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows), session, true, r -> renderer.render(responseConfig(snap),ResultSelector.select(r).rows()));
                    if (!report.ok() || !"成功".equals(report.outcome()) || !report.committed()) {
                        throw openFault(report);
                    }
                    List<Map<String, Object>> rows = ResultSelector.select(report).rows();
                    Object presented = renderer.render(responseConfig(snap), rows);
                    String resultCode = resultCodeOf(presented, true, endpoint);
                    recordOpenCall(app, endpoint, clientAddress, requestParams, "success", resultCode, 200, System.currentTimeMillis() - started, countOf(report, rows), null, null);
                    note("endpoint.invoke", endpoint.name, "ok");
                    return presented;
                }
            } catch (RuleException e) {
                throw e.errorId == null ? e.withErrorId() : e;
            } catch (RuntimeException e) {
                RuleException mapped = classifyUnexpected(e);
                logError(mapped.errorId, e);
                throw mapped;
            }
        } catch (RuleException e) {
            RuleException err = e.errorId == null ? e.withErrorId() : e;
            String outcome = "未知".equals(err.outcome) || (err.getMessage() != null && err.getMessage().contains("结果未知")) ? "unknown" : "failed";
            recordOpenCall(app, endpoint, clientAddress, requestParams, outcome, endpoint == null ? null : shown(endpoint.failureCode, "9999"), err.status, System.currentTimeMillis() - started, null, err.getMessage(), err.errorId);
            if (endpoint != null) note("endpoint.invoke", endpoint.name, outcome);
            throw err;
        }
    }

    private static RuleException openFault(ExecutionReport report) {
        if ("未知".equals(report.outcome())) return RuleException.coded(500, "结果未知，没有自动重试。");
        if (report.limit() != null) {
            return switch (report.limit()) {
                case "超时" -> RuleException.coded(504, "执行超时");
                case "返回条数" -> RuleException.coded(400, report.error());
                case "影响行数" -> RuleException.coded(400, "超过的是写入影响行数");
                default -> RuleException.coded(500, report.error() == null || report.error().isBlank() ? "调用失败，已回滚" : sanitizeClientMessage(report.error()));
            };
        }
        String err = report.error() == null ? "" : report.error();
        if (err.contains("连接中断") || err.contains("连接失败") || err.contains("数据库连接")) {
            return RuleException.coded(503, "数据库连接失败");
        }
        if (looksLikeSyntax(err)) return RuleException.coded(500, "SQL 语法错误");
        if (err.isBlank()) return RuleException.coded(500, "SQL 执行失败");
        return RuleException.coded(500, sanitizeClientMessage(err));
    }

    private static boolean looksLikeSyntax(String err) {
        String lower = err.toLowerCase();
        return lower.contains("syntax") || err.contains("语法") || lower.contains("42601");
    }

    private static String sanitizeClientMessage(String message) {
        if (message == null) return "调用失败";
        String cleaned = message.replace('\r', ' ').replace('\n', ' ').replaceAll(" +", " ").trim();
        if (cleaned.length() > 180) cleaned = cleaned.substring(0, 180).trim();
        return cleaned.isBlank() ? "调用失败" : cleaned;
    }

    public RuleException classifyUnexpected(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String name = cur.getClass().getName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (cur instanceof java.sql.SQLException || name.contains("SQLException") || msg.contains("connection") || msg.contains("连接")) {
                return RuleException.coded(503, "数据库连接失败");
            }
            if (msg.contains("timeout") || msg.contains("timed out") || msg.contains("超时")) {
                return RuleException.coded(504, "执行超时");
            }
            if (name.contains("Json") || msg.contains("json") || msg.contains("转换")) {
                return RuleException.coded(500, "返回结果无法转换");
            }
            cur = cur.getCause();
        }
        return RuleException.coded(500, "服务内部错误");
    }

    public void logError(String errorId, Throwable error) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(now()).append(" errorId=").append(errorId == null ? "-" : errorId).append('\n');
            for (Throwable cur = error; cur != null; cur = cur.getCause()) {
                sb.append(cur.getClass().getName()).append(": ").append(cur.getMessage() == null ? "" : cur.getMessage()).append('\n');
                for (StackTraceElement el : cur.getStackTrace()) {
                    sb.append("  at ").append(el).append('\n');
                    if (sb.length() > 8000) break;
                }
                if (sb.length() > 8000) break;
            }
            sb.append('\n');
            Files.writeString(errorLog, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    private Object openFailureLocal(String appCodeAndPath, String reason) {
        return openFailure(appCodeAndPath, reason, null);
    }

    private Object openFailureLocal(String appCodeAndPath, String reason, String errorId) {
        Endpoint endpoint = publishedEndpoint(appCodeAndPath);
        if (endpoint == null || endpoint.publishedSnapshot == null) return null;
        ResponseRenderer.Config config = responseConfig(endpoint.publishedSnapshot);
        try { return renderer.failure(config, reason, errorId); }
        catch (RuntimeException e) { return null; }
    }

    private Endpoint publishedEndpoint(String appCodeAndPath) {
        int slash = appCodeAndPath.indexOf('/');
        if (slash <= 0 || slash == appCodeAndPath.length() - 1) return null;
        String code = appCodeAndPath.substring(0, slash);
        String endpointPath = appCodeAndPath.substring(slash);
        App app = apps.stream().filter(item -> item.code.equals(code)).findFirst().orElse(null);
        if (app == null) return null;
        List<Endpoint> live = endpoints.stream().filter(item -> item.appId.equals(app.id) && item.published && item.publishedSnapshot != null && item.publishedSnapshot.path.equals(endpointPath)).toList();
        return live.size() == 1 ? live.get(0) : null;
    }

    private static String shown(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }

    private static ResponseRenderer.Config responseConfig(Endpoint endpoint) {
        return new ResponseRenderer.Config(endpoint.responseShape, endpoint.responseTemplate, endpoint.successCode,
                endpoint.successMessage, endpoint.failureCode, endpoint.failureMessage, endpoint.responseEncoding);
    }

    private static ResponseRenderer.Config responseConfig(PublishedSnapshot snap) {
        return new ResponseRenderer.Config(snap.responseShape, snap.responseTemplate, snap.successCode,
                snap.successMessage, snap.failureCode, snap.failureMessage, snap.responseEncoding);
    }

    private ResponseRenderer.Config responseConfig(JsonNode body, Endpoint endpoint) {
        return new ResponseRenderer.Config(responseShape(body, endpoint), responseTemplate(body, endpoint),
                resultText(body, "successCode", endpoint.successCode, "0000", 40, "成功码"),
                resultText(body, "successMessage", endpoint.successMessage, "成功", 80, "成功说明"),
                resultText(body, "failureCode", endpoint.failureCode, "9999", 40, "失败码"),
                resultText(body, "failureMessage", endpoint.failureMessage, "失败", 80, "失败说明"), responseEncoding(body, endpoint));
    }

    private static void clearPublished(Endpoint endpoint) {
        endpoint.published = false;
        endpoint.publishedAt = null;
        endpoint.publishedStamp = null;
        endpoint.publishedRevisionId = null;
        endpoint.publishedSnapshot = null;
    }

    private static void copyPublished(Endpoint from, Endpoint to) {
        to.extensions = from.extensions;
        to.published = from.published;
        to.publishedAt = from.publishedAt;
        to.publishedStamp = from.publishedStamp;
        to.publishedRevisionId = from.publishedRevisionId;
        to.publishedSnapshot = from.publishedSnapshot;
        to.rowVersion = from.rowVersion;
        to.revisionHistory = copyHistory(from.revisionHistory);
    }

    private static List<PublishedSnapshot> copyHistory(List<PublishedSnapshot> history) {
        if (history == null || history.isEmpty()) return new ArrayList<>();
        return new ArrayList<>(history);
    }

    private static final int REVISION_HISTORY_CAP = 50;

    /** 将某次配置归档进 revisionHistory（同 revisionId 不重复；不改写已有快照）。 */
    private void rememberRevision(Endpoint owner, Endpoint source) {
        if (owner.revisionHistory == null) owner.revisionHistory = new ArrayList<>();
        if (source == null || source.revisionId == null || source.revisionId.isBlank()) return;
        for (PublishedSnapshot existing : owner.revisionHistory) {
            if (source.revisionId.equals(existing.revisionId)) return;
        }
        owner.revisionHistory.add(snapshotOf(source));
        while (owner.revisionHistory.size() > REVISION_HISTORY_CAP) {
            owner.revisionHistory.remove(0);
        }
    }

    private PublishedSnapshot findRevisionSnapshot(Endpoint endpoint, String revisionId) {
        if (revisionId == null || revisionId.isBlank()) return null;
        if (endpoint.revisionHistory != null) {
            for (PublishedSnapshot snap : endpoint.revisionHistory) {
                if (revisionId.equals(snap.revisionId)) return snap;
            }
        }
        if (endpoint.publishedSnapshot != null && revisionId.equals(endpoint.publishedSnapshot.revisionId)) {
            return endpoint.publishedSnapshot;
        }
        if (revisionId.equals(endpoint.revisionId)) {
            return snapshotOf(endpoint);
        }
        return null;
    }

    /** 历史快照 → 新草稿；不改 published*；测试状态重置。 */
    private void applySnapshotAsNewDraft(Endpoint endpoint, PublishedSnapshot snap) {
        endpoint.name = endpoint.name; // 名称保留
        endpoint.mode=snap.mode; endpoint.workflow=snap.workflow; endpoint.responseMapping=snap.responseMapping; endpoint.frozenWorkflow=snap.frozenWorkflow;
        endpoint.path = snap.path;
        endpoint.method = snap.method;
        endpoint.contentType = snap.contentType;
        endpoint.datasourceId = snap.datasourceId;
        endpoint.sql = snap.sql;
        endpoint.params = List.copyOf(snap.params);
        endpoint.timeoutSec = snap.timeoutSec;
        endpoint.maxReturnRows = snap.maxReturnRows;
        endpoint.maxAffectedRows = snap.maxAffectedRows;
        endpoint.responseEncoding = snap.responseEncoding;
        endpoint.responseShape = snap.responseShape;
        endpoint.responseTemplate = snap.responseTemplate == null ? "" : snap.responseTemplate;
        endpoint.successCode = snap.successCode;
        endpoint.successMessage = snap.successMessage;
        endpoint.failureCode = snap.failureCode;
        endpoint.failureMessage = snap.failureMessage;
        endpoint.jsonExample = snap.jsonExample == null ? "" : snap.jsonExample;
        endpoint.revisionId = id();
        endpoint.testStatus = "untested";
        endpoint.testedStamp = null;
        endpoint.testedAt = null;
        endpoint.testedRevisionId = null;
        endpoint.outputFields = List.of();
        endpoint.lastTest = null;
    }

    private Map<String, Object> revisionSummary(PublishedSnapshot snap, boolean published, boolean currentDraft) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("revisionId", snap.revisionId);
        row.put("mode",snap.mode); row.put("workflow",snap.workflow); row.put("responseMapping",snap.responseMapping); row.put("frozenWorkflow",snap.frozenWorkflow);
        row.put("stamp", snap.stamp);
        row.put("method", snap.method);
        row.put("path", snap.path);
        row.put("sqlPreview", snap.sql == null ? "" : (snap.sql.length() > 120 ? snap.sql.substring(0, 120) + "…" : snap.sql));
        row.put("published", published);
        row.put("currentDraft", currentDraft);
        return row;
    }

    /** 读 PUT 体中的 rowVersion；缺省返回 null（兼容旧前端，不强制）。 */
    private static Long readOptionalRowVersion(JsonNode body) {
        if (body == null) return null;
        JsonNode node = body.has("rowVersion") ? body.path("rowVersion") : body.path("row_version");
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (!node.isNumber()) throw RuleException.bad("rowVersion 必须是整数", "rowVersion");
        return node.asLong();
    }

    private PublishedSnapshot snapshotOf(Endpoint endpoint) { return snapshotOf(endpoint, configStamp(endpoint)); }

    private PublishedSnapshot snapshotOf(Endpoint endpoint, String stamp) {
        PublishedSnapshot snapshot = new PublishedSnapshot(
                endpoint.revisionId,
                stamp,
                endpoint.method,
                endpoint.path,
                endpoint.contentType,
                endpoint.datasourceId,
                endpoint.sql,
                List.copyOf(endpoint.params),
                endpoint.timeoutSec,
                endpoint.maxReturnRows,
                endpoint.maxAffectedRows,
                endpoint.responseShape,
                endpoint.responseTemplate == null ? "" : endpoint.responseTemplate,
                endpoint.successCode,
                endpoint.successMessage,
                endpoint.failureCode,
                endpoint.failureMessage,
                endpoint.jsonExample == null ? "" : endpoint.jsonExample,
                endpoint.responseEncoding
        );
        snapshot.mode=endpoint.mode; snapshot.workflow=endpoint.workflow; snapshot.responseMapping=endpoint.responseMapping; snapshot.frozenWorkflow=endpoint.frozenWorkflow;
        if (endpoint.datasourceId != null) snapshot.frozenSource = mapper.valueToTree(sourceSnapshot(endpoint.datasourceId));
        return snapshot;
    }

    private static void requireReliableAffectedCount(ScriptPolicy.Prepared prepared) {
        for (ScriptPolicy.Stmt statement : prepared.statements()) {
            if (statement.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE) {
                throw RuleException.bad("写入 CTE 等结构无法可靠统计影响行数，已在执行前拒绝");
            }
        }
    }

    private Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response) {
        try {
            ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(sql, method, secrets.decrypt(source.passwordCipher));
            requireReliableAffectedCount(prepared);
            ParameterPolicy.validate(sql, method, params);
            if ("GET".equalsIgnoreCase(method)) {
                for (Map.Entry<String,Object> entry : payload.entrySet()) {
                    if (entry.getValue() == null) throw RuleException.bad("GET 查询参数无法表达 null，请省略或使用 POST：" + entry.getKey(), entry.getKey());
                }
            }
            Map<String, Object> values = ParamBinder.bind(params, payload);
            try (SqlSession session = sessions.open(source, secrets, timeout)) {
                session.setResponseEncoding(response.responseEncoding());
                ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(timeout, maxReturn, maxAffected), session, false, r -> renderer.render(response,ResultSelector.select(r).rows()));
                Map<String, Object> result = toTestResponse(prepared, report);
                Object previewBody;
                int status;
                if (report.ok()) {
                    status = 200;
                    previewBody = renderer.render(response, ResultSelector.select(report).rows());
                } else {
                    RuleException error = openFault(report);
                    status = error.status;
                    previewBody = renderer.failure(response, error.getMessage(), null);
                    if (previewBody == null) previewBody = Map.of("code", error.resolvedCode(), "message", error.getMessage());
                }
                result.put("responsePreview", renderer.preview(status, previewBody));
                return result;
            }
        } catch (RuleException e) {
            Map<String, Object> result = failedBody(sql, method, e.getMessage());
            result.put("responsePreview", failurePreview(response, e));
            if (e.field != null) result.put("field", e.field);
            return result;
        }
    }

    private Map<String, Object> failurePreview(ResponseRenderer.Config response, RuleException error) {
        Object body = renderer.failure(response, error.getMessage(), error.errorId);
        if (body == null) {
            Map<String,Object> failure = new LinkedHashMap<>();
            failure.put("code", error.resolvedCode());
            failure.put("message", error.getMessage());
            if (error.field != null) failure.put("field", error.field);
            body = failure;
        }
        return renderer.preview(error.status, body);
    }

    private Map<String, Object> toTestResponse(ScriptPolicy.Prepared prepared, ExecutionReport report) {
        String outcome = switch (report.outcome()) {
            case "成功" -> "passed";
            case "未知" -> "unknown";
            default -> "failed";
        };
        Integer unknownAt = "unknown".equals(outcome) ? report.failedStep() : null;
        if ("unknown".equals(outcome) && unknownAt == null && !prepared.statements().isEmpty()) unknownAt = prepared.statements().get(0).index();
        boolean seenStop = false;
        List<Map<String, Object>> statements = new ArrayList<>();
        ResultSelector.Result selected = ResultSelector.select(report);
        for (ScriptPolicy.Stmt stmt : prepared.statements()) {
            ExecutionReport.Step step = report.steps().stream().filter(item -> item.index() == stmt.index()).findFirst().orElse(null);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", stmt.index());
            row.put("kind", stmt.write() ? "write" : "read");
            String status;
            if (seenStop) status = "skipped";
            else if ("unknown".equals(outcome) && Objects.equals(unknownAt, stmt.index())) { status = "unknown"; seenStop = true; }
            else if (step != null && step.ok()) status = "success";
            else { status = "failed"; seenStop = true; }
            row.put("status", status);
            row.put("affectedRows", step == null || step.affected() == null ? ("success".equals(status) ? 0 : null) : step.affected());
            List<String> fields = step == null ? List.of() : step.columns();
            row.put("returnedFields", fields);
            row.put("message", "success".equals(status) ? "" : step == null || step.error() == null ? (report.error() == null ? "" : report.error()) : step.error());
            statements.add(row);
        }
        String limit = switch (report.limit() == null ? "" : report.limit()) {
            case "超时" -> "timeout";
            case "返回条数" -> "maxReturnRows";
            case "影响行数" -> "maxAffectedRows";
            default -> null;
        };
        String message = switch (outcome) {
            case "passed" -> "";
            case "unknown" -> "结果未知，没有自动重试。";
            default -> (limit == null || "maxReturnRows".equals(limit)) ? (report.error() == null ? "语句执行失败，已回滚" : report.error()) : "超过的是" + switch (limit) {
                case "timeout" -> "执行超时";
                case "maxReturnRows" -> "返回条数";
                default -> "写入影响行数";
            };
        };
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", outcome);
        body.put("committed", report.committed());
        body.put("rolledBack", report.rolledBack());
        body.put("transactionStatus", TransactionStatus.from(report));
        body.put("limitExceeded", limit);
        body.put("message", message);
        body.put("statements", statements);
        body.put("outputFields", selected.names());
        body.put("result", selected.preview());
        body.put("testedAt", now());
        return body;
    }

    private static Map<String, Object> failedBody(String sql, String method, String message) {
        List<String> statements;
        try { statements = SqlText.split(sql); }
        catch (RuleException e) { statements = List.of(); }
        List<Map<String, Object>> rows = new ArrayList<>();
        if (statements.isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", 1); row.put("kind", "read"); row.put("status", "failed"); row.put("affectedRows", null); row.put("returnedFields", List.of()); row.put("message", message);
            rows.add(row);
        } else {
            for (int i = 0; i < statements.size(); i++) {
                String keyword = SqlText.firstKeyword(statements.get(i));
                boolean write = keyword.equals("INSERT") || keyword.equals("UPDATE") || keyword.equals("DELETE");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", i + 1);
                row.put("kind", write ? "write" : "read");
                row.put("status", i == 0 ? "failed" : "skipped");
                row.put("affectedRows", null);
                row.put("returnedFields", List.of());
                row.put("message", i == 0 ? message : "前面的语句失败，本句未执行");
                rows.add(row);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", "failed");
        body.put("committed", false);
        body.put("rolledBack", false);
        body.put("transactionStatus", TransactionStatus.notStarted());
        body.put("limitExceeded", null);
        body.put("message", message);
        body.put("statements", rows);
        body.put("outputFields", List.of());
        body.put("result", ResultSelector.empty().preview());
        body.put("responsePreview", Map.of("status", 400, "body", Map.of("message", message), "omitted", false));
        body.put("testedAt", now());
        body.put("method", method);
        return body;
    }

    // 参数绑定见 ParamBinder（测试/正式共用，修 S05）

    private static Map<String, Object> payload(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return Map.of();
        if (!node.isObject()) throw RuleException.bad("payload 必须是本次请求的 JSON 对象", "payload");
        Map<String, Object> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> values.put(entry.getKey(), scalar(entry.getValue(), entry.getKey())));
        return values;
    }

    private static Object scalar(JsonNode value, String name) {
        if (value.isNull()) return null;
        if (value.isBoolean()) return value.asBoolean();
        if (value.isIntegralNumber()) return value.bigIntegerValue();
        if (value.isFloatingPointNumber()) return value.decimalValue();
        if (value.isString()) return value.asString();
        if (value.isArray()) {
            List<Object> values = new ArrayList<>();
            for (JsonNode item : value) values.add(scalar(item, name));
            return values;
        }
        if (value.isObject()) {
            Map<String,Object> values = new LinkedHashMap<>();
            value.properties().forEach(entry -> values.put(entry.getKey(), scalar(entry.getValue(),name)));
            return values;
        }
        throw RuleException.bad("参数类型不对：" + name, name);
    }

    private Endpoint endpointFrom(String appId, String id, JsonNode body, Endpoint current) {
        String name = requiredName(body, "接口名称");
        String path = body.path("path").asString(current == null ? "" : current.path).trim();
        if (!PATH.matcher(path).matches()) throw RuleException.bad("路径要以 / 开头，并且只含字母、数字、/、_、-", "path");
        String method = body.path("method").asString(current == null ? "POST" : current.method).trim().toUpperCase();
        if (!method.equals("POST") && !method.equals("GET")) throw RuleException.bad("方法只能是 POST 或 GET", "method");
        String contentType = body.path("contentType").asString("application/json").trim();
        if (!contentType.equals("application/json")) throw RuleException.bad("内容类型只接受 application/json", "contentType");
        String datasourceId = body.path("datasourceId").isNull() ? null : blankToNull(body.path("datasourceId").asString(current == null ? null : current.datasourceId));
        if (datasourceId != null) {
            Source source = requireSource(datasourceId);
            if (!"connected".equals(source.status)) throw RuleException.bad("数据源还没连接成功，不能保存接口", "datasourceId");
        }
        String sql = body.path("sql").asString(current == null ? "" : current.sql);
        if (!sql.isBlank()) ScriptPolicy.prepare(sql, method, null);
        List<Param> params = body.path("params").isArray() ? params(body.path("params")) : current == null ? List.of() : current.params;
        String jsonExample = body.path("jsonExample").asString(current == null ? "" : current.jsonExample);
        int timeout = number(body, "timeoutSec", current == null ? 5 : current.timeoutSec, 1, 3600, "超时秒数");
        int maxReturn = number(body, "maxReturnRows", current == null ? 1000 : current.maxReturnRows, 1, 100_000, "返回条数");
        int maxAffected = number(body, "maxAffectedRows", current == null ? 1 : current.maxAffectedRows, 1, 100_000, "影响行数");
        String now = now();
        Endpoint endpoint = new Endpoint(id, appId, name, path, method, contentType, datasourceId, jsonExample, params, sql, timeout, maxReturn, maxAffected, now);
        endpoint.testInput = body.has("testInput") ? testInput(body.get("testInput"))
                : current == null || current.testInput == null ? null : current.testInput.deepCopy();
        endpoint.mode=text(body,"mode",current==null?"script":current.mode);
        if (!Set.of("script","workflow").contains(endpoint.mode)) throw RuleException.bad("mode 必须是 script 或 workflow");
        endpoint.workflow=body.has("workflow")?body.get("workflow"):current==null?null:current.workflow;
        endpoint.responseMapping=body.has("responseMapping")?body.get("responseMapping"):current==null?null:current.responseMapping;
        if ("workflow".equals(endpoint.mode)) {
            if(datasourceId==null)throw RuleException.bad("流程必须选择数据源");
            endpoint.frozenWorkflow=WorkflowEngine.prepare(endpoint.workflow,endpoint.responseMapping,method,datasourceId,(code,rev)->SqlAssetLibrary.resolve(sqlAssets(),appId,code,rev));
        }
        endpoint.responseEncoding = responseEncoding(body, current);
        endpoint.responseShape = responseShape(body, current);
        endpoint.responseTemplate = responseTemplate(body, current);
        endpoint.successCode = resultText(body, "successCode", current == null ? null : current.successCode, "0000", 40, "成功码");
        endpoint.successMessage = resultText(body, "successMessage", current == null ? null : current.successMessage, "成功", 80, "成功说明");
        endpoint.failureCode = resultText(body, "failureCode", current == null ? null : current.failureCode, "9999", 40, "失败码");
        endpoint.failureMessage = resultText(body, "failureMessage", current == null ? null : current.failureMessage, "失败", 80, "失败说明");
        ParameterPolicy.validate(sql, method, params);
        endpoint.updatedAt = now;
        return endpoint;
    }

    /** Editor input is saved independently of executable configuration and public request examples. */
    private ObjectNode testInput(JsonNode input) {
        if (input == null || input.isNull()) return null;
        if (!input.isObject()) throw RuleException.field("testInput", "测试输入必须是 JSON 对象");
        ObjectNode normalized = mapper.createObjectNode();
        for (String key : List.of("payload", "headers", "query")) {
            JsonNode value = input.get(key);
            if (value == null) value = mapper.createObjectNode();
            if (!value.isObject()) throw RuleException.field("testInput." + key, "测试输入的 " + key + " 必须是 JSON 对象");
            if ("headers".equals(key)) for (var header : value.properties()) {
                if (!header.getValue().isString())
                    throw RuleException.field("testInput.headers." + header.getKey(), "测试请求头的值必须是字符串");
            }
            normalized.set(key, value.deepCopy());
        }
        return normalized;
    }

    private static String responseEncoding(JsonNode body, Endpoint current) {
        String value = text(body, "responseEncoding", current == null ? "legacy" : current.responseEncoding);
        if (!Set.of("legacy", "structured").contains(value)) throw RuleException.bad("响应编码只能是 legacy 或 structured", "responseEncoding");
        return value;
    }

    private static String responseShape(JsonNode body, Endpoint current) {
        String fallback = current == null || current.responseShape == null || current.responseShape.isBlank() ? "rows" : current.responseShape;
        if (!body.has("responseShape") || body.path("responseShape").isNull()) return knownShape(fallback);
        JsonNode node = body.path("responseShape");
        if (!node.isString()) throw RuleException.bad("返回外形只能是 rows、array、object", "responseShape");
        return knownShape(node.asString());
    }

    private static String knownShape(String value) {
        String shape = value == null ? "" : value.trim();
        if (shape.equals("rows") || shape.equals("array") || shape.equals("object")) return shape;
        throw RuleException.bad("返回外形只能是 rows、array、object", "responseShape");
    }

    /** 不填或空白用默认。结果码参与草稿修订；发布快照保持原值直到重新测试并发布。 */
    private static String resultText(JsonNode body, String field, String current, String fallback, int max, String label) {
        String kept = current == null || current.isBlank() ? fallback : current;
        if (!body.has(field) || body.path(field).isNull()) return kept;
        JsonNode node = body.path(field);
        if (!node.isString()) throw RuleException.bad(label + "必须是文本", field);
        String value = node.asString().trim();
        if (value.isEmpty()) return fallback;
        if (value.length() > max) throw RuleException.bad(label + "超出允许长度", field);
        return value;
    }

    /** 缺省或 null 沿用已保存的（新建当成空）。空白存成空字符串，调用时仍走 responseShape。非空原样保存，不改写。 */
    private String responseTemplate(JsonNode body, Endpoint current) {
        String fallback = current == null || current.responseTemplate == null ? "" : current.responseTemplate;
        if (!body.has("responseTemplate") || body.path("responseTemplate").isNull()) return fallback;
        JsonNode node = body.path("responseTemplate");
        if (!node.isString()) throw RuleException.bad("返回外壳必须是文本", "responseTemplate");
        String raw = node.asString();
        if (raw.isBlank()) return "";
        renderer.validateTemplate(raw);
        return raw;
    }

    private static String storedShape(JsonNode node) {
        if (!node.has("responseShape") || node.path("responseShape").isNull() || !node.path("responseShape").isString()) return "rows";
        String shape = node.path("responseShape").asString("").trim();
        if (shape.equals("rows") || shape.equals("array") || shape.equals("object")) return shape;
        return "rows";
    }

    private static String storedResult(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) return fallback;
        return value.asString().trim();
    }

    private static Object scalarOrNull(JsonNode value, String name) {
        return value.isMissingNode() ? null : scalar(value, name);
    }

    private static List<Param> params(JsonNode node) { return params(node, true); }

    private static List<Param> params(JsonNode node, boolean validate) {
        if (node.size() > 200) throw RuleException.bad("参数最多 200 个", "params");
        List<Param> params = new ArrayList<>();
        for (JsonNode item : node) {
            String sourceKey = item.path("sourceKey").asString("").trim();
            String name = item.path("name").asString("").trim();
            String type = item.path("type").asString("").trim();
            if (validate && (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}") || sourceKey.isBlank())) throw RuleException.bad("参数名必须以英文字母或下划线开头，只含英文字母、数字、下划线，最长 63 字符", name.isBlank() ? "params" : name);
            if (!type.matches("string|integer|number|boolean|null|array|json|jsonb")) throw RuleException.bad("参数类型不对", "params");
            boolean required = item.path("required").asBoolean(false);
            boolean nullable = item.has("nullable") ? item.path("nullable").asBoolean() : !required;
            boolean hasDefault = item.path("hasDefault").asBoolean(false);
            if (hasDefault && !item.has("defaultValue")) throw RuleException.bad("参数默认值未设置：" + name, name);
            if (params.stream().anyMatch(param -> param.name().equals(name))) throw RuleException.bad("参数名重复：" + name, name);
            String requestPath = RequestPath.normalize(item.get("requestPath"), name.isBlank() ? "params" : name);
            Param param = new Param(sourceKey, name, type, required, nullable, hasDefault,
                    scalarOrNull(item.path("defaultValue"), name), item.path("description").asString(""),
                    scalarOrNull(item.path("exampleValue"), name), item.path("itemType").asString(null), requestPath);
            if (validate) ParamBinder.validateDefinition(param);
            params.add(param);
        }
        return List.copyOf(params);
    }

    private void applyProof(Source source, Draft draft) {
        Proof proof = proofAfter(draft, source.invalidatedAt);
        if (proof == null) source.status = "untested";
        else {
            source.status = "connected";
            source.connectedAt = STAMP.format(proof.at.atZone(TAIPEI));
            source.forceStale = false;
        }
    }

    private Proof proofAfter(Draft draft, Instant after) {
        String fingerprint = fingerprint(draft);
        Proof found = null;
        for (Proof proof : proofs) {
            if (!proof.fingerprint.equals(fingerprint)) continue;
            if (after != null && !proof.at.isAfter(after)) continue;
            found = proof;
        }
        return found;
    }

    private boolean changed(Source source, Draft draft) {
        boolean passwordSame = draft.password.equals(secrets.decrypt(source.passwordCipher));
        return !source.host.equals(draft.host) || source.port != draft.port || !source.database.equals(draft.database) || !source.schema.equals(draft.schema) || !source.username.equals(draft.username) || !source.options.equals(draft.options) || !source.dbType.equals(draft.dbType) || !passwordSame;
    }

    private Draft draft(JsonNode body, Source current) {
        String name = requiredName(body, "数据源名称");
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

    private static Map<String, String> parseOptions(String raw) {
        Map<String, String> options = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return options;
        for (String part : raw.split("[,;\\n]")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            if (eq <= 0) throw RuleException.bad("选项要写成 key=value", "options");
            String key = item.substring(0, eq).trim();
            String value = item.substring(eq + 1).trim();
            if (!Set.of("sslmode", "connectTimeout", "socketTimeout", "ApplicationName", "tcpKeepAlive").contains(key)) {
                throw RuleException.bad("不接受这个连接选项", "options");
            }
            options.put(key, value);
        }
        return options;
    }

    private static String fingerprint(Draft draft) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String material = String.join("\n", draft.dbType, draft.host, String.valueOf(draft.port), draft.database, draft.schema, draft.username, draft.password, draft.options);
            return Base64.getEncoder().encodeToString(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean publishedConfigMatches(Endpoint endpoint) {
        PublishedSnapshot snap = endpoint.publishedSnapshot;
        return snap != null && configStamp(endpoint).equals(configStamp(snap.method, snap.path, snap.sql, snap.timeoutSec,
                snap.maxReturnRows, snap.maxAffectedRows, snap.jsonExample, snap.datasourceId, snap.params) + "\n" + responseConfig(snap) + workflowStamp(snap.mode,snap.workflow,snap.responseMapping));
    }

    private static final ObjectMapper FINGERPRINT_JSON = new ObjectMapper();
    private static String workflowStamp(String mode, JsonNode workflow, JsonNode mapping) {
        return "script".equals(mode) ? "" : "\n" + mode + "\n" + canonicalWorkflow(workflow) + "\n" + canonicalWorkflow(mapping);
    }
    /** PostgreSQL JSONB reorders object keys; configuration identity must not depend on that order. */
    private static JsonNode canonicalWorkflow(JsonNode value) {
        if (value == null) return FINGERPRINT_JSON.nullNode();
        if (value.isObject()) {
            ObjectNode result = FINGERPRINT_JSON.createObjectNode();
            value.properties().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> result.set(entry.getKey(), canonicalWorkflow(entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = FINGERPRINT_JSON.createArrayNode();
            for (JsonNode item : value) result.add(canonicalWorkflow(item));
            return result;
        }
        return value;
    }

    private static String configStamp(Endpoint endpoint) {
        return configStamp(endpoint.method, endpoint.path, endpoint.sql, endpoint.timeoutSec, endpoint.maxReturnRows, endpoint.maxAffectedRows, endpoint.jsonExample, endpoint.datasourceId, endpoint.params) + "\n" + responseConfig(endpoint) + workflowStamp(endpoint.mode,endpoint.workflow,endpoint.responseMapping);
    }

    private static String configStamp(String method, String path, String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, String jsonExample, String datasourceId, List<Param> params) {
        String blob = String.join("\n", method, path, sql, String.valueOf(timeoutSec), String.valueOf(maxReturnRows), String.valueOf(maxAffectedRows), jsonExample, String.valueOf(datasourceId), String.valueOf(params));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return Base64.getEncoder().encodeToString(digest.digest(blob.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean routePathMatches(Endpoint item, String endpointPath) {
        if (item.path.equals(endpointPath)) return true;
        return item.publishedSnapshot != null && item.publishedSnapshot.path.equals(endpointPath);
    }

    private String buildCallUrl(Endpoint endpoint) {
        App app = requireApp(endpoint.appId);
        String method = endpoint.publishedSnapshot != null ? endpoint.publishedSnapshot.method : endpoint.method;
        String path = endpoint.publishedSnapshot != null ? endpoint.publishedSnapshot.path : endpoint.path;
        return method + " http://127.0.0.1:" + listenPort + "/api/open/" + app.code + path;
    }

    private Map<String, Object> appView(App app) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", app.id); view.put("name", app.name); view.put("code", app.code); view.put("endpointCount", endpoints.stream().filter(endpoint -> endpoint.appId.equals(app.id)).count()); view.put("createdAt", app.createdAt); view.put("updatedAt", app.updatedAt);
        return view;
    }

    private Map<String, Object> sourceView(Source source) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", source.id); view.put("name", source.name); view.put("dbType", source.dbType);
        view.put("host", source.host); view.put("port", source.port); view.put("database", source.database);
        view.put("schema", source.schema); view.put("username", source.username); view.put("options", source.options);
        view.put("status", source.status); view.put("connectedAt", source.connectedAt); view.put("references", referenceViews(source));
        view.put("createdAt", source.createdAt); view.put("updatedAt", source.updatedAt);
        return view;
    }

    private List<Map<String, Object>> referenceViews(Source source) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Endpoint endpoint : endpoints) {
            App app = requireApp(endpoint.appId);
            if(source.id.equals(endpoint.datasourceId))refs.add(Map.of("appId",app.id,"appName",app.name,"endpointId",endpoint.id,"endpointName",endpoint.name,"path",endpoint.path,"mode",endpoint.mode,"kind","draft"));
            List<PublishedSnapshot> snapshots=new ArrayList<>(endpoint.revisionHistory);
            if(endpoint.publishedSnapshot!=null)snapshots.add(endpoint.publishedSnapshot);
            for(PublishedSnapshot revision:snapshots)if("workflow".equals(revision.mode)&&source.id.equals(revision.datasourceId))
                refs.add(Map.of("appId",app.id,"appName",app.name,"endpointId",endpoint.id,"endpointName",endpoint.name,"path",revision.path,"mode","workflow","kind","revision","revisionId",revision.revisionId));
        }
        for(JsonNode asset:sqlAssets())for(JsonNode revision:asset.path("revisions"))if(source.id.equals(revision.path("datasourceId").asString())) {
            String appId=asset.path("appId").asString();App app=requireApp(appId);
            refs.add(Map.of("appId",appId,"appName",app.name,"sqlAssetId",asset.path("id").asString(),"sqlAssetCode",asset.path("code").asString(),"sqlRevision",revision.path("revision").asInt(),"endpointName",asset.path("name").asString(),"path","","kind","sqlAsset"));
        }
        return refs;
    }

    private boolean hasCurrentTest(Endpoint endpoint) {
        return "passed".equals(endpoint.testStatus) && endpoint.testedRevisionId != null
                && endpoint.testedRevisionId.equals(endpoint.revisionId) && endpoint.testedSourceVersion != null
                && sources.stream().anyMatch(source -> source.id.equals(endpoint.datasourceId)
                    && "connected".equals(source.status) && source.configVersion == endpoint.testedSourceVersion);
    }

    private Map<String, Object> endpointSummary(Endpoint endpoint) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", endpoint.id); view.put("appId", endpoint.appId); view.put("name", endpoint.name);
        view.put("path", endpoint.path); view.put("method", endpoint.method); view.put("datasourceId", endpoint.datasourceId);
        String datasourceName = "";
        if (endpoint.datasourceId != null) {
            datasourceName = sources.stream().filter(source -> source.id.equals(endpoint.datasourceId)).map(source -> source.name).findFirst().orElse("");
        }
        view.put("datasourceName", datasourceName);
        view.put("testStatus", endpoint.testStatus);
        view.put("testCurrent", hasCurrentTest(endpoint));
        view.put("published", endpoint.published);
        view.put("publishedAt", endpoint.publishedAt);
        view.put("responseEncoding", endpoint.responseEncoding);
        view.put("responseShape", endpoint.responseShape == null || endpoint.responseShape.isBlank() ? "rows" : endpoint.responseShape);
        view.put("hasTemplate", endpoint.responseTemplate != null && !endpoint.responseTemplate.isBlank());
        view.put("rowVersion", endpoint.rowVersion);
        view.put("revisionId", endpoint.revisionId);
        return view;
    }

    private Map<String, Object> endpointView(Endpoint endpoint) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", endpoint.id); view.put("appId", endpoint.appId); view.put("name", endpoint.name);
        view.put("path", endpoint.path); view.put("method", endpoint.method); view.put("contentType", endpoint.contentType);
        view.put("datasourceId", endpoint.datasourceId); view.put("jsonExample", endpoint.jsonExample);
        view.put("testInput", endpoint.testInput == null ? null : endpoint.testInput.deepCopy());
        view.put("mode",endpoint.mode); view.put("workflow",endpoint.workflow); view.put("responseMapping",endpoint.responseMapping);
        view.put("params", endpoint.params);
        view.put("sql", endpoint.sql); view.put("timeoutSec", endpoint.timeoutSec); view.put("maxReturnRows", endpoint.maxReturnRows); view.put("maxAffectedRows", endpoint.maxAffectedRows);
        view.put("responseEncoding", endpoint.responseEncoding);
        view.put("responseShape", endpoint.responseShape == null || endpoint.responseShape.isBlank() ? "rows" : endpoint.responseShape);
        view.put("responseTemplate", endpoint.responseTemplate == null ? "" : endpoint.responseTemplate);
        view.put("successCode", shown(endpoint.successCode, "0000"));
        view.put("successMessage", shown(endpoint.successMessage, "成功"));
        view.put("failureCode", shown(endpoint.failureCode, "9999"));
        view.put("failureMessage", shown(endpoint.failureMessage, "失败"));
        view.put("testStatus", endpoint.testStatus);
        view.put("testCurrent", hasCurrentTest(endpoint));
        view.put("testedStamp", endpoint.testedStamp);
        view.put("testedAt", endpoint.testedAt);
        view.put("testedRevisionId", endpoint.testedRevisionId);
        view.put("revisionId", endpoint.revisionId);
        view.put("outputFields", endpoint.outputFields);
        view.put("published", endpoint.published);
        view.put("publishedAt", endpoint.publishedAt);
        view.put("publishedRevisionId", endpoint.publishedRevisionId);
        view.put("publishedContract", publishedContract(endpoint));
        view.put("draftDiffersFromPublished", endpoint.published && endpoint.publishedStamp != null && !publishedConfigMatches(endpoint));
        view.put("callUrl", endpoint.published ? buildCallUrl(endpoint) : null);
        view.put("rowVersion", endpoint.rowVersion);
        view.put("lastTest", endpoint.lastTest == null ? null : mapper.readTree(endpoint.lastTest));
        view.put("createdAt", endpoint.createdAt); view.put("updatedAt", endpoint.updatedAt);
        return view;
    }

    /** Public request/response configuration of the active immutable revision, without execution details. */
    private Map<String, Object> publishedContract(Endpoint endpoint) {
        PublishedSnapshot snapshot = endpoint.publishedSnapshot;
        if (!endpoint.published || snapshot == null) return null;
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("revisionId", snapshot.revisionId);
        if("workflow".equals(snapshot.mode)) {contract.put("mode",snapshot.mode); contract.put("workflow",snapshot.workflow); contract.put("responseMapping",snapshot.responseMapping);}
        contract.put("method", snapshot.method);
        contract.put("path", snapshot.path);
        contract.put("contentType", snapshot.contentType);
        contract.put("jsonExample", snapshot.jsonExample);
        contract.put("params", mapper.valueToTree(snapshot.params));
        contract.put("responseEncoding", snapshot.responseEncoding);
        contract.put("responseShape", snapshot.responseShape);
        contract.put("responseTemplate", snapshot.responseTemplate);
        contract.put("successCode", snapshot.successCode);
        contract.put("successMessage", snapshot.successMessage);
        contract.put("failureCode", snapshot.failureCode);
        contract.put("failureMessage", snapshot.failureMessage);
        return contract;
    }

    private App requireApp(String id) { return apps.stream().filter(app -> app.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("应用不存在")); }
    private synchronized Endpoint testConfiguration(String appId, String id) {
        Endpoint current = requireEndpoint(appId, id);
        Endpoint copy = new Endpoint(current.id,current.appId,current.name,current.path,current.method,current.contentType,
                current.datasourceId,current.jsonExample,List.copyOf(current.params),current.sql,current.timeoutSec,
                current.maxReturnRows,current.maxAffectedRows,current.createdAt);
        copy.mode=current.mode; copy.workflow=current.workflow; copy.responseMapping=current.responseMapping; copy.frozenWorkflow=current.frozenWorkflow;
        copy.revisionId=current.revisionId;
        copy.responseShape=current.responseShape; copy.responseTemplate=current.responseTemplate;
        copy.responseEncoding=current.responseEncoding;
        copy.successCode=current.successCode; copy.successMessage=current.successMessage;
        copy.failureCode=current.failureCode; copy.failureMessage=current.failureMessage;
        return copy;
    }

    private synchronized Source sourceSnapshot(String id) {
        Source current = requireSource(id);
        Source copy = new Source(current.id,current.name,current.dbType,current.host,current.port,current.database,current.schema,
                current.username,current.options,current.status,current.connectedAt,current.createdAt,current.updatedAt);
        copy.passwordCipher = current.passwordCipher;
        copy.configVersion = current.configVersion;
        copy.forceStale = current.forceStale;
        copy.invalidatedAt = current.invalidatedAt;
        return copy;
    }

    private Source requireSource(String id) { return sources.stream().filter(source -> source.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("数据源不存在")); }
    private Endpoint requireEndpoint(String appId, String id) { requireApp(appId); return endpoints.stream().filter(endpoint -> endpoint.appId.equals(appId) && endpoint.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("接口不存在")); }
        private String requiredCode(JsonNode body, String ignoreId) {
        String code = body.path("code").asString("").trim();
        if (!code.matches("[A-Za-z][A-Za-z0-9_-]*")) throw RuleException.bad("标识要用字母开头，只能含字母、数字、下划线和中划线", "code");
        if (apps.stream().anyMatch(app -> app.code.equals(code) && (ignoreId == null || !app.id.equals(ignoreId)))) throw RuleException.bad("标识已存在", "code");
        return code;
    }

    private static String requiredName(JsonNode body, String label) { String name = body.path("name").asString("").trim(); if (!NAME.matcher(name).matches()) throw RuleException.bad(label + "只接受 1 到 40 个字母、数字、_、-", "name"); return name; }
    private static String text(JsonNode body, String field, String fallback) { return body.has(field) && !body.path(field).isNull() ? body.path(field).asString(fallback == null ? "" : fallback) : fallback; }
    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }
    private static int number(JsonNode body, String field, int fallback, int min, int max, String label) { if (!body.has(field) || body.path(field).isNull()) return fallback; if (!body.path(field).isNumber()) throw RuleException.bad(label + "必须是整数", field); int value = body.path(field).asInt(); if (value < min || value > max) throw RuleException.bad(label + "超出允许范围", field); return value; }
    private static List<String> strings(Object value) { if (!(value instanceof List<?> list)) return List.of(); return list.stream().map(String::valueOf).toList(); }
    private static String now() { return STAMP.format(Instant.now().atZone(TAIPEI)); }
    private static String id() { return java.util.UUID.randomUUID().toString(); }

    private void load() throws Exception {
        if (!Files.exists(file)) return;
        loadRoot((ObjectNode) mapper.readTree(Files.readString(file)));
    }

    private void loadRoot(ObjectNode root) {
        catalogExtras = root.deepCopy();
        apps.clear(); sources.clear(); endpoints.clear();
        for (JsonNode node : root.path("apps")) apps.add(new App(node.path("id").asString(), node.path("name").asString(), node.path("code").asString(), node.path("createdAt").asString(), node.path("updatedAt").asString()));
        for (JsonNode node : root.path("sources")) {
            Source source = sourceNode(node);
            sources.add(source);
        }
        for (JsonNode node : root.path("endpoints")) {
            Endpoint endpoint = endpointNode(node);
            if (root.path("schemaVersion").asInt(1) < 2 && endpoint.published && endpoint.publishedSnapshot != null) {
                PublishedSnapshot snap = endpoint.publishedSnapshot;
                // Legacy live codes overrode the old snapshot. Freeze that effective behavior once; history is untouched.
                endpoint.publishedSnapshot = new PublishedSnapshot(snap.revisionId, snap.stamp, snap.method, snap.path, snap.contentType,
                        snap.datasourceId, snap.sql, snap.params, snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows,
                        snap.responseShape, snap.responseTemplate, endpoint.successCode, endpoint.successMessage,
                        endpoint.failureCode, endpoint.failureMessage, snap.jsonExample, snap.responseEncoding);
            }
            endpoints.add(endpoint);
        }
    }

    private Source sourceNode(JsonNode node) {
            Source source = new Source(node.path("id").asString(), node.path("name").asString(), node.path("dbType").asString(), node.path("host").asString(), node.path("port").asInt(), node.path("database").asString(), node.path("schema").asString(), node.path("username").asString(), node.path("options").asString(""), node.path("status").asString(), node.path("connectedAt").isNull() ? null : node.path("connectedAt").asString(), node.path("createdAt").asString(), node.path("updatedAt").asString());
            source.passwordCipher = node.path("passwordCipher").asString();
            source.forceStale = node.path("forceStale").asBoolean(false);
            source.configVersion = node.path("configVersion").asLong(1);
            source.invalidatedAt = node.path("invalidatedAt").isNull() || node.path("invalidatedAt").asString().isBlank() ? null : Instant.parse(node.path("invalidatedAt").asString());
        return source;
    }

    private Endpoint endpointNode(JsonNode node) {
        List<Param> params = params(node.path("params"), false);
        List<String> fields = new ArrayList<>();
        for (JsonNode item : node.path("outputFields")) fields.add(item.asString());
        Endpoint endpoint = new Endpoint(node.path("id").asString(), node.path("appId").asString(), node.path("name").asString(), node.path("path").asString(), node.path("method").asString(), node.path("contentType").asString(), node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(), node.path("jsonExample").asString(""), params, node.path("sql").asString(""), node.path("timeoutSec").asInt(), node.path("maxReturnRows").asInt(), node.path("maxAffectedRows").asInt(), node.path("createdAt").asString());
        endpoint.testInput = testInput(node.get("testInput"));
        endpoint.mode=node.path("mode").asString("script"); endpoint.workflow=node.get("workflow"); endpoint.responseMapping=node.get("responseMapping"); endpoint.frozenWorkflow=node.get("frozenWorkflow");
        endpoint.extensions = node.isObject() ? ((ObjectNode)node).deepCopy() : null;
        endpoint.updatedAt = node.path("updatedAt").asString();
        endpoint.testedSourceVersion = node.path("testedSourceVersion").isNumber() ? node.path("testedSourceVersion").asLong() : null;
        endpoint.testStatus = node.path("testStatus").asString("untested");
        endpoint.testedStamp = node.path("testedStamp").isNull() || node.path("testedStamp").asString().isBlank() ? null : node.path("testedStamp").asString();
        endpoint.testedAt = node.path("testedAt").isNull() || node.path("testedAt").asString().isBlank() ? null : node.path("testedAt").asString();
        endpoint.testedRevisionId = node.path("testedRevisionId").isNull() || node.path("testedRevisionId").asString().isBlank() ? null : node.path("testedRevisionId").asString();
        endpoint.revisionId = node.path("revisionId").isNull() || node.path("revisionId").asString().isBlank() ? id() : node.path("revisionId").asString();
        endpoint.outputFields = fields;
        endpoint.lastTest = node.path("lastTest").isNull() ? null : node.path("lastTest").asString();
        endpoint.published = node.path("published").asBoolean(false);
        JsonNode publishedAt = node.path("publishedAt");
        endpoint.publishedAt = publishedAt.isMissingNode() || publishedAt.isNull() || publishedAt.asString().isBlank() ? null : publishedAt.asString();
        JsonNode publishedStamp = node.path("publishedStamp");
        endpoint.publishedStamp = publishedStamp.isMissingNode() || publishedStamp.isNull() || publishedStamp.asString().isBlank() ? null : publishedStamp.asString();
        endpoint.publishedRevisionId = node.path("publishedRevisionId").isNull() || node.path("publishedRevisionId").asString().isBlank() ? null : node.path("publishedRevisionId").asString();
        endpoint.responseEncoding = node.path("responseEncoding").asString("legacy");
        endpoint.responseShape = storedShape(node);
        JsonNode template = node.path("responseTemplate");
        endpoint.responseTemplate = template.isString() ? template.asString() : "";
        endpoint.successCode = storedResult(node, "successCode", "0000");
        endpoint.successMessage = storedResult(node, "successMessage", "成功");
        endpoint.failureCode = storedResult(node, "failureCode", "9999");
        endpoint.failureMessage = storedResult(node, "failureMessage", "失败");
        if (node.path("publishedSnapshot").isObject()) {
            endpoint.publishedSnapshot = readSnapshot(node.path("publishedSnapshot"));
        } else if (endpoint.published && endpoint.publishedStamp != null) {
            // 旧目录无 snapshot：用当前字段重建，保证演示已发布接口仍可调
            endpoint.publishedSnapshot = snapshotOf(endpoint, endpoint.publishedStamp);
        }
        endpoint.rowVersion = node.path("rowVersion").isNumber() ? node.path("rowVersion").asLong(1L) : 1L;
        if (endpoint.rowVersion < 1) endpoint.rowVersion = 1;
        endpoint.revisionHistory = new ArrayList<>();
        if (node.path("revisionHistory").isArray()) {
            for (JsonNode item : node.path("revisionHistory")) {
                if (item.isObject()) endpoint.revisionHistory.add(readSnapshot(item));
            }
        } else if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null) {
            // 旧目录无历史：用已发布快照作为可回退起点
            endpoint.revisionHistory.add(endpoint.publishedSnapshot);
        }
        return endpoint;
    }

    private void save() {
        try {
            ObjectNode root = catalogExtras == null ? mapper.createObjectNode() : catalogExtras.deepCopy();
            root.put("schemaVersion", 2);
            ArrayNode appNodes = root.putArray("apps");
            for (App app : apps) appNodes.addObject().put("id", app.id).put("name", app.name).put("code", app.code).put("createdAt", app.createdAt).put("updatedAt", app.updatedAt);
            ArrayNode sourceNodes = root.putArray("sources");
            for (Source source : sources) {
                ObjectNode node = sourceNodes.addObject();
                node.put("id", source.id).put("name", source.name).put("dbType", source.dbType).put("host", source.host).put("port", source.port).put("database", source.database).put("schema", source.schema).put("username", source.username).put("options", source.options).put("passwordCipher", source.passwordCipher).put("status", source.status).put("forceStale", source.forceStale);
                if (source.connectedAt == null) node.putNull("connectedAt"); else node.put("connectedAt", source.connectedAt);
                if (source.invalidatedAt == null) node.putNull("invalidatedAt"); else node.put("invalidatedAt", source.invalidatedAt.toString());
                node.put("configVersion", source.configVersion);
                node.put("createdAt", source.createdAt).put("updatedAt", source.updatedAt);
            }
            ArrayNode endpointNodes = root.putArray("endpoints");
            for (Endpoint endpoint : endpoints) endpointNodes.add(mapper.valueToTree(endpointRecord(endpoint)));
            Set<String> livePoolKeys = new java.util.HashSet<>();
            for (Source source : sources) livePoolKeys.add(source.id + "@" + source.configVersion);
            for (Endpoint endpoint : endpoints) if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.frozenSource != null) {
                JsonNode frozen = endpoint.publishedSnapshot.frozenSource;
                livePoolKeys.add(frozen.path("id").asString() + "@" + frozen.path("configVersion").asLong(1));
            }
            pools.retainKeys(livePoolKeys);
            if (catalogSession != null) catalogSession.save(root);
            else Files.writeString(file, mapper.writeValueAsString(root));
        } catch (Exception e) {
            throw new IllegalStateException("无法保存目录", e);
        }
    }

    private Map<String, Object> endpointRecord(Endpoint endpoint) {
        Map<String, Object> row = endpoint.extensions == null ? new LinkedHashMap<>() : mapper.convertValue(endpoint.extensions, OBJECT_MAP);
        row.putAll(endpointView(endpoint));
        row.remove("testCurrent");
        row.remove("publishedContract");
        row.put("lastTest", endpoint.lastTest);
        row.put("publishedStamp", endpoint.publishedStamp);
        row.put("publishedRevisionId", endpoint.publishedRevisionId);
        row.put("revisionId", endpoint.revisionId);
        row.put("testedAt", endpoint.testedAt);
        row.put("testedRevisionId", endpoint.testedRevisionId);
        row.put("frozenWorkflow",endpoint.frozenWorkflow);
        row.put("testedSourceVersion", endpoint.testedSourceVersion);
        row.put("rowVersion", endpoint.rowVersion);
        if (endpoint.publishedSnapshot != null) row.put("publishedSnapshot", snapshotMap(endpoint.publishedSnapshot));
        else row.remove("publishedSnapshot");
        row.remove("revisionHistory");
        if (endpoint.revisionHistory != null && !endpoint.revisionHistory.isEmpty()) {
            List<Map<String, Object>> hist = new ArrayList<>();
            for (PublishedSnapshot snap : endpoint.revisionHistory) hist.add(snapshotMap(snap));
            row.put("revisionHistory", hist);
        }
        return row;
    }

    private Map<String, Object> snapshotMap(PublishedSnapshot snap) {
        Map<String, Object> row = snap.extensions == null ? new LinkedHashMap<>() : mapper.convertValue(snap.extensions, OBJECT_MAP);
        if (snap.frozenSource != null) row.put("frozenSource", snap.frozenSource);
        row.put("revisionId", snap.revisionId);
        row.put("mode",snap.mode); row.put("workflow",snap.workflow); row.put("responseMapping",snap.responseMapping); row.put("frozenWorkflow",snap.frozenWorkflow);
        row.put("stamp", snap.stamp);
        row.put("method", snap.method);
        row.put("path", snap.path);
        row.put("contentType", snap.contentType);
        row.put("datasourceId", snap.datasourceId);
        row.put("sql", snap.sql);
        row.put("params", snap.params);
        row.put("timeoutSec", snap.timeoutSec);
        row.put("maxReturnRows", snap.maxReturnRows);
        row.put("maxAffectedRows", snap.maxAffectedRows);
        row.put("responseEncoding", snap.responseEncoding);
        row.put("responseShape", snap.responseShape);
        row.put("responseTemplate", snap.responseTemplate);
        row.put("successCode", snap.successCode);
        row.put("successMessage", snap.successMessage);
        row.put("failureCode", snap.failureCode);
        row.put("failureMessage", snap.failureMessage);
        row.put("jsonExample", snap.jsonExample);
        return row;
    }

    private PublishedSnapshot readSnapshot(JsonNode node) {
        List<Param> params = params(node.path("params"), false);
        PublishedSnapshot snapshot = new PublishedSnapshot(
                node.path("revisionId").asString(null),
                node.path("stamp").asString(null),
                node.path("method").asString("POST"),
                node.path("path").asString("/"),
                node.path("contentType").asString("application/json"),
                node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(null),
                node.path("sql").asString(""),
                List.copyOf(params),
                node.path("timeoutSec").asInt(5),
                node.path("maxReturnRows").asInt(1000),
                node.path("maxAffectedRows").asInt(1),
                storedShape(node),
                node.path("responseTemplate").asString(""),
                storedResult(node, "successCode", "0000"),
                storedResult(node, "successMessage", "成功"),
                storedResult(node, "failureCode", "9999"),
                storedResult(node, "failureMessage", "失败"),
                node.path("jsonExample").asString(""),
                node.path("responseEncoding").asString("legacy")
        );
        snapshot.mode=node.path("mode").asString("script"); snapshot.workflow=node.get("workflow"); snapshot.responseMapping=node.get("responseMapping"); snapshot.frozenWorkflow=node.get("frozenWorkflow");
        snapshot.extensions = ((ObjectNode)node).deepCopy();
        if (node.path("frozenSource").isObject()) snapshot.frozenSource = ((ObjectNode) node.path("frozenSource")).deepCopy();
        return snapshot;
    }

    public Map<String, Object> listCalls(String appId, String endpointId, int limit, int offset) { return catalogOperation(() -> listCallsLocal(appId, endpointId, limit, offset)); }
    public List<Map<String, Object>> listApps() { return catalogOperation(() -> listAppsLocal()); }
    public Map<String, Object> getApp(String id) { return catalogOperation(() -> getAppLocal(id)); }
    public Map<String, Object> createApp(JsonNode body) { return catalogOperation(() -> createAppLocal(body)); }
    public Map<String, Object> updateApp(String id, JsonNode body) { return catalogOperation(() -> updateAppLocal(id, body)); }
    public void deleteApp(String id) { catalogOperation(() -> { deleteAppLocal(id); return null; }); }
    public List<Map<String, Object>> listSources() { return catalogOperation(() -> listSourcesLocal()); }
    public Map<String, Object> getSource(String id) { return catalogOperation(() -> getSourceLocal(id)); }
    public List<Map<String, Object>> references(String id) { return catalogOperation(() -> referencesLocal(id)); }
    public Map<String, Object> testConnection(JsonNode body) { return catalogOperation(() -> testConnectionLocal(body)); }
    public Map<String, Object> createSource(JsonNode body) { return catalogOperation(() -> createSourceLocal(body)); }
    public Map<String, Object> updateSource(String id, JsonNode body) { return catalogOperation(() -> updateSourceLocal(id, body)); }
    public Map<String, Object> invalidate(String id) { return catalogOperation(() -> invalidateLocal(id)); }
    public Map<String, Object> invalidateActive(String id) { return catalogOperation(() -> invalidateActiveLocal(id)); }
    public Map<String, Object> deleteSource(String id, boolean force) { return catalogOperation(() -> deleteSourceLocal(id, force)); }
    public List<Map<String, Object>> listEndpoints(String appId) { return catalogOperation(() -> listEndpointsLocal(appId)); }
    public Map<String, Object> getEndpoint(String appId, String id) { return catalogOperation(() -> getEndpointLocal(appId, id)); }
    public Map<String, Object> createEndpoint(String appId, JsonNode body) { return catalogOperation(() -> createEndpointLocal(appId, body)); }
    public Map<String, Object> updateEndpoint(String appId, String id, JsonNode body) { return catalogOperation(() -> updateEndpointLocal(appId, id, body)); }
    public void deleteEndpoint(String appId, String id) { catalogOperation(() -> { deleteEndpointLocal(appId, id); return null; }); }
    public Map<String, Object> testEndpoint(String appId, String id, JsonNode body) { return executionOperation(request -> request.testEndpointLocal(appId, id, body)); }
    /** Trusted in-process helper; HTTP callers must use the revision-guarded overload. */
    public Map<String, Object> publish(String appId, String id) { return catalogOperation(() -> publishLocal(appId, id)); }
    public Map<String, Object> publish(String appId, String id, JsonNode request) {
        JsonNode expected = request == null ? null : request.get("expectedRevisionId");
        if (expected == null || !expected.isString() || expected.asString().isBlank()) {
            throw RuleException.bad("发布必须提供已测试并确认的 expectedRevisionId", "expectedRevisionId");
        }
        String expectedRevisionId = expected.asString();
        return catalogOperation(() -> {
            synchronized (this) {
                Endpoint current = requireEndpoint(appId, id);
                if (!expectedRevisionId.equals(current.revisionId)) {
                    RuleException error = new RuleException(409,
                            "接口草稿已变化，本次未发布。请重新加载并确认测试版本。",
                            "expectedRevisionId", null, null, null, "PUBLISH_REVISION_CONFLICT");
                    error.details.put("expectedRevisionId", expectedRevisionId);
                    error.details.put("currentRevisionId", current.revisionId);
                    error.details.put("ok", false);
                    error.details.put("blocked", true);
                    error.details.put("blockReasons", List.of(Map.of("code", "PUBLISH_REVISION_CONFLICT", "message", error.getMessage())));
                    throw error;
                }
                return publishLocal(appId, id);
            }
        });
    }
    public Map<String, Object> offline(String appId, String id) { return catalogOperation(() -> offlineLocal(appId, id)); }
    public Map<String, Object> rollback(String appId, String id, JsonNode body) { return catalogOperation(() -> rollbackLocal(appId, id, body)); }
    public List<Map<String, Object>> listRevisions(String appId, String id) { return catalogOperation(() -> listRevisionsLocal(appId, id)); }
    private ArrayNode sqlAssets() {
        if(catalogExtras==null)catalogExtras=mapper.createObjectNode();
        if(!catalogExtras.path("sqlAssets").isArray())catalogExtras.putArray("sqlAssets");
        return (ArrayNode)catalogExtras.get("sqlAssets");
    }
    private void validateAssetSource(JsonNode body) {
        Source source=requireSource(body.path("datasourceId").asString());
        if(!"connected".equals(source.status))throw RuleException.bad("数据源还没连接成功");
    }
    public List<JsonNode> listSqlAssets(String appId) { return catalogOperation(()->{requireApp(appId);List<JsonNode> result=new ArrayList<>();for(JsonNode a:sqlAssets())if(a.path("appId").asString().equals(appId))result.add(a.deepCopy());return result;}); }
    public JsonNode getSqlAsset(String appId,String id) { return catalogOperation(()->{requireApp(appId);return SqlAssetLibrary.get(sqlAssets(),appId,id).deepCopy();}); }
    public JsonNode createSqlAsset(String appId,JsonNode body) { return catalogOperation(()->{requireApp(appId);validateAssetSource(body);JsonNode asset=SqlAssetLibrary.create(sqlAssets(),appId,body);save();return asset;}); }
    public JsonNode updateSqlAsset(String appId,String id,JsonNode body) { return catalogOperation(()->{requireApp(appId);validateAssetSource(body);JsonNode asset=SqlAssetLibrary.update(sqlAssets(),appId,id,body);save();return asset;}); }
    public JsonNode sqlAssetRevisions(String appId,String id) { return getSqlAsset(appId,id).path("revisions"); }
    private boolean usesAsset(JsonNode workflow,String code) {if(workflow==null)return false;for(JsonNode step:workflow.path("steps"))if(code.equals(step.path("sqlAssetCode").asString()))return true;return false;}
    private List<Map<String,Object>> assetReferences(String appId,String id) {
        String code=SqlAssetLibrary.get(sqlAssets(),appId,id).path("code").asString();List<Map<String,Object>> refs=new ArrayList<>();
        for(Endpoint e:endpoints)if(e.appId.equals(appId)){
            if(usesAsset(e.workflow,code))refs.add(Map.of("endpointId",e.id,"name",e.name,"revisionId",e.revisionId,"kind","draft"));
            if(e.publishedSnapshot!=null&&usesAsset(e.publishedSnapshot.workflow,code))refs.add(Map.of("endpointId",e.id,"name",e.name,"revisionId",e.publishedSnapshot.revisionId,"kind","published"));
            for(PublishedSnapshot r:e.revisionHistory)if(usesAsset(r.workflow,code))refs.add(Map.of("endpointId",e.id,"name",e.name,"revisionId",r.revisionId,"kind","history"));
        }return refs;
    }
    public List<Map<String,Object>> sqlAssetReferences(String appId,String id) {return catalogOperation(()->assetReferences(appId,id));}
    public void deleteSqlAsset(String appId,String id) {catalogOperation(()->{var refs=assetReferences(appId,id);if(!refs.isEmpty())throw RuleException.conflict("SQL 资产仍被接口修订引用",Map.of("references",refs));SqlAssetLibrary.remove(sqlAssets(),appId,id);save();return null;});}
    public Map<String,Object> testSqlAsset(String appId,String id,JsonNode body) {return executionOperation(p->{
        JsonNode a=SqlAssetLibrary.get(p.sqlAssets(),appId,id);JsonNode r=SqlAssetLibrary.resolve(p.sqlAssets(),appId,a.path("code").asString(),body.path("revision").asInt(a.path("latestRevision").asInt()));
        Source source=p.sourceSnapshot(r.path("datasourceId").asString());if(!"connected".equals(source.status))throw RuleException.bad("数据源还没连接成功");
        return p.execute(source,r.path("sql").asString(),"POST",WorkflowEngine.parameters(r.path("params")),payload(body.path("payload")),5,1000,1000,new ResponseRenderer.Config("rows","","0000","成功","9999","失败","structured"));
    });}
    private static Map<String,Object> rawQuery(String query) {
        Map<String,Object> result=new LinkedHashMap<>();if(query==null||query.isBlank())return result;
        for(String pair:query.split("&")){String[] kv=pair.split("=",2);String key=java.net.URLDecoder.decode(kv[0],StandardCharsets.UTF_8);if(result.containsKey(key))throw RuleException.bad("查询参数不可重复："+key);result.put(key,java.net.URLDecoder.decode(kv.length==2?kv[1]:"",StandardCharsets.UTF_8));}return result;
    }
    private Map<String,Object> workflowTestResult(WorkflowEngine.Result r) {
        Map<String,Object> out=new LinkedHashMap<>();out.put("committed",r.committed());out.put("rolledBack",r.rolledBack());out.put("transactionStatus",r.transactionStatus());out.put("outcome",r.ok()?"passed":"unknown".equals(r.transactionStatus())?"unknown":"failed");out.put("testedAt",now());out.put("limitExceeded",null);out.put("statements",List.of());out.put("outputFields",List.of());out.put("workflowSteps",r.steps());out.put("failedStep",r.failedStep());out.put("code",r.code());out.put("message",r.error());out.put("responsePreview",renderer.preview(r.ok()?200:"TIMEOUT".equals(r.code())?504:"unknown".equals(r.transactionStatus())?500:400,r.ok()?r.body():Map.of("message",r.error()==null?"执行失败":r.error())));return out;
    }
    private static Map<String,Object> workflowContext(String requestId,String method,String path) {
        return Map.of("requestId",com.lingye.server.support.RequestIds.resolve(requestId),"method",method,"path",path,"serverTime",Instant.now().toString());
    }
    private Map<String,Object> testWorkflow(String appId,String id,JsonNode body,Endpoint saved,String requestId) {
        ObjectNode merged=mapper.valueToTree(endpointView(saved));for(var entry:body.properties())merged.set(entry.getKey(),entry.getValue());
        Endpoint temporary=endpointFrom(appId,id,merged,saved);Source source=sourceSnapshot(temporary.datasourceId);long version=source.configVersion;
        Map<String,Object> requestBody=payload(body.path("payload"));Map<String,Object> query=body.path("query").isObject()?payload(body.path("query")):"GET".equals(temporary.method)?requestBody:Map.of();
        long deadline=System.nanoTime()+temporary.timeoutSec*1_000_000_000L;
        var result=workflowTestResult(WorkflowEngine.execute(temporary.frozenWorkflow,new WorkflowEngine.Request(requestBody,query,payload(body.path("headers")),workflowContext(requestId,temporary.method,"/api/open/"+requireApp(appId).code+temporary.path)),new ScriptExecutor.Limits(temporary.timeoutSec,temporary.maxReturnRows,temporary.maxAffectedRows),sessions.open(source,secrets,temporary.timeoutSec),false,temporary.responseEncoding,deadline));
        return catalogOperation(()->{synchronized(this){Endpoint current=requireEndpoint(appId,id);
            boolean matches=Objects.equals(current.revisionId,saved.revisionId)&&configStamp(temporary).equals(configStamp(current))&&!body.path("draft").asBoolean(false)&&(!body.has("revisionId")||saved.revisionId.equals(body.path("revisionId").asString()))&&sources.stream().anyMatch(s->s.id.equals(temporary.datasourceId)&&s.configVersion==version&&"connected".equals(s.status));
            result.put("draft",!matches);result.put("revisionId",saved.revisionId);result.put("testedRevisionId",matches?current.revisionId:null);
            if(matches){current.testStatus=String.valueOf(result.get("outcome"));current.testedAt=String.valueOf(result.get("testedAt"));current.testedRevisionId=current.revisionId;current.testedStamp=current.revisionId;current.testedSourceVersion=version;
                Map<String,Object> summary=new LinkedHashMap<>(result);summary.remove("responsePreview");summary.remove("workflowSteps");current.lastTest=mapper.writeValueAsString(summary);save();}
            return result;
        }});
    }

    public Map<String,Object> testEndpoint(String appId,String id,JsonNode body,String requestId) {return executionOperation(p->p.testEndpointLocal(appId,id,body,requestId));}
    public Object openInvoke(String method,String path,JsonNode body,String address,String query,Map<String,Object> headers,String requestId) {return executionOperation(p->p.openInvokeLocal(method,path,body,address,query,headers,requestId));}
    public Object openInvoke(String method,String path,JsonNode body,String address,String query,Map<String,Object> headers) { return executionOperation(p -> p.openInvokeLocal(method,path,body,address,query,headers)); }
    public Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body) { return executionOperation(request -> request.openInvokeLocal(httpMethod, appCodeAndPath, body)); }
    public Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress) { return executionOperation(request -> request.openInvokeLocal(httpMethod, appCodeAndPath, body, clientAddress)); }
    public Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress, String queryString) { return executionOperation(request -> request.openInvokeLocal(httpMethod, appCodeAndPath, body, clientAddress, queryString)); }
    public Object openFailure(String appCodeAndPath, String reason) { return catalogOperation(() -> openFailureLocal(appCodeAndPath, reason)); }
    public Object openFailure(String appCodeAndPath, String reason, String errorId) { return catalogOperation(() -> openFailureLocal(appCodeAndPath, reason, errorId)); }

    public static final class App {
        public final String id; public String name; public String code; public final String createdAt; public String updatedAt;
        App(String id, String name, String code, String createdAt) { this(id, name, code, createdAt, createdAt); }
        App(String id, String name, String code, String createdAt, String updatedAt) { this.id = id; this.name = name; this.code = code; this.createdAt = createdAt; this.updatedAt = updatedAt; }
    }

    public static final class Source {
        public final String id; public String name; public String dbType; public String host; public int port; public String database; public String schema; public String username; public String options; public long configVersion = 1; public String passwordCipher = ""; public String status = "untested"; public boolean forceStale; public Instant invalidatedAt; public String connectedAt; public final String createdAt; public String updatedAt;
        Source(String id, Draft draft, String now) { this(id, draft.name, draft.dbType, draft.host, draft.port, draft.database, draft.schema, draft.username, draft.options, "untested", null, now, now); }
        Source(String id, String name, String dbType, String host, int port, String database, String schema, String username, String options, String status, String connectedAt, String createdAt, String updatedAt) { this.id = id; this.name = name; this.dbType = dbType; this.host = host; this.port = port; this.database = database; this.schema = schema; this.username = username; this.options = options; this.status = status; this.connectedAt = connectedAt; this.createdAt = createdAt; this.updatedAt = updatedAt; }
    }

    public record Param(String sourceKey, String name, String type, boolean required, boolean nullable,
                        boolean hasDefault, Object defaultValue, String description, Object exampleValue, String itemType,
                        String requestPath) {
        public Param {
            if (requestPath != null && requestPath.isBlank()) requestPath = null;
        }

        public Param(String sourceKey, String name, String type, boolean required, boolean nullable,
                     boolean hasDefault, Object defaultValue, String description, Object exampleValue, String itemType) {
            this(sourceKey, name, type, required, nullable, hasDefault, defaultValue, description, exampleValue, itemType, null);
        }

        public Param(String sourceKey, String name, String type, boolean required) {
            this(sourceKey, name, type, required, !required, false, null, "", null, null, null);
        }

        /** 未配置路径时与增加该字段之前的文本一致，避免空路径单独制造新修订。 */
        @Override public String toString() {
            String text = "Param[sourceKey=" + sourceKey + ", name=" + name + ", type=" + type
                    + ", required=" + required + ", nullable=" + nullable + ", hasDefault=" + hasDefault
                    + ", defaultValue=" + defaultValue + ", description=" + description
                    + ", exampleValue=" + exampleValue + ", itemType=" + itemType;
            if (requestPath != null) text += ", requestPath=" + requestPath;
            return text + "]";
        }
    }
    private record Draft(String name, String dbType, String host, int port, String database, String schema, String username, String password, String options) {}
    private record Proof(String fingerprint, Instant at) {}

    public static final class Endpoint {
        public ObjectNode testInput;
        public String mode="script"; public JsonNode workflow, responseMapping, frozenWorkflow;
        private ObjectNode extensions;
        public final String id; public final String appId; public String name; public String path; public String method; public String contentType; public String datasourceId; public String jsonExample; public List<Param> params; public String sql; public int timeoutSec; public int maxReturnRows; public int maxAffectedRows; public String testStatus = "untested"; public String testedStamp; public String testedAt; public Long testedSourceVersion; public String testedRevisionId; public String revisionId; public List<String> outputFields = List.of(); public String lastTest; public boolean published; public String publishedAt; public String publishedStamp; public String publishedRevisionId; public PublishedSnapshot publishedSnapshot; public String responseEncoding = "legacy"; public String responseShape = "rows"; public String responseTemplate = ""; public String successCode = "0000"; public String successMessage = "成功"; public String failureCode = "9999"; public String failureMessage = "失败"; public String createdAt; public String updatedAt; public long rowVersion = 1L; public List<PublishedSnapshot> revisionHistory = new ArrayList<>();
        Endpoint(String id, String appId, String name, String path, String method, String contentType, String datasourceId, String jsonExample, List<Param> params, String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, String createdAt) { this.id = id; this.appId = appId; this.name = name; this.path = path; this.method = method; this.contentType = contentType; this.datasourceId = datasourceId; this.jsonExample = jsonExample; this.params = params; this.sql = sql; this.timeoutSec = timeoutSec; this.maxReturnRows = maxReturnRows; this.maxAffectedRows = maxAffectedRows; this.createdAt = createdAt; this.updatedAt = createdAt; this.revisionId = java.util.UUID.randomUUID().toString(); this.rowVersion = 1L; this.revisionHistory = new ArrayList<>(); }
    }

    /** 发布时不可变调用快照（单次调用只用这份）。 */
    public static final class PublishedSnapshot {
        public String mode="script"; public JsonNode workflow, responseMapping, frozenWorkflow;
        private ObjectNode frozenSource;
        private ObjectNode extensions;
        public final String revisionId; public final String stamp; public final String method; public final String path; public final String contentType; public final String datasourceId; public final String sql; public final List<Param> params; public final int timeoutSec; public final int maxReturnRows; public final int maxAffectedRows; public final String responseEncoding; public final String responseShape; public final String responseTemplate; public final String successCode; public final String successMessage; public final String failureCode; public final String failureMessage; public final String jsonExample;
        public PublishedSnapshot(String revisionId, String stamp, String method, String path, String contentType, String datasourceId, String sql, List<Param> params, int timeoutSec, int maxReturnRows, int maxAffectedRows, String responseShape, String responseTemplate, String successCode, String successMessage, String failureCode, String failureMessage, String jsonExample, String responseEncoding) {
            this.revisionId = revisionId; this.stamp = stamp; this.method = method; this.path = path; this.contentType = contentType; this.datasourceId = datasourceId; this.sql = sql; this.params = params; this.timeoutSec = timeoutSec; this.maxReturnRows = maxReturnRows; this.maxAffectedRows = maxAffectedRows; this.responseShape = responseShape; this.responseTemplate = responseTemplate; this.successCode = successCode; this.successMessage = successMessage; this.failureCode = failureCode; this.failureMessage = failureMessage; this.jsonExample = jsonExample; this.responseEncoding = responseEncoding;
        }
    }
}
