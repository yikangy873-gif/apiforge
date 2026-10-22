package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.PgConnections;
import com.lingye.server.datasource.SourceAdmission;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.engine.TransactionStatus;
import com.lingye.server.idempotency.ExecutionAttempt;
import com.lingye.server.sql.ExecutionDeadline;
import com.lingye.server.sql.ExecutionReport;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ParameterPolicy;
import com.lingye.server.sql.ResultSelector;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sql.SqlSession;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 脚本执行核心：执行期限、业务连接（准入、连接池、开始标记）、SQL + 返回脚本 / 仅 Groovy 的测试执行、
 * 业务 Groovy 的数据库与渲染、失败预览与测试结果整形。测试、试跑与正式调用都经由这里取连接和执行。
 * 连接池由主实例持有：请求视图上的取连接会转到主实例的执行器。
 */
final class ScriptExecution {
    private final Platform platform;
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    private final CatalogStore store;

    ScriptExecution(Platform platform) {
        this.platform = platform;
        this.services = platform.services;
        this.state = platform.state;
        this.views = platform.views;
        this.store = platform.store;
    }

    long operationDeadline(int timeoutSec) {
        return (platform.executionStartedNanos == 0 ? System.nanoTime() : platform.executionStartedNanos) + timeoutSec * 1_000_000_000L;
    }

    SqlSession openSession(Source source, int timeoutSec, long deadline) {
        return openSession(source, timeoutSec, deadline, SourceAdmission.Kind.TEST);
    }

    /** Admission stays outside the marker. begin and execute are the first JDBC side effects. */
    SqlSession publishedSession(Source source, int timeoutSec, long deadline, ExecutionAttempt attempt) {
        SqlSession session = openSession(source, timeoutSec, deadline, SourceAdmission.Kind.PUBLISHED);
        return attempt == null ? session : marking(session, attempt);
    }

