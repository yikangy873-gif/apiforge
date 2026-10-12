package com.lingye.server.api;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.DataSourceService;
import com.lingye.server.sql.ExecutionReport;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.store.Catalog;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

public final class ApiService {
    private final Catalog catalog;
    private final Catalog.FileCatalog files;
    private final DataSourceService dataSources;
    private final Function<Catalog.Source, SqlSession> sessions;
    private final ObjectMapper mapper = new ObjectMapper();

    public ApiService(Catalog catalog, Catalog.FileCatalog files, DataSourceService dataSources, Function<Catalog.Source, SqlSession> sessions) {
        this.catalog = catalog;
        this.files = files;
        this.dataSources = dataSources;
        this.sessions = sessions;
    }

    public static Function<Catalog.Source, SqlSession> jdbcSessions(DataSourceService dataSources) {
        return source -> {
            try {
                var connection = com.lingye.server.datasource.PgConnections.open(source.host(), source.port(), source.database(), source.username(), dataSources.passwordOf(source), source.options());
                return new JdbcSqlSession(connection, source.schema());
            } catch (Exception e) {
                throw RuleException.bad(com.lingye.server.datasource.PgConnections.redact(e.getMessage(), dataSources.passwordOf(source)));
            }
        };
    }

    public Map<String, Object> createBlank() {
        Catalog.Api api = new Catalog.Api(Catalog.newId(), "", "", "POST", "application/json", null, List.of(), null, "", 30, 1000, 1000, false, false, null);
        synchronized (catalog) {
            catalog.apis.add(api);
            files.save(catalog);
        }
        return detail(api);
    }

    public Map<String, Object> preview(String sql, String method) {
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(sql, method == null ? "POST" : method, null);
        return previewBody(prepared);
    }

    public Map<String, Object> parametersFromExample(String raw) {
        JsonNode node = JsonParams.parseObject(raw);
        if (!node.has("example")) throw RuleException.bad("无法按 JSON 解析");
        JsonNode example = node.get("example");
        if (example.isTextual()) example = JsonParams.parseObject(example.asString());
        var generated = JsonParams.fromExample(example);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("parameters", generated.parameters().stream().map(this::paramMap).toList());
        body.put("ignored", generated.ignored());
        return body;
    }

    public Map<String, Object> update(String id, JsonNode body) {
        if (body.has("datasourceIds") || body.path("datasourceId").isArray()) {
            throw RuleException.bad("一个接口只能绑定一个数据源");
        }
        synchronized (catalog) {
            Catalog.Api current = require(id);
            String name = body.has("name") ? body.path("name").asString("") : current.name();
            String path = body.has("path") ? body.path("path").asString("") : current.path();
            String method = (body.has("method") ? body.path("method").asString("POST") : current.method()).toUpperCase();
            if (!method.equals("POST") && !method.equals("GET")) throw RuleException.bad("请求方式只支持 POST 或 GET");
            String contentType = body.has("contentType") ? body.path("contentType").asString("application/json") : current.contentType();
            if (!"application/json".equalsIgnoreCase(contentType)) throw RuleException.bad("Content-Type 必须是 application/json");
            String datasourceId = body.has("datasourceId") ? (body.path("datasourceId").isNull() ? null : body.path("datasourceId").asString()) : current.datasourceId();
            List<JsonParams.Param> parameters = body.has("parameters") ? JsonParams.readParams(body.get("parameters")) : toParams(current.parameters());
            String exampleJson = body.has("example") ? mapper.writeValueAsString(body.get("example")) : current.exampleJson();
            String sql = body.has("sql") ? body.path("sql").asString("") : current.sql();
            int timeout = body.has("timeoutSeconds") ? body.path("timeoutSeconds").asInt() : current.timeoutSeconds();
            int maxRows = body.has("maxRows") ? body.path("maxRows").asInt() : current.maxRows();
            int maxAffected = body.has("maxAffectedRows") ? body.path("maxAffectedRows").asInt() : current.maxAffectedRows();
            new ScriptExecutor.Limits(timeout, maxRows, maxAffected);
            String password = null;
            if (sql != null && !sql.isBlank()) {
                if (datasourceId == null || datasourceId.isBlank()) throw RuleException.bad("一个接口必须选择一个数据源");
                Catalog.Source source = dataSources.requireSource(datasourceId);
                if (!source.connected()) throw RuleException.conflict("数据源未处于已连接状态，不能给接口使用");
                password = dataSources.passwordOf(source);
                ScriptPolicy.prepare(sql, method, password);
            }
            boolean executionChanged = !sql.equals(current.sql()) || !method.equals(current.method()) || !java.util.Objects.equals(datasourceId, current.datasourceId())
                    || timeout != current.timeoutSeconds() || maxRows != current.maxRows() || maxAffected != current.maxAffectedRows()
                    || !parameters.equals(toParams(current.parameters()));
            Catalog.Api updated = new Catalog.Api(current.id(), name, path, method, "application/json", datasourceId, paramMaps(parameters), exampleJson, sql, timeout, maxRows, maxAffected,
                    executionChanged ? false : current.tested(), executionChanged ? false : current.published(), executionChanged ? null : current.outputsJson());
            replace(updated);
            files.save(catalog);
            return detail(updated);
        }
    }

