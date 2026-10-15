package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.metadata.MetadataService;
import com.lingye.server.metadata.SqlTableReferences;
import com.lingye.server.sql.SqlAnalysis;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static com.lingye.server.sqlagent.AgentJson.*;

/** Local single-user adapter. Access deliberately exposes no SQL execution, save or publish method. */
public final class SqlAgentService implements AutoCloseable {
    public record Source(long revision, String schema) {}
    public interface Access {
        JsonNode endpoint(String appId, String endpointId);
        void app(String appId);
        Source source(String sourceId);
        MetadataService.TableStructure table(String sourceId, String schema, String name, boolean refresh);
        SqlAnalysis.Analysis analyze(JsonNode body);
    }
    @FunctionalInterface public interface Tables {
        MetadataService.TableStructure get(String sourceId, String schema, String name, boolean refresh);
    }
    public static Access platformAccess(Platform platform, Tables tables) {
        return new Access() {
            public void app(String appId) { platform.getApp(appId); }
            public JsonNode endpoint(String appId, String endpointId) { return JSON.valueToTree(platform.getEndpoint(appId, endpointId)); }
            public Source source(String sourceId) { var source = platform.metadataSource(sourceId); return new Source(source.revision(), source.schema()); }
            public MetadataService.TableStructure table(String sourceId, String schema, String name, boolean refresh) { return tables.get(sourceId, schema, name, refresh); }
            public SqlAnalysis.Analysis analyze(JsonNode body) { return platform.analyzeSql(body); }
        };
    }
    private record Prepared(ObjectNode request, JsonNode contextTables, JsonNode savedVersion) {}
    private static final class Snapshot {
        final String app, endpoint, key, inputDigest, originalInputDigest;
        final JsonNode body;
        final long expiresAt;
        final AtomicBoolean creating = new AtomicBoolean();
        volatile Prepared prepared;
        volatile String taskId;
        volatile boolean cancelled;
        Snapshot(String app, String endpoint, String key, JsonNode body, long expiresAt) {
            this.app = app; this.endpoint = endpoint; this.key = key; this.body = body.deepCopy(); this.expiresAt = expiresAt; this.inputDigest = hash(body); this.originalInputDigest = hash(originalInput(body));
        }
    }
    private final SqlAgentSettings settings;
    private final Access access;
    private final AgentGatewayClient gateway;
    private final Clock clock;
    private final Duration preparationBudget;
    private final int capacity;
    private final String csrfToken;
    private final LinkedHashMap<String, Snapshot> snapshots = new LinkedHashMap<>();
    private final ThreadPoolExecutor preparation = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
        Thread thread = new Thread(task, "sql-agent-context"); thread.setDaemon(true); return thread;
    }, new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "sql-agent-snapshot-cleanup"); thread.setDaemon(true); return thread;
    });
    private volatile boolean closed;
    public SqlAgentService(SqlAgentSettings settings, Access access) { this(settings, access, Clock.systemUTC(), Duration.ofSeconds(15), 100); }
    SqlAgentService(SqlAgentSettings settings, Access access, Clock clock, Duration preparationBudget, int capacity) {
        this.settings = settings; this.access = access; this.clock = clock; this.preparationBudget = preparationBudget; this.capacity = capacity;
        this.gateway = new AgentGatewayClient(settings);
        byte[] token = new byte[32]; new java.security.SecureRandom().nextBytes(token); csrfToken = Base64.getUrlEncoder().withoutPadding().encodeToString(token);
        cleanup.scheduleWithFixedDelay(this::expire, 1, 1, TimeUnit.MINUTES);
    }
    public ObjectNode status(LocalRequest request) {
        guard(request, false);
        ObjectNode result = object().put("enabled", settings.enabled && !closed).put("mode", settings.enabled ? "local-single-user" : "disabled")
                .put("message", settings.enabled ? "本机单用户 SQL Agent；应用只修改编辑器草稿" : "SQL Agent 未启用或尚未配置");
        if (settings.enabled && !closed) result.put("csrfToken", csrfToken);
        if (settings.consoleUrl != null) result.put("consoleUrl", settings.consoleUrl);
        return result;
    }
    public ObjectNode create(LocalRequest local, String app, String endpoint, JsonNode body) {
        authorize(local, true); identifiers(app, endpoint); validateCreate(body);
        String key = text(body, "idempotencyKey", 128);
        require(key.matches("[A-Za-z0-9._:-]{8,128}"), "idempotencyKey 必须为 8 至 128 位安全标识");
        String cacheKey = resource(app, endpoint) + ":" + key;
        Snapshot snapshot;
        synchronized (snapshots) {
            expireLocked(); snapshot = snapshots.get(cacheKey);
            if (snapshot != null && !snapshot.inputDigest.equals(hash(body))) throw RuleException.conflict("同一幂等键不能用于不同输入");
            if (snapshot == null) {
                if (snapshots.size() >= capacity) throw busy();
                snapshot = new Snapshot(app, endpoint, key, body, clock.millis() + Duration.ofMinutes(30).toMillis()); snapshots.put(cacheKey, snapshot);
            }
            if (!snapshot.creating.compareAndSet(false, true)) throw busy();
        }
        final Snapshot current = snapshot;
        try {
            if (current.cancelled) throw RuleException.conflict("任务已取消，请使用新请求重新生成");
            // Freeze this prepared body before the first POST. An unknown remote outcome must reuse it byte for byte.
            if (current.prepared == null) current.prepared = bounded(() -> prepare(current, false));
            else resolveSaved(app, endpoint);
            JsonNode created;
            try { created = gateway.create(key, current.prepared.request); }
            catch (RuleException error) {
                // This specific remote rejection precedes admission; corrected answers may reuse the key.
                // Ambiguous outcomes and snapshots with an already known task remain protected.
                if (current.taskId == null && error.status == 413 && "CLARIFICATION_HISTORY_LIMIT".equals(error.code))
                    synchronized (snapshots) { snapshots.remove(cacheKey, current); }
                throw error;
            }
            ObjectNode remote = ownedRemote(created, current, null);
            String id = remote.path("id").asString();
            if (current.taskId != null && !current.taskId.equals(id)) throw unavailable();
            current.taskId = id;
            return visible(remote, current);
        } catch (RuntimeException error) {
            if (current.prepared == null) synchronized (snapshots) { snapshots.remove(cacheKey, current); }
            throw error;
        } finally { current.creating.set(false); }
    }
    public ObjectNode get(LocalRequest local, String app, String endpoint, String taskId) {
        authorize(local, false); Snapshot snapshot = owned(app, endpoint, taskId); resolveSaved(app, endpoint);
        return visible(ownedRemote(gateway.get(taskId, resource(app, endpoint)), snapshot, taskId), snapshot);
    }
    public void cancel(LocalRequest local, String app, String endpoint, String taskId) {
        authorize(local, true); Snapshot snapshot = owned(app, endpoint, taskId); resolveSaved(app, endpoint);
        snapshot.cancelled = true;
        gateway.cancel(taskId, resource(app, endpoint));
    }
    public ObjectNode validate(LocalRequest local, String app, String endpoint, String taskId, JsonNode body) {
        authorize(local, true); fields(body, "draft", "tables");
        Snapshot snapshot = owned(app, endpoint, taskId);
        if (snapshot.cancelled) throw RuleException.conflict("任务已取消，请重新生成");
        if (!canonical(snapshot.body.path("draft")).equals(canonical(body.path("draft"))) || !canonical(snapshot.body.path("tables")).equals(canonical(body.path("tables"))))
            throw RuleException.conflict("草稿或选表已改变，请重新生成");
        return bounded(() -> {
            ObjectNode remote = ownedRemote(gateway.get(taskId, resource(app, endpoint)), snapshot, taskId);
            if (!"ready".equals(remote.path("status").asString()) || !remote.path("validation").path("staticChecksPassed").asBoolean())
                throw RuleException.conflict("任务尚无可应用的已校验提案");
            Prepared refreshed = prepare(snapshot, true);
            if (!refreshed.request.path("sourceRevision").equals(snapshot.prepared.request.path("sourceRevision"))
                    || !refreshed.request.path("contextDigest").equals(snapshot.prepared.request.path("contextDigest")))
                throw RuleException.conflict("保存版本、数据源或表结构已变化，请重新生成");
            ObjectNode result = AgentProposalMapper.validate(remote, body.path("draft"), access);
            // Catch edits made while final static checks ran; no execution or catalog writes occur here.
            if (!refreshed.savedVersion.equals(savedStamp(resolveSaved(app, endpoint))))
                throw RuleException.conflict("校验期间接口保存版本已变化，请重新生成");
            if (snapshot.cancelled || closed) throw RuleException.conflict("任务已取消或服务已关闭");
            if (access.source(body.path("draft").path("datasourceId").asString()).revision() != refreshed.request.path("context").path("datasourceRevision").asLong())
                throw RuleException.conflict("数据源已变化，请重新生成");
            return result;
        });
    }
    private Prepared prepare(Snapshot snapshot, boolean refresh) {
        JsonNode body = snapshot.body, draft = body.path("draft");
        // Resolve lineage only for the first preparation. Retries and validation use this task's frozen projection.
        Snapshot parent = null;
        ObjectNode priorContext = object();
        if (snapshot.prepared != null) {
            copyPriorContext(snapshot.prepared.request.path("context"), priorContext);
        } else if (body.has("refineTaskId") || body.has("previousTaskId")) {
            boolean refining = body.has("refineTaskId");
            String parentId = text(body, refining ? "refineTaskId" : "previousTaskId", 128);
            parent = owned(snapshot.app, snapshot.endpoint, parentId);
            if (parent.cancelled) throw RuleException.conflict("上一轮任务已取消，请重新生成");
            if (!refining && !parent.originalInputDigest.equals(snapshot.originalInputDigest))
                throw RuleException.conflict("澄清续轮的原始输入已改变，请重新生成");
            ObjectNode remote = ownedRemote(gateway.get(parentId, resource(snapshot.app, snapshot.endpoint)), parent, parentId);
            if (refining) {
                if (!"ready".equals(remote.path("status").asString()) || !remote.path("validation").path("staticChecksPassed").asBoolean())
                    throw RuleException.conflict("只能继续修改已完成静态校验的提案");
                priorContext.set("previousProposal", priorProposal(remote.path("result")));
                JsonNode responseExample = body.path("examples").path("responseJson");
                String shape = remote.path("result").path("proposal").path("responseContract").path("shape").asString();
                if (responseExample.isString() && responseExample.equals(parent.body.path("examples").path("responseJson"))
                        && JSON.readTree(responseExample.asString()).isObject() && Set.of("array", "rows").contains(shape))
                    priorContext.put("confirmedResponseShape", shape);
            } else {
                if (!"needs_clarification".equals(remote.path("status").asString()))
                    throw RuleException.conflict("只能回答等待澄清的任务");
                copyPriorContext(parent.prepared.request.path("context"), priorContext);
            }
        }
        JsonNode saved = resolveSaved(snapshot.app, snapshot.endpoint); checkSaved(draft, saved);
        String sourceId = text(draft, "datasourceId", 128);
        Source source = access.source(sourceId);
        LinkedHashMap<String, JsonNode> tables = new LinkedHashMap<>();
        for (JsonNode table : body.path("tables")) addTable(tables, table.path("schema").asString(""), text(table, "name", 128), source.schema());
        var discovered = SqlTableReferences.analyze(draft.path("sql").asString());
        if ("valid".equals(discovered.status())) for (var table : discovered.tables()) addTable(tables, table.schema(), table.name(), source.schema());
        require(!tables.isEmpty() && tables.size() <= 20, "最终必须选择 1 至 20 张表");
        ObjectNode context = object().put("dialect", "postgresql").put("currentSql", draft.path("sql").asString()).put("datasourceRevision", source.revision());
        context.put("requestMethod", draft.path("method").asString()).put("requestPathStyle", "GET".equals(draft.path("method").asString()) ? "flat" : "dotted");
        context.set("requestParameterTypes", JSON.valueToTree(List.of("string", "integer", "number", "boolean")));
        context.set("requirements", body.path("requirements").deepCopy()); context.set("relations", body.path("relations").deepCopy());
        if (body.has("examples")) context.set("examples", SqlAgentExamples.validate(body.path("examples")));
        copyPriorContext(priorContext, context);
        context.set("currentParameters", draft.path("params").deepCopy());
        ObjectNode response = context.putObject("currentResponse");
        for (String key : List.of("jsonExample", "responseShape", "responseTemplate", "responseEncoding")) response.set(key, draft.path(key));
        context.putObject("runtimeContract");
        var structures = context.putArray("tables"); var summaries = JSON.createArrayNode();
        int columns = 0;
        for (JsonNode table : tables.values()) {
            if (Thread.currentThread().isInterrupted()) throw unavailable();
            MetadataService.TableStructure structure;
            try { structure = access.table(sourceId, table.path("schema").asString(), table.path("name").asString(), refresh || body.has("refineTaskId")); }
            catch (RuleException error) { if (error.status == 400 || error.status == 404 || error.status == 429) throw error; throw unavailable(); }
            require(structure.schema().equals(table.path("schema").asString()) && structure.name().equals(table.path("name").asString()), "返回的结构与选表不一致");
            require(!structure.columns().isEmpty(), "所选表缺少真实列结构");
            ObjectNode json = JSON.valueToTree(structure); json.remove("fetchedAt"); structures.add(json);
            columns += structure.columns().size(); require(columns <= 2000, "上下文最多 2000 列");
            summaries.addObject().put("schema", structure.schema()).put("name", structure.name()).put("columnCount", structure.columns().size());
            require(bytes(context) <= 128 * 1024, "结构上下文不能超过 128 KiB");
        }
        require(bytes(context) <= 128 * 1024, "结构上下文不能超过 128 KiB");
        ObjectNode version = object(); version.set("draft", draft); version.set("selectedTables", body.path("tables")); version.set("saved", savedStamp(saved));
        version.put("datasourceRevision", source.revision()); version.set("structure", structures);
        ObjectNode request = object().put("capability", "sql.generate.v1").put("tenantId", settings.tenant).put("actorId", "local-developer")
                .put("resourceRef", resource(snapshot.app, snapshot.endpoint)).put("contextDigest", hash(context)).put("sourceRevision", hash(version));
        request.set("context", context);
        if (parent != null) {
            if (parent.cancelled || !parent.prepared.request.path("sourceRevision").equals(request.path("sourceRevision")))
                throw RuleException.conflict("上一提案的草稿、选表、保存版本、数据源或结构已变化，请重新生成");
            if (body.has("previousTaskId") && !parent.prepared.request.path("contextDigest").equals(request.path("contextDigest")))
                throw RuleException.conflict("续轮的原始上下文已改变，请重新生成");
        }
        if (body.has("previousTaskId")) {
            request.set("previousTaskId", body.path("previousTaskId")); request.set("answers", body.path("answers"));
        }
        if (!savedStamp(saved).equals(savedStamp(resolveSaved(snapshot.app, snapshot.endpoint))) || source.revision() != access.source(sourceId).revision())
            throw RuleException.conflict("准备期间保存版本或数据源已改变，请重新生成");
        require(bytes(request) <= REQUEST_LIMIT, "任务请求不能超过 144 KiB");
        return new Prepared(request, summaries, savedStamp(saved));
    }
    private static ObjectNode originalInput(JsonNode body) {
        ObjectNode input = object();
        for (String key : List.of("draft", "tables", "requirements", "relations", "examples"))
            if (body.has(key)) input.set(key, body.path(key));
        return input;
    }
    private static ObjectNode priorProposal(JsonNode result) {
        require(result.path("requirements").isObject() && result.path("assumptions").isArray() && result.path("proposal").isObject(), "上一提案缺少有效结果");
        ObjectNode projection = object();
        for (String key : List.of("requirements", "assumptions", "proposal")) projection.set(key, result.path(key).deepCopy());
        return projection;
    }
    private static void copyPriorContext(JsonNode from, ObjectNode to) {
        for (String key : List.of("previousProposal", "confirmedResponseShape")) if (from.has(key)) to.set(key, from.path(key).deepCopy());
    }
    private static void addTable(Map<String, JsonNode> tables, String schema, String name, String fallback) {
        schema = schema == null || schema.isBlank() ? (fallback == null || fallback.isBlank() ? "public" : fallback) : schema;
        require(schema.length() <= 128 && name.length() <= 128, "表标识过长");
        tables.putIfAbsent(schema + "\0" + name, object().put("schema", schema).put("name", name));
        require(tables.size() <= 20, "最终最多选择 20 张表");
    }
    private static ObjectNode savedStamp(JsonNode saved) {
        ObjectNode stamp = object();
        for (String key : List.of("rowVersion", "revisionId", "revisionNumber", "sourceRevision", "datasourceId", "mode", "method"))
            if (saved.has(key)) stamp.set(key, saved.path(key));
        return stamp;
    }
    private static void checkSaved(JsonNode draft, JsonNode saved) {
        if (!draft.path("rowVersion").isIntegralNumber() || !saved.path("rowVersion").isIntegralNumber() || draft.path("rowVersion").asLong() != saved.path("rowVersion").asLong())
            throw RuleException.conflict("接口保存版本已变化，请保存或刷新后重新生成");
    }
    private static void validateCreate(JsonNode body) {
        require(bytes(body) <= REQUEST_LIMIT, "请求不能超过 144 KiB"); depth(body, 0);
        fields(body, "idempotencyKey", "draft", "tables", "requirements", "relations", "examples", "refineTaskId", "previousTaskId", "answers");
        if (body.has("examples")) SqlAgentExamples.validate(body.path("examples"));
        require(!(body.has("refineTaskId") && body.has("previousTaskId")), "refineTaskId 与 previousTaskId 不能同时提供");
        if (body.has("refineTaskId")) text(body, "refineTaskId", 128);
        JsonNode draft = body.path("draft");
        fields(draft, "mode", "method", "datasourceId", "rowVersion", "sourceRevision", "sql", "params", "jsonExample", "responseShape", "responseTemplate", "responseEncoding");
        require("script".equals(draft.path("mode").asString()), "SQL Agent 仅支持 SQL 脚本接口");
        require(Set.of("GET", "POST").contains(draft.path("method").asString()), "method 必须为 GET 或 POST");
        for (String name : List.of("sql", "jsonExample", "responseShape", "responseTemplate", "responseEncoding")) require(draft.path(name).isString(), "draft." + name + " 必须为字符串");
        require(draft.path("sql").asString().length() <= 100000 && draft.path("params").isArray() && draft.path("params").size() <= 100, "草稿 SQL 或参数超过限制");
        require(body.path("tables").isArray() && body.path("tables").size() <= 20, "tables 必须为最多 20 项的数组");
        for (JsonNode table : body.path("tables")) { fields(table, "schema", "name"); require(table.path("schema").isString(), "schema 必须为字符串"); text(table, "name", 128); }
        fields(body.path("requirements"), "businessLogic", "inputs", "outputs");
        require(body.path("requirements").path("businessLogic").isString() && body.path("requirements").path("businessLogic").asString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 16384, "业务需求不能超过 16 KiB");
        for (String key : List.of("inputs", "outputs")) stringList(body.path("requirements").path(key), 100, 2000);
        stringList(body.path("relations"), 100, 2000);
        if (body.has("previousTaskId")) {
            text(body, "previousTaskId", 128); require(body.path("answers").isArray() && !body.path("answers").isEmpty() && body.path("answers").size() <= 20, "请填写有界问题回答");
            for (JsonNode answer : body.path("answers")) { fields(answer, "questionId", "value"); text(answer, "questionId", 128); require(answer.path("value").isString() && !answer.path("value").asString().isBlank() && answer.path("value").asString().length() <= 8000, "回答不合法"); }
        } else require(!body.has("answers"), "answers 需要 previousTaskId");
    }
    private static void stringList(JsonNode list, int max, int length) {
        require(list.isArray() && list.size() <= max, "需求列表超过限制");
        for (JsonNode value : list) require(value.isString() && value.asString().length() <= length, "需求列表必须为有界文本");
    }
    private ObjectNode ownedRemote(JsonNode remote, Snapshot snapshot, String expectedId) {
        String id = remote.path("id").asString();
        if (!id.matches("[A-Za-z0-9_-]{1,128}") || (expectedId != null && !expectedId.equals(id))
                || !settings.tenant.equals(remote.path("tenantId").asString()) || !"local-developer".equals(remote.path("actorId").asString())
                || !resource(snapshot.app, snapshot.endpoint).equals(remote.path("resourceRef").asString())
                || !"sql-interface".equals(remote.path("agentId").asString()) || !"sql.generate.v1".equals(remote.path("contractVersion").asString())
                || !"sql-interface-proposal".equals(remote.path("artifactType").asString())) throw RuleException.notFound("任务不存在或不在当前接口范围");
        if (!snapshot.prepared.request.path("sourceRevision").equals(remote.path("sourceRevision")) || !snapshot.prepared.request.path("contextDigest").equals(remote.path("contextDigest")))
            throw RuleException.conflict("任务上下文已变化，请重新生成");
        return (ObjectNode) remote;
    }
    private ObjectNode visible(ObjectNode remote, Snapshot snapshot) {
        ObjectNode result = object();
        // Explicit projection prevents accidental server-only context or credentials from reaching the browser.
        for (String key : List.of("id", "agentId", "contractVersion", "artifactType", "status", "createdAt", "updatedAt", "deadline", "expiresAt", "modelProfileId", "modelVersion", "sourceRevision", "contextDigest", "round", "errorCode", "result", "validation"))
            if (remote.has(key)) result.set(key, remote.path(key).deepCopy());
        if (remote.hasNonNull("errorMessage")) result.put("errorMessage", "Agent 本轮未完成，请检查服务配置或重新生成");
        result.set("contextTables", snapshot.prepared.contextTables);
        if (snapshot.cancelled) { result.put("status", "cancelled"); result.remove("result"); }
        return result;
    }
    private Snapshot owned(String app, String endpoint, String taskId) {
        identifiers(app, endpoint);
        if (taskId == null || !taskId.matches("[A-Za-z0-9_-]{1,128}")) throw RuleException.notFound("任务不存在");
        synchronized (snapshots) {
            expireLocked();
            return snapshots.values().stream().filter(s -> app.equals(s.app) && endpoint.equals(s.endpoint) && taskId.equals(s.taskId)).findFirst()
                    .orElseThrow(() -> RuleException.notFound("本机任务快照不存在或已过期，请重新生成"));
        }
    }
    private void authorize(LocalRequest request, boolean mutate) {
        guard(request, false); if (!settings.enabled || closed) throw unavailable(); if (mutate) guard(request, true);
    }
    private void guard(LocalRequest request, boolean mutate) {
        String address = request.remoteAddress() == null ? "" : request.remoteAddress();
        boolean loopback = address.equals("::1") || address.equals("0:0:0:0:0:0:0:1") || address.matches("127\\.(?:[0-9]{1,3}\\.){2}[0-9]{1,3}");
        String host = request.host() == null ? "" : request.host();
        boolean validHost = host.matches("(?i)(localhost|127\\.0\\.0\\.1|\\[::1\\])(?::[0-9]{1,5})?");
        if (validHost && host.matches(".*:[0-9]+$")) { int port = Integer.parseInt(host.substring(host.lastIndexOf(':') + 1)); validHost = port > 0 && port <= 65535; }
        if (!loopback || !validHost || (request.origin() != null && !settings.origins.contains(request.origin()))
                || (mutate && (request.csrfToken() == null || !MessageDigest.isEqual(csrfToken.getBytes(java.nio.charset.StandardCharsets.UTF_8), request.csrfToken().getBytes(java.nio.charset.StandardCharsets.UTF_8)))))
            throw new RuleException(403, "SQL Agent 仅允许本机受信任工作台请求", null, null, null, null, "SQL_AGENT_LOCAL_ONLY");
    }
    // Draft sessions are ephemeral and live only in the bounded snapshot store. No catalog write.
    private JsonNode resolveSaved(String app, String endpoint) {
        if (endpoint.startsWith("~draft-")) {
            access.app(app);
            return object().put("rowVersion", 0);
        }
        return access.endpoint(app, endpoint);
    }
    private static void identifiers(String app, String endpoint) { require(app != null && endpoint != null && app.matches("[A-Za-z0-9_-]{1,128}") && (endpoint.matches("[A-Za-z0-9_-]{1,128}") || endpoint.matches("~draft-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")), "接口标识不合法"); }
    private static String resource(String app, String endpoint) { return "lingye:" + hash(app + "\0" + endpoint); }
    private <T> T bounded(Callable<T> work) {
        Future<T> future;
        try { future = preparation.submit(work); } catch (RejectedExecutionException error) { throw busy(); }
        try { return future.get(preparationBudget.toMillis(), TimeUnit.MILLISECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (TimeoutException error) { throw unavailable(); }
        catch (ExecutionException error) { if (error.getCause() instanceof RuleException rule) throw rule; throw unavailable(); }
        finally { if (!future.isDone()) future.cancel(true); }
    }
    private void expire() { synchronized (snapshots) { expireLocked(); } }
    private void expireLocked() { snapshots.entrySet().removeIf(e -> e.getValue().expiresAt <= clock.millis()); }
    public void close() { closed = true; cleanup.shutdownNow(); preparation.shutdownNow(); gateway.close(); synchronized (snapshots) { snapshots.clear(); } }
}