    static SqlSession marking(SqlSession session, ExecutionAttempt attempt) {
        return new SqlSession() {
            @Override public void setResponseEncoding(String encoding) { session.setResponseEncoding(encoding); }
            @Override public void setDeadlineNanos(long deadlineNanos) { session.setDeadlineNanos(deadlineNanos); }
            @Override public void begin(int timeoutSeconds) { attempt.markStarted(); session.begin(timeoutSeconds); }
            @Override public SqlSession.QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
                attempt.markStarted();
                return session.execute(sql, params, timeoutSeconds, maxRows);
            }
            @Override public void commit() { session.commit(); }
            @Override public boolean rollback() { return session.rollback(); }
            @Override public void close() { session.close(); }
        };
    }

    SqlSession openSession(Source source, int timeoutSec, long deadline, SourceAdmission.Kind kind) {
        return services.sourceAdmission.open(source.id, kind, deadline, () -> {
            int remaining;
            try { remaining = ExecutionDeadline.remainingSeconds(deadline); }
            catch (com.lingye.server.sql.SqlFault error) { throw ExecutionFaults.timeout(); }
            if (!services.pooledSessions) return services.sessions.open(source, services.secrets, remaining);
            Platform owner = platform.callOwner == null ? platform : platform.callOwner;
            return owner.execution.openPooled(source, deadline, !platform.livePoolKeys().contains(source.id + "@" + source.configVersion), kind);
        });
    }

    SqlSession openPooled(Source source, long deadline, boolean temporary, SourceAdmission.Kind kind) {
        String password = services.secrets.decrypt(source.passwordCipher);
        try {
            PgConnections.requireSafe(source.host, source.port, source.database, source.schema, source.username);
            boolean temporaryTest = temporary && kind == SourceAdmission.Kind.TEST;
            var config = new com.lingye.server.datasource.BusinessDataSourcePool.PoolConfig(
                PgConnections.jdbcUrl(source.host, source.port, source.database, DatasourceRules.parseOptions(source.options)),
                source.username, password, source.schema,
                kind == SourceAdmission.Kind.TEST ? (temporaryTest ? 1 : services.businessSettings.testPoolSize()) : services.businessSettings.maximumPoolSize(),
                kind == SourceAdmission.Kind.TEST ? 0 : services.businessSettings.minimumIdle(), services.businessSettings.connectionWaitMs());
            String key = source.id + "@" + source.configVersion + (kind == SourceAdmission.Kind.TEST ? "#test" : "");
            // Each historical session retires its pool immediately after borrowing. A
            // unique single-connection pool prevents concurrent trials sharing that window.
            if (temporaryTest) key += ":" + java.util.UUID.randomUUID();
            long connectionDeadline = Math.min(deadline, System.nanoTime() + services.businessSettings.connectionWaitMs() * 1_000_000L);
            try {
                while (true) {
                    if (Thread.currentThread().isInterrupted() || connectionDeadline - System.nanoTime() <= 0)
                        throw new java.sql.SQLTimeoutException("等待业务连接超时或取消，尚未开始事务", "57014");
                    try {
                        return new JdbcSqlSession(services.pools.getOrCreate(source.id, key, config, kind, connectionDeadline).borrow(connectionDeadline), source.schema);
                    } catch (com.lingye.server.datasource.PoolRetiredException retired) {
                        // Idle cache eviction may race with the lookup. No connection was
                        // acquired and no SQL began; retry only within the original deadline.
                    }
                }
            }
            finally { if (temporary) services.pools.evict(key); }
        } catch (RuleException error) {
            throw error;
        } catch (java.sql.SQLTimeoutException e) {
            throw ExecutionFaults.timeout();
        } catch (Exception e) {
            throw RuleException.coded(503, "数据库连接失败：" + PgConnections.redact(e.getMessage(), password));
        }
    }

    static void requireReliableAffectedCount(ScriptPolicy.Prepared prepared) {
        for (ScriptPolicy.Stmt statement : prepared.statements()) {
            if (statement.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE) {
                throw RuleException.bad("写入 CTE 等结构无法可靠统计影响行数，已在执行前拒绝");
            }
        }
    }

    Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response) {
        return execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, 200);
    }

    Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response, int successStatus) {
        return execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, successStatus, null);
    }

    Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response, int successStatus, RollbackProbe[] rollbackProbe) {
        return execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, successStatus,
                rollbackProbe, ExecutionResults.requestContext("GET".equals(method) ? Map.of() : payload, "GET".equals(method) ? payload : Map.of(), Map.of()), false);
    }

    Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload,
                                        int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response, int successStatus,
                                        RollbackProbe[] rollbackProbe, Map<String, Object> request, boolean allowExternalCalls) {
        long deadline = operationDeadline(timeout);
        boolean pure = Platform.pureScript("script", sql, response.responseScript());
        com.lingye.server.transform.BusinessScriptDatabase business = null;
        try {
            Platform.validateBusinessMode("script", sql, response.responseScript());
            requireHttpConsent(response, allowExternalCalls);
            ParameterPolicy.validate(sql, method, params);
            if ("GET".equalsIgnoreCase(method)) for (var entry : payload.entrySet()) {
                if (entry.getValue() == null) throw RuleException.bad("GET 查询参数无法表达 null：" + entry.getKey(), entry.getKey());
            }
            Map<String, Object> values = ParamBinder.bind(params, payload);
            var runtime = scriptRuntime(request, values, deadline, allowExternalCalls, method);
            if (com.lingye.server.transform.BusinessGroovy.supports(response.responseScript())) {
                business = businessExecution(source, method, timeout, maxReturn, maxAffected, deadline, false);
                Object rendered = renderBusiness(response.responseScript(), runtime, business, method);
                Map<String, Object> result = ExecutionResults.failedBody(sql, method, "");
                result.put("outcome", "passed");
                result.put("statements", List.of());
                businessTransactionState(result, business);
                result.put("externalCallsPossible", Platform.usesHttp(response));
                result.put("responsePreview", services.renderer.preview(successStatus, rendered));
                return result;
            }
            if (pure) {
                Object rendered = services.renderer.render(response, List.of(), runtime);
                Map<String, Object> result = ExecutionResults.failedBody(sql, method, "");
                result.put("outcome", "passed"); result.put("statements", List.of());
                result.put("transactionStatus", "not_applicable"); result.put("externalCallsPossible", Platform.usesHttp(response));
                result.put("responsePreview", services.renderer.preview(successStatus, rendered));
                return result;
            }
            ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(sql, method, services.secrets.decrypt(source.passwordCipher));
            requireReliableAffectedCount(prepared);
            try (SqlSession session = RollbackProbe.track(openSession(source, timeout, deadline), rollbackProbe)) {
                session.setResponseEncoding(response.responseEncoding());
                Object[] rendered = new Object[1];
                ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(timeout, maxReturn, maxAffected), session, false, r -> rendered[0] = services.renderer.render(response,ResultSelector.select(r).rows(), runtime), deadline);
                Map<String, Object> result = toTestResponse(prepared, report);
                result.put("externalCallsPossible", Platform.usesHttp(response));
                Object previewBody;
                int status;
                if (report.ok()) {
                    status = successStatus;
                    previewBody = rendered[0];
                } else {
                    RuleException error = ExecutionFaults.forReport(report);
                    status = error.status;
                    previewBody = services.renderer.failure(response, error.getMessage(), null);
                    if (previewBody == null) previewBody = Map.of("code", error.resolvedCode(), "message", error.getMessage());
                }
                result.put("responsePreview", services.renderer.preview(status, previewBody));
                return result;
            }
        } catch (RuleException e) {
            if (sourceBusy(e)) throw e;
            Map<String, Object> result = ExecutionResults.failedBody(sql, method, e.getMessage());
            result.put("externalCallsPossible", Platform.usesHttp(response));
            if (business != null) { result.put("statements", List.of()); businessTransactionState(result, business); }
            else if (pure) { result.put("transactionStatus", "not_applicable"); result.put("statements", List.of()); }
            if ("unknown".equals(e.outcome) || "未知".equals(e.outcome)) {
                result.put("outcome", "unknown"); result.put("transactionStatus", "unknown"); result.put("rolledBack", false);
            }
            result.put("responsePreview", failurePreview(response, e));
            result.put("code", e.resolvedCode()); result.put("limitExceeded", "超时".equals(e.limit) ? "timeout" : e.limit);
            if (e.field != null) result.put("field", e.field);
            return result;
        }
    }

    static void businessTransactionState(Map<String,Object> result,
            com.lingye.server.transform.BusinessScriptDatabase business) {
        result.put("transactionStatus", business.transactionStatus());
        result.put("rolledBack", "rolled_back".equals(business.transactionStatus()));
        result.put("committed", business.committedCount() > 0);
        result.put("transactionCount", business.transactionCount());
        result.put("sequenceEffectsPossible", business.sequenceEffectsPossible());
    }

    com.lingye.server.transform.BusinessScriptDatabase businessExecution(Source source, String method,
            int timeout, int maxReturn, int maxAffected, long deadline, boolean published) {
        return businessExecution(source, method, timeout, maxReturn, maxAffected, deadline, published, null);
    }

    com.lingye.server.transform.BusinessScriptDatabase businessExecution(Source source, String method,
            int timeout, int maxReturn, int maxAffected, long deadline, boolean published, ExecutionAttempt attempt) {
        return new com.lingye.server.transform.BusinessScriptDatabase(() -> {
            if (source == null) throw RuleException.field("datasourceId", "Groovy JDBC 脚本需要绑定 default 数据源");
            SqlSession session = openSession(source, timeout, deadline, published ? SourceAdmission.Kind.PUBLISHED : SourceAdmission.Kind.TEST);
            return attempt == null ? session : marking(session, attempt);
        }, published, method, timeout, maxReturn, maxAffected, deadline);
    }

    Object renderBusiness(String script,
            com.lingye.server.transform.GroovyResponseTransform.RuntimeContext runtime,
            com.lingye.server.transform.BusinessScriptDatabase database, String method) {
        return renderBusiness(script, runtime, database, method, null);
    }

    Object renderBusiness(String script,
            com.lingye.server.transform.GroovyResponseTransform.RuntimeContext runtime,
            com.lingye.server.transform.BusinessScriptDatabase database, String method, ExecutionAttempt attempt) {
        if (attempt != null) attempt.markStarted();
        Map<String,Object> request = new LinkedHashMap<>(runtime.request());
        request.put("method", method);
        Object result;
        try {
            result = com.lingye.server.transform.BusinessGroovy.evaluate(script,
                    new com.lingye.server.transform.BusinessGroovy.Context(request, runtime.params(), List.of(),
                            System.getenv().getOrDefault("LINGYE_GROOVY_CURRENT_ENV", "local"),
                            runtime.deadlineNanos(), database, runtime.http()));
        } catch (RuleException error) { throw error; }
        catch (IllegalArgumentException | IllegalStateException error) {
            throw RuleException.bad(error.getMessage() == null ? "业务脚本执行失败" : error.getMessage(), "responseScript");
        }
        ResponseBudget.configured().check(services.mapper, result);
        return result;
    }

    static void requireHttpConsent(ResponseRenderer.Config config, boolean allowed) {
        if (!allowed && Platform.usesHttp(config)) throw new RuleException(400,
                "该脚本包含外部 HTTP 调用，请明确允许本次测试；外部操作无法随 SQL 回滚", null, "responseScript", null, null, "EXTERNAL_CALL_CONFIRMATION_REQUIRED");
    }

    com.lingye.server.transform.GroovyResponseTransform.RuntimeContext scriptRuntime(
            Map<String, Object> request, Map<String, Object> values, long deadline, boolean allowCalls, String method) {
        Map<String, Object> params = new LinkedHashMap<>();
        values.forEach((name, value) -> params.put(name, value instanceof ParamBinder.TypedValue typed ? typed.value() : value));
        return new com.lingye.server.transform.GroovyResponseTransform.RuntimeContext(request, params,
                services.groovyHttp.invoker(deadline, allowCalls, "GET".equalsIgnoreCase(method)), deadline);
    }

    Map<String, Object> failurePreview(ResponseRenderer.Config response, RuleException error) {
        Object body = services.renderer.failure(response, error.getMessage(), error.errorId);
        if (body == null) {
            Map<String,Object> failure = new LinkedHashMap<>();
            failure.put("code", error.resolvedCode());
            failure.put("message", error.getMessage());
            if (error.field != null) failure.put("field", error.field);
            body = failure;
        }
        return services.renderer.preview(error.status, body);
    }

    static boolean sourceBusy(RuleException error) {
        return error.status == 429 && "SOURCE_BUSY".equals(error.resolvedCode());
    }

    Map<String, Object> toTestResponse(ScriptPolicy.Prepared prepared, ExecutionReport report) {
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
            default -> ExecutionFaults.resultBudgetLimit(report.limit()) ? report.limit() : null;
        };
        String message = switch (outcome) {
            case "passed" -> "";
            case "unknown" -> "结果未知，没有自动重试。";
            default -> (limit == null || "maxReturnRows".equals(limit) || ExecutionFaults.resultBudgetLimit(limit)) ? (report.error() == null ? "语句执行失败，已回滚" : report.error()) : "超过的是" + switch (limit) {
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
        body.put("testedAt", Platform.now());
        return body;
    }
}