    public Map<String, Object> get(String id) {
        synchronized (catalog) { return detail(require(id)); }
    }

    public List<Map<String, Object>> list() {
        synchronized (catalog) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Catalog.Api api : catalog.apis) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", api.id());
                row.put("name", api.name());
                row.put("path", api.path());
                row.put("method", api.method());
                row.put("datasourceId", api.datasourceId());
                row.put("datasourceName", sourceName(api.datasourceId()));
                row.put("tested", api.tested());
                rows.add(row);
            }
            return rows;
        }
    }

    public Map<String, Object> test(String id, String rawJson) { return run(id, rawJson, false); }

    public Map<String, Object> invoke(String id, String rawJson) { return run(id, rawJson, true); }

    public Map<String, Object> publish(String id) {
        synchronized (catalog) {
            Catalog.Api api = require(id);
            if (!api.tested()) throw RuleException.conflict("整份脚本尚未测试通过，不能发布");
            Catalog.Api updated = new Catalog.Api(api.id(), api.name(), api.path(), api.method(), api.contentType(), api.datasourceId(), api.parameters(), api.exampleJson(), api.sql(), api.timeoutSeconds(), api.maxRows(), api.maxAffectedRows(), true, true, api.outputsJson());
            replace(updated);
            files.save(catalog);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("published", true);
            return body;
        }
    }

    private Map<String, Object> run(String id, String rawJson, boolean formal) {
        Catalog.Api api;
        Catalog.Source source;
        synchronized (catalog) {
            api = require(id);
            if (api.sql() == null || api.sql().isBlank()) throw RuleException.bad("SQL 脚本不能为空");
            if (api.datasourceId() == null) throw RuleException.bad("一个接口必须选择一个数据源");
            source = dataSources.requireSource(api.datasourceId());
            if (!source.connected()) throw RuleException.conflict("数据源未处于已连接状态，不能给接口使用");
        }
        JsonNode body = JsonParams.parseObject(rawJson);
        List<JsonParams.Param> parameters = toParams(api.parameters());
        Map<String, Object> values = JsonParams.values(parameters, body);
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(api.sql(), api.method(), dataSources.passwordOf(source));
        for (String name : prepared.parameters()) {
            if (parameters.stream().noneMatch(param -> param.name().equals(name))) {
                throw RuleException.field(name, "参数 " + name + " 未定义");
            }
        }
        for (ScriptPolicy.Stmt stmt : prepared.statements()) {
            if (stmt.boundSql().contains(api.exampleJson() == null ? "\u0000" : "no-example-splice")) {
                // 示例值只存在 exampleJson，不参与拼接。这里不读取示例值去替换 SQL。
            }
        }
        ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(api.timeoutSeconds(), api.maxRows(), api.maxAffectedRows()), sessions.apply(source), formal);
        if (!formal) {
            synchronized (catalog) {
                Catalog.Api fresh = require(id);
                String outputs = report.ok() ? mapper.writeValueAsString(outputsOf(report)) : null;
                Catalog.Api updated = new Catalog.Api(fresh.id(), fresh.name(), fresh.path(), fresh.method(), fresh.contentType(), fresh.datasourceId(), fresh.parameters(), fresh.exampleJson(), fresh.sql(), fresh.timeoutSeconds(), fresh.maxRows(), fresh.maxAffectedRows(), report.ok(), report.ok() && fresh.published(), outputs);
                replace(updated);
                files.save(catalog);
            }
        }
        Map<String, Object> response = reportMap(report);
        response.put("committed", report.committed());
        response.put("rolledBack", report.rolledBack());
        response.put("attempts", report.attempts());
        response.put("retried", report.retried());
        if (prepared.withNote() != null) response.put("withNote", prepared.withNote());
        if (!report.ok()) {
            RuleException error = report.outcome().equals("未知") ? RuleException.unknown() : (report.limit() != null ? RuleException.limit(report.limit(), report.error()) : RuleException.bad(report.error()));
            error.details.putAll(response);
            throw error;
        }
        response.put("ok", true);
        response.put("outputs", outputsOf(report));
        return response;
    }

    private List<Map<String, Object>> outputsOf(ExecutionReport report) {
        List<Map<String, Object>> outputs = new ArrayList<>();
        for (ExecutionReport.Step step : report.steps()) {
            if (step.columns() == null || step.columns().isEmpty()) continue;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("columns", step.columns());
            one.put("rows", step.rows());
            outputs.add(one);
        }
        return outputs;
    }

    private Map<String, Object> reportMap(ExecutionReport report) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", report.outcome());
        if (report.error() != null) body.put("error", report.error());
        if (report.limit() != null) body.put("limit", report.limit());
        if (report.failedStep() != null) body.put("failedStep", report.failedStep());
        List<Map<String, Object>> steps = new ArrayList<>();
        for (ExecutionReport.Step step : report.steps()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", step.index());
            row.put("ok", step.ok());
            if (step.error() != null) row.put("error", step.error());
            row.put("affected", step.affected());
            row.put("columns", step.columns());
            row.put("rows", step.rows());
            steps.add(row);
        }
        body.put("steps", steps);
        return body;
    }

    private Map<String, Object> previewBody(ScriptPolicy.Prepared prepared) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("parameters", prepared.parameters());
        if (prepared.withNote() != null) body.put("withNote", prepared.withNote());
        List<Map<String, Object>> statements = new ArrayList<>();
        for (ScriptPolicy.Stmt stmt : prepared.statements()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", stmt.index());
            row.put("readWrite", stmt.write() ? "写" : "读");
            row.put("where", stmt.where());
            row.put("parameters", stmt.names());
            row.put("boundSql", stmt.boundSql());
            row.put("outputNames", stmt.outputNames());
            statements.add(row);
        }
        body.put("statements", statements);
        return body;
    }

    private Map<String, Object> detail(Catalog.Api api) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", api.id());
        body.put("name", api.name());
        body.put("path", api.path());
        body.put("method", api.method());
        body.put("contentType", api.contentType());
        body.put("datasourceId", api.datasourceId());
        body.put("datasourceName", sourceName(api.datasourceId()));
        body.put("parameters", api.parameters());
        body.put("example", api.exampleJson() == null ? null : mapper.readTree(api.exampleJson()));
        body.put("sql", api.sql());
        body.put("timeoutSeconds", api.timeoutSeconds());
        body.put("maxRows", api.maxRows());
        body.put("maxAffectedRows", api.maxAffectedRows());
        body.put("tested", api.tested());
        body.put("published", api.published());
        body.put("outputs", api.outputsJson() == null ? null : mapper.readTree(api.outputsJson()));
        return body;
    }

    private String sourceName(String id) {
        if (id == null) return null;
        return catalog.sources.stream().filter(source -> source.id().equals(id)).map(Catalog.Source::name).findFirst().orElse(null);
    }

    private Catalog.Api require(String id) {
        return catalog.apis.stream().filter(api -> api.id().equals(id)).findFirst().orElseThrow(() -> RuleException.bad("接口不存在"));
    }

    private void replace(Catalog.Api api) {
        catalog.apis.removeIf(item -> item.id().equals(api.id()));
        catalog.apis.add(api);
    }

    private List<JsonParams.Param> toParams(List<Map<String, Object>> raw) {
        List<JsonParams.Param> parameters = new ArrayList<>();
        for (Map<String, Object> row : raw) {
            parameters.add(new JsonParams.Param(String.valueOf(row.get("name")), String.valueOf(row.get("type")), Boolean.TRUE.equals(row.get("required"))));
        }
        return parameters;
    }

    private List<Map<String, Object>> paramMaps(List<JsonParams.Param> parameters) {
        return parameters.stream().map(this::paramMap).toList();
    }

    private Map<String, Object> paramMap(JsonParams.Param param) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", param.name());
        row.put("type", param.type());
        row.put("required", param.required());
        return row;
    }
}
