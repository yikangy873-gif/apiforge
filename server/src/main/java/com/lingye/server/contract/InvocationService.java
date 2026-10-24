package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform.InvocationResponse;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.http.PublicBusinessAccess;
import com.lingye.server.idempotency.ExecutionAttempt;
import com.lingye.server.sql.ExecutionReport;
import com.lingye.server.sql.ParameterPolicy;
import com.lingye.server.sql.ResultSelector;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.workflow.WorkflowEngine;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 正式调用：按方法与完整请求路径解析已发布快照（含发布协议与调用通道）、请求体解析、
 * SQL / 业务 Groovy / 流程的正式执行（成功才提交）、失败外壳、调用日志的预留与写入，以及调用幂等。
 * 调用日志与幂等归主实例所有：请求视图上的日志写入转到主实例。执行经由 ScriptExecution；
 * 原先加锁的入口在 Platform 中仍以同步方法包装，锁语义不变。
 */
final class InvocationService {
    private final Platform platform;
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    private final CatalogStore store;

    InvocationService(Platform platform) {
        this.platform = platform;
        this.services = platform.services;
        this.state = platform.state;
        this.views = platform.views;
        this.store = platform.store;
    }

    void recordOpenCall(CallHit hit, String clientAddress, Map<String, Object> requestParams, String outcome, String resultCode, int httpStatus, long durationMs, Integer rowCount, String errorMessage, String errorId, String requestId, Object responseBody, com.lingye.server.store.DurableCallLogStore.Reservation reservation) {
        if (hit == null || !hit.recordable) return;
        if (platform.callOwner != null) {
            platform.callOwner.invocation.recordOpenCall(hit, clientAddress, requestParams, outcome, resultCode, httpStatus, durationMs, rowCount, errorMessage, errorId, requestId, responseBody, reservation);
            return;
        }
        Map<String, Object> row = openCallRow(hit, clientAddress, requestParams, outcome, resultCode, httpStatus, durationMs, rowCount, errorMessage, errorId, requestId, responseBody);
        // 启用日志库后它是唯一的存储，不再写 open-calls.jsonl。
        if (services.callLogDatabase != null) services.callLogDatabase.append(row);
        else services.callLogs.append(row, reservation);
    }

    Map<String, Object> openCallRow(CallHit hit, String clientAddress, Map<String, Object> requestParams, String outcome, String resultCode, int httpStatus, long durationMs, Integer rowCount, String errorMessage, String errorId, String requestId, Object responseBody) {
        return hit.logRow(clientAddress, requestParams, outcome, resultCode, httpStatus, durationMs, rowCount, errorMessage, errorId, requestId, responseBody, services.mapper);
    }

    com.lingye.server.store.DurableCallLogStore.Reservation reserveOpenCall(CallHit hit, String clientAddress, Map<String, Object> requestParams, String requestId) {
        if (services.callLogDatabase != null && services.callLogDatabase.rejecting())
            throw new RuleException(429, "调用日志繁忙，请稍后重试", null, null, null, null, "CALL_LOG_BUSY");
        // 日志库模式没有文件日志的内存预留：等待落盘的日志另有内存上限，超出时按 onBufferFull 丢弃或拒绝。
        if (services.callLogs == null) return null;
        PublishedSnapshot snap = hit.snap;
        String success = Platform.shown(snap.successCode, "0000");
        String failure = Platform.shown(snap.failureCode, "9999");
        String fallback = services.mapper.writeValueAsBytes(success).length >= services.mapper.writeValueAsBytes(failure).length ? success : failure;
        Map<String, Object> skeleton = openCallRow(hit, clientAddress, requestParams, "unknown", fallback, 500,
                Long.MAX_VALUE, Integer.MAX_VALUE, null, "00000000000000000000000000000000", requestId, null);
        long allowance;
        // Masking a shortest sensitive key (pwd) can grow its one-byte value by four
        // bytes, at most half the original JSON size. Existing Map/List code extraction
        // adds at most one space per list element, also at most half its JSON size.
        // Reserve 1.5 responses for each copy, plus bounded diagnostic/envelope slack.
        try { allowance = Math.addExact(Math.multiplyExact(3, ResponseBudget.configured().maxBytes()), 64L * 1024); }
        catch (ArithmeticException tooLarge) { allowance = Long.MAX_VALUE; }
        var reservation = services.callLogs.reserve(skeleton, allowance);
        if (reservation == null) throw new RuleException(429, "调用日志繁忙，请稍后重试", null, null, null, null, "CALL_LOG_BUSY");
        return reservation;
    }

    /** 来源入口、真实客户端 IP（受信代理）、User-Agent、traceparent 与请求体大小。只读请求，不影响执行。 */
    private void describeRequest(CallHit hit, com.lingye.server.http.InvocationChannel channel, String peer, Map<String, Object> headers,
                                 String rawBody, String httpMethod, String queryString) {
        hit.channel = (channel == null ? com.lingye.server.http.InvocationChannel.LOCAL : channel).name().toLowerCase(java.util.Locale.ROOT);
        hit.peerAddress = peer;
        hit.clientIp = services.trustedProxies.clientIp(peer, header(headers, "x-forwarded-for"));
        String agent = header(headers, "user-agent");
        hit.userAgent = agent == null ? null : agent.length() > 256 ? agent.substring(0, 256) : agent;
        String traceparent = header(headers, "traceparent");
        if (traceparent != null && traceparent.matches("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) hit.traceId = traceparent.substring(3, 35);
        String idempotencyKey = header(headers, "idempotency-key");
        if (idempotencyKey != null && idempotencyKey.matches("[A-Za-z0-9._:-]{8,128}")) hit.idempotencyKeyHash = sha256(idempotencyKey);
        if ("GET".equalsIgnoreCase(httpMethod)) hit.requestBytes = queryString == null ? 0 : queryString.getBytes(StandardCharsets.UTF_8).length;
        else if (rawBody != null) hit.requestBytes = rawBody.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String header(Map<String, Object> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, Object> entry : headers.entrySet())
            if (name.equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) return String.valueOf(entry.getValue());
        return null;
    }

    /** 只记已提交、已回滚、结果未知；未使用数据库或事务未开始记为空。 */
    private static String transaction(String status) {
        return "committed".equals(status) || "rolled_back".equals(status) || "unknown".equals(status) ? status : null;
    }

    private static void applyEffects(CallHit hit, Map<String, Object> effects) {
        if (effects == null || effects.isEmpty()) return;
        String status = transaction(String.valueOf(effects.get("transactionStatus")));
        if (status != null) hit.transactionStatus = status;
        if (effects.get("externalCallsAttempted") instanceof Number calls && calls.intValue() > 0) hit.externalCalls = calls.intValue();
    }

    static Long affectedOf(ExecutionReport report) {
        long affected = 0;
        boolean any = false;
        for (ExecutionReport.Step step : report.steps()) {
            if (step.affected() != null) { any = true; affected += step.affected(); }
        }
        return any ? affected : null;
    }

    static int countOf(ExecutionReport report, List<Map<String, Object>> rows) {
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

    static String codeOf(Object presented, String fallback) {
        if (presented instanceof ObjectNode object && object.has("code") && !object.path("code").isNull()) return object.path("code").asString();
        if (presented instanceof Map<?, ?> map && map.get("code") != null) return String.valueOf(map.get("code"));
        return fallback;
    }

    /** 已发布接口的正式调用。请求体就是业务 JSON，不是测试用的 payload 包裹。成功才提交。外形只影响成功时的正文。 */
    Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body) {
        return openInvoke(httpMethod, appCodeAndPath, body, null, null);
    }

    Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress) {
        return openInvoke(httpMethod, appCodeAndPath, body, clientAddress, null);
    }

    /**
     * @param queryString GET 时从 query 绑定同名参数（契约 03 §3）；POST 等仍用 body。
     */
    Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress, String queryString) {
        return openInvoke(httpMethod,appCodeAndPath,body,clientAddress,queryString,Map.of());
    }

    Object openInvoke(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers) {
        return openInvoke(httpMethod,appCodeAndPath,body,clientAddress,queryString,headers,null);
    }

    Object openInvoke(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers,String requestId) {
        return dispatch(httpMethod, "/api/open/" + appCodeAndPath, body, null, clientAddress, queryString, headers, requestId, com.lingye.server.http.InvocationChannel.LOCAL, null).body();
    }

    InvocationResponse openHttp(String httpMethod, String rawPath, String rawBody, String clientAddress, String queryString, Map<String, Object> headers, String requestId, com.lingye.server.http.InvocationChannel channel, ExecutionAttempt attempt) {
        try {
            return dispatch(httpMethod, rawPath, null, rawBody, clientAddress, queryString, headers, requestId, channel, attempt);
        } catch (RuleException e) {
            RuleException err = e.errorId == null ? e.withErrorId() : e;
            Object shell = err.responseShell != null ? err.responseShell : failureShell(null, err);
            return new InvocationResponse(err.status, shell);
        } catch (RuntimeException e) {
            RuleException mapped = platform.classifyUnexpected(e);
            platform.logError(mapped.errorId, e);
            return new InvocationResponse(mapped.status, failureShell(null, mapped));
        }
    }

    /** 同一次目录快照里按 method + 完整 requestPath 解析，成功和错误都只用这份发布快照。 */
    InvocationResponse dispatch(String httpMethod, String requestPath, JsonNode parsed, String rawBody, String clientAddress, String queryString, Map<String, Object> headers, String requestId, com.lingye.server.http.InvocationChannel channel, ExecutionAttempt attempt) {
        requestId = com.lingye.server.support.RequestIds.resolve(requestId);
        long started = System.currentTimeMillis();
        CallHit hit = new CallHit();
        hit.requestPath = requestPath;
        describeRequest(hit, channel, clientAddress, headers, rawBody, httpMethod, queryString);
        Map<String, Object> requestParams = Map.of();
        com.lingye.server.store.DurableCallLogStore.Reservation logReservation = null;
        InvocationEffects effects = new InvocationEffects(attempt);
        try {
            resolveCall(hit, httpMethod, requestPath, channel);
            PublishedSnapshot snap = hit.snap;
            Platform.validateBusinessMode(snap.mode, snap.sql, snap.responseScript);
            if (rawBody != null && (hit.requestBytes != null ? hit.requestBytes : rawBody.getBytes(StandardCharsets.UTF_8).length) > 1_000_000) {
                throw RuleException.coded(413, "请求过大");
            }
            JsonNode node = parsed != null ? parsed : parseCallBody(rawBody);
            if ("workflow".equals(snap.mode)) {
                // 数据源和执行失败前记下 body 与 query。引擎仍接收原始 payload 与 query，不记录 headers。
                Map<String, Object> captured = new LinkedHashMap<>();
                captured.put("body", Platform.payload(node));
                captured.put("query", rawQuery(queryString));
                requestParams = Platform.maskParams(captured);
            }
            boolean pure = Platform.pureScript(snap.mode, snap.sql, snap.responseScript);
            hit.mode = "workflow".equals(snap.mode) ? "workflow" : snap.sql == null || snap.sql.isBlank() ? "groovy" : "sql";
            Source source = null;
            if (!pure) {
                if (snap.datasourceId == null || snap.datasourceId.isBlank()) throw misconfigured("请先选择数据源");
                hit.datasourceId = snap.datasourceId;
                source = snap.frozenSource != null ? platform.sourceNode(snap.frozenSource) : platform.sourceSnapshot(snap.datasourceId);
                if (!"connected".equals(Platform.activeStatus(source))) throw RuleException.coded(503, "数据库不可用：数据源还没连接成功");
            }
            Map<String, Object> safeHeaders = headers == null ? Map.of() : headers;
            if ("workflow".equals(snap.mode)) {
                logReservation = reserveOpenCall(hit, clientAddress, requestParams, requestId);
                long deadline = platform.execution.operationDeadline(snap.timeoutSec);
                var result = WorkflowEngine.execute(snap.frozenWorkflow, new WorkflowEngine.Request(Platform.payload(node), rawQuery(queryString), safeHeaders, ExecutionResults.workflowContext(requestId, httpMethod, hit.requestPath)), new ScriptExecutor.Limits(snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows), platform.execution.publishedSession(source, snap.timeoutSec, deadline, attempt), true, snap.responseEncoding, deadline);
                hit.transactionStatus = transaction(result.transactionStatus());
                if (!result.ok()) throw new RuleException(workflowStatus(result.code(), result.transactionStatus()), result.error(), result.failedStep(), null, "unknown".equals(result.transactionStatus()) ? "未知" : null, null, result.code());
                recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(result.body(), Platform.shown(snap.successCode, "0000")), snap.successHttpStatus, System.currentTimeMillis() - started, null, null, null, requestId, result.body(), logReservation);
                return new InvocationResponse(snap.successHttpStatus, result.body());
            }
            Map<String, Object> payload;
            if ("GET".equalsIgnoreCase(httpMethod)) payload = ParamBinder.payloadFromQuery(snap.params, queryString);
            else payload = Platform.payload(node);
            requestParams = Platform.maskParams(payload);
            Map<String, Object> values = ParamBinder.bind(snap.params, payload);
            logReservation = reserveOpenCall(hit, clientAddress, requestParams, requestId);
            long deadline = platform.execution.operationDeadline(snap.timeoutSec);
            var runtime = effects.observe(platform.execution.scriptRuntime(ExecutionResults.requestContext("GET".equalsIgnoreCase(httpMethod) ? Map.of() : Platform.payload(node), rawQuery(queryString), safeHeaders), values, deadline, true, httpMethod));
            if (com.lingye.server.transform.BusinessGroovy.supports(snap.responseScript)) {
                var business = platform.execution.businessExecution(source, snap.method, snap.timeoutSec, snap.maxReturnRows,
                        snap.maxAffectedRows, deadline, true, attempt);
                effects.database = business;
                Object presented = platform.execution.renderBusiness(snap.responseScript, runtime, business, snap.method, attempt);
                hit.affectedRows = (long) business.affectedRows();
                applyEffects(hit, effects.snapshot());
                recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(presented, Platform.shown(snap.successCode, "0000")),
                        snap.successHttpStatus, System.currentTimeMillis() - started, business.affectedRows(), null, null,
                        requestId, presented, logReservation);
                return new InvocationResponse(snap.successHttpStatus, presented);
            }
            if (pure) {
                ParameterPolicy.validate(snap.sql, snap.method, snap.params);
                Object presented = services.renderer.render(snap.responseConfig(), List.of(), runtime);
                applyEffects(hit, effects.snapshot());
                recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(presented, Platform.shown(snap.successCode, "0000")), snap.successHttpStatus, System.currentTimeMillis() - started, null, null, null, requestId, presented, logReservation);
                return new InvocationResponse(snap.successHttpStatus, presented);
            }
            try {
                ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(snap.sql, snap.method, services.secrets.decrypt(source.passwordCipher));
                ScriptExecution.requireReliableAffectedCount(prepared);
                ParameterPolicy.validate(snap.sql, snap.method, snap.params);
                try (SqlSession session = platform.execution.publishedSession(source, snap.timeoutSec, deadline, attempt)) {
                    session.setResponseEncoding(snap.responseEncoding);
                    Object[] rendered = new Object[1];
                    ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows), session, true, r -> rendered[0] = services.renderer.render(snap.responseConfig(), ResultSelector.select(r).rows(), runtime), deadline);
                    if (!report.ok() || !"成功".equals(report.outcome()) || !report.committed()) throw ExecutionFaults.forReport(report);
                    List<Map<String, Object>> rows = ResultSelector.select(report).rows();
                    Object presented = rendered[0];
                    hit.returnedRows = rows.size();
                    hit.affectedRows = affectedOf(report);
                    hit.transactionStatus = "committed";
                    recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(presented, Platform.shown(snap.successCode, "0000")), snap.successHttpStatus, System.currentTimeMillis() - started, countOf(report, rows), null, null, requestId, presented, logReservation);
                    platform.note("endpoint.invoke", hit.endpoint.name, "ok");
                    return new InvocationResponse(snap.successHttpStatus, presented);
                }
            } catch (RuleException e) {
                throw e.errorId == null ? e.withErrorId() : e;
            } catch (RuntimeException e) {
                RuleException mapped = platform.classifyUnexpected(e);
                platform.logError(mapped.errorId, e);
                throw mapped;
            }
        } catch (RuntimeException error) {
            RuleException mapped = error instanceof RuleException rule ? rule : platform.classifyUnexpected(error);
            if (!(error instanceof RuleException)) platform.logError(mapped.errorId, error);
            RuleException err = mapped.errorId == null ? mapped.withErrorId() : mapped;
            Map<String, Object> executionEffects = effects.snapshot();
            if (!executionEffects.isEmpty()) err.details.put("executionEffects", executionEffects);
            hit.errorCode = err.resolvedCode();
            applyEffects(hit, executionEffects);
            if ("unknown".equals(err.outcome) || "未知".equals(err.outcome)) hit.transactionStatus = "unknown";
            if ("CALL_LOG_BUSY".equals(err.resolvedCode())) err.responseShell = failureShell(null, err);
            else if (err.responseShell == null) err.responseShell = failureShell(hit.snap, err);
            if (!executionEffects.isEmpty() && services.mapper.valueToTree(err.responseShell) instanceof ObjectNode errorBody) {
                errorBody.set("executionEffects", services.mapper.valueToTree(executionEffects));
                err.responseShell = errorBody;
            }
            err.responseShell = com.lingye.server.support.RequestIds.attach(err.responseShell, requestId);
            // No transaction began. As with HTTP-lane refusals, do not make overload
            // rejection wait for durable business-journal I/O while holding an HTTP slot.
            // 不逐条记录的拒绝（不存在、方法不对、协议不符、繁忙）按分钟计数，见方案第 8 节。
            if (!hit.recordable || ScriptExecution.sourceBusy(err) || "CALL_LOG_BUSY".equals(err.resolvedCode()))
                countRejection(channel, hit.transportDenied ? "PROTOCOL_MISMATCH" : err.resolvedCode(), hit.endpoint == null ? null : hit.endpoint.id);
            if (ScriptExecution.sourceBusy(err) || "CALL_LOG_BUSY".equals(err.resolvedCode())) throw err;
            String outcome = effects.unknown() || "unknown".equals(err.outcome) || "未知".equals(err.outcome) || (err.getMessage() != null && err.getMessage().contains("结果未知")) ? "unknown" : "failed";
            if (hit.recordable) {
                recordOpenCall(hit, clientAddress, requestParams, outcome, codeOf(err.responseShell, hit.snap == null ? null : Platform.shown(hit.snap.failureCode, "9999")), err.status, System.currentTimeMillis() - started, null, err.getMessage(), err.errorId, requestId, err.responseShell, logReservation);
            }
            if (hit.endpoint != null) platform.note("endpoint.invoke", hit.endpoint.name, outcome);
            throw err;
        } finally {
            if (logReservation != null) logReservation.close();
        }
    }

    /** 与原 Platform 同步方法同锁：在所属实例的目录快照上解析调用目标。 */
    void resolveCall(CallHit hit, String httpMethod, String requestPath, com.lingye.server.http.InvocationChannel channel) {
        synchronized (platform) {
            PublishedRoutes.Choice choice = choose(channel, httpMethod, requestPath);
            if (choice.key == null || choice.denied) {
                hit.transportDenied = choice.denied;
                throw notFound();
            }
            hit.requestPath = choice.key;
            List<Endpoint> methodHits = choice.methodHits;
            Endpoint wrongMethod = choice.wrongMethod;
            String key = choice.key;
            if (methodHits.size() > 1) throw misconfigured("有多条已发布接口，不能确定调用哪一条。");
            if (methodHits.size() == 1) {
                Endpoint endpoint = methodHits.get(0);
                PublishedSnapshot snap = endpoint.publishedSnapshot;
                hit.app = callApp(platform.requireApp(endpoint.appId));
                hit.endpoint = endpoint;
                hit.snap = snap;
                String fullPath = EndpointRoutePolicy.requestPath(hit.app.code, snap.pathMode, snap.path);
                hit.requestPath = fullPath;
                if (snap.stamp == null || !snap.stamp.equals(endpoint.publishedStamp)) {
                    throw misconfigured("接口发布快照不一致，请重新发布。");
                }
                hit.recordable = true;
                hit.appId = hit.app.id;
                hit.appCode = hit.app.code;
                hit.appName = hit.app.name;
                hit.endpointId = endpoint.id;
                hit.endpointName = endpoint.name;
                hit.method = snap.method;
                hit.path = fullPath;
                hit.revisionId = snap.revisionId;
                hit.revisionNumber = snap.revisionNumber;
                return;
            }
            if (wrongMethod != null) {
                PublishedSnapshot snap = wrongMethod.publishedSnapshot;
                hit.app = callApp(platform.requireApp(wrongMethod.appId));
                hit.endpoint = wrongMethod;
                hit.snap = snap;
                hit.requestPath = EndpointRoutePolicy.requestPath(hit.app.code, snap.pathMode, snap.path);
                throw RuleException.coded(405, "这个接口要用 " + snap.method + " 调用。");
            }
            boolean missingSnap = false;
            Endpoint unpublished = null;
            for (Endpoint item : state.endpoints) {
                App app = platform.requireApp(item.appId);
                String draftPath = EndpointRoutePolicy.requestPath(app.code, item.pathMode, item.path);
                String publishedPath = item.publishedSnapshot == null ? null : EndpointRoutePolicy.requestPath(app.code, item.publishedSnapshot.pathMode, item.publishedSnapshot.path);
                if (!key.equals(draftPath) && !key.equals(publishedPath)) continue;
                if (item.published && item.publishedSnapshot == null) missingSnap = true;
                else if (!item.published && unpublished == null) unpublished = item;
            }
            if (missingSnap) throw misconfigured("接口发布快照缺失，请重新发布。");
            if (unpublished != null) {
                hit.app = callApp(platform.requireApp(unpublished.appId));
                hit.endpoint = unpublished;
                throw RuleException.coded(404, "接口还没发布，不能调用。");
            }
            throw notFound();
        }
    }

    /** 对外端口协议不符时，表现必须与“没有这个接口”相同，且不能先领取幂等键。 */
    boolean transportDenied(com.lingye.server.http.InvocationChannel channel, String httpMethod, String requestPath) {
        return choose(channel, httpMethod, requestPath).denied;
    }

    PublishedRoutes.Choice choose(com.lingye.server.http.InvocationChannel channel, String httpMethod, String requestPath) {
        return PublishedRoutes.choose(state.endpoints, appId -> platform.requireApp(appId).code, channel, httpMethod, requestPath);
    }

    /** 不存在、未发布与发布协议不符对外一律 404，调用方据此判断地址或协议不对。 */
    static RuleException notFound() {
        return RuleException.coded(404, PublicBusinessAccess.NOT_FOUND_MESSAGE);
    }

    /** 已发布配置自身有问题，调用方无法通过修改请求解决。 */
    static RuleException misconfigured(String message) {
        return new RuleException(500, message, null, null, null, RuleException.newErrorId(), "ENDPOINT_MISCONFIGURED");
    }

    /** 流程失败码到状态码：业务断言与参数问题仍是 400，执行、连接、超时与结果未知按服务端故障返回。 */
    static int workflowStatus(String code, String transactionStatus) {
        if ("unknown".equals(transactionStatus)) return 500;
        return switch (code == null ? "" : code) {
            case "TIMEOUT" -> 504;
            case "DATASOURCE_UNAVAILABLE" -> 503;
            case "EXECUTION_FAILED", "UNKNOWN", "INTERNAL" -> 500;
            default -> 400;
        };
    }

    InvocationResponse missingInterface() {
        RuleException err = notFound();
        return new InvocationResponse(err.status, failureShell(null, err));
    }

    static App callApp(App app) {
        App copy = new App(app.id, app.name, app.code, app.createdAt, app.updatedAt);
        copy.rowVersion = app.rowVersion;
        return copy;
    }

    JsonNode parseCallBody(String raw) {
        if (raw == null || raw.isBlank()) return services.mapper.createObjectNode();
        try {
            JsonNode node = services.mapper.readTree(raw);
            if (!node.isObject()) throw RuleException.coded(400, "无法按 JSON 解析");
            return node;
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RuleException.coded(400, "无法按 JSON 解析");
        }
    }

    Object failureShell(PublishedSnapshot snap, RuleException error) {
        if (snap != null) {
            try {
                Object wrapped = services.renderer.failure(snap.responseConfig(), error.getMessage(), error.errorId);
                if (wrapped != null) return wrapped;
            } catch (RuntimeException ignored) {
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", error.resolvedCode());
        body.put("message", error.getMessage());
        if (error.field != null) body.put("field", error.field);
        if (error.errorId != null) body.put("errorId", error.errorId);
        body.putAll(error.details);
        return body;
    }

    boolean publishedHit(String httpMethod, String rawPath) {
        return PublishedRoutes.exists(state.endpoints, appId -> platform.requireApp(appId).code, httpMethod, rawPath);
    }

    Object openFailure(String appCodeAndPath, String reason) {
        return platform.openFailure(appCodeAndPath, reason, null);
    }

    Object openFailure(String appCodeAndPath, String reason, String errorId) {
        Endpoint endpoint = publishedEndpoint(appCodeAndPath);
        if (endpoint == null || endpoint.publishedSnapshot == null) return null;
        ResponseRenderer.Config config = endpoint.publishedSnapshot.responseConfig();
        try { return services.renderer.failure(config, reason, errorId); }
        catch (RuntimeException e) { return null; }
    }

    Endpoint publishedEndpoint(String appCodeAndPath) {
        int slash = appCodeAndPath.indexOf('/');
        if (slash <= 0 || slash == appCodeAndPath.length() - 1) return null;
        String code = appCodeAndPath.substring(0, slash);
        String endpointPath = appCodeAndPath.substring(slash);
        App app = state.apps.stream().filter(item -> item.code.equals(code)).findFirst().orElse(null);
        if (app == null) return null;
        List<Endpoint> live = state.endpoints.stream().filter(item -> item.appId.equals(app.id) && item.published && item.publishedSnapshot != null && item.publishedSnapshot.path.equals(endpointPath)).toList();
        return live.size() == 1 ? live.get(0) : null;
    }

    static Map<String,Object> rawQuery(String query) {
        Map<String,Object> result=new LinkedHashMap<>();if(query==null||query.isBlank())return result;
        for(String pair:query.split("&")){String[] kv=pair.split("=",2);String key=java.net.URLDecoder.decode(kv[0],StandardCharsets.UTF_8);if(result.containsKey(key))throw RuleException.bad("查询参数不可重复："+key);result.put(key,java.net.URLDecoder.decode(kv.length==2?kv[1]:"",StandardCharsets.UTF_8));}return result;
    }

    /** 正式调用的入口与来源，用于幂等重放补记日志与拒绝计数。 */
    record CallContext(com.lingye.server.http.InvocationChannel channel, String address, String requestId) {}

    InvocationResponse idempotentInvocation(String method, String path, String body, String query,
            Map<String, Object> headers, CallContext context, java.util.function.Function<ExecutionAttempt, InvocationResponse> invocation) {
        long started = System.currentTimeMillis();
        try {
            var identity = com.lingye.server.http.InvocationRequestIdentity.prepare(method, path, body, query, headers, services.requireIdempotencyKey);
            if (identity == null) return invocation.apply(null);
            var result = invocationIdempotency().execute(identity.scope(), identity.key(), identity.fingerprint(), attempt -> {
                InvocationResponse response;
                try { response = invocation.apply(attempt); }
                catch (RuleException error) {
                    RuleException numbered = error.withErrorId();
                    response = new InvocationResponse(error.status,
                            numbered.responseShell == null ? failureShell(null, numbered) : numbered.responseShell);
                }
                ResponseBudget.configured().check(services.mapper, response.body());
                return new com.lingye.server.idempotency.InvocationIdempotency.StoredResponse(
                        response.status(), services.mapper.writeValueAsString(response.body()));
            });
            InvocationResponse response = new InvocationResponse(result.status(), services.mapper.readTree(result.body()));
            if (result.replayed()) logReplay(method, path, body, query, headers, context, response, System.currentTimeMillis() - started);
            return response;
        } catch (RuleException error) {
            // 执行（dispatch）自己处理所有错误；到这里的是执行前的拒绝：幂等层、路由缓存判定不存在等，都不逐条记日志。
            countRejection(context == null ? null : context.channel(), error.resolvedCode(), null);
            RuleException numbered = error.withErrorId();
            return new InvocationResponse(numbered.status,
                    numbered.responseShell == null ? failureShell(null, numbered) : numbered.responseShell);
        }
    }

    /**
     * 幂等重放补记一条日志（replayed = true）：按当前发布快照解析接口，报文为这次请求与返回的第一次结果。
     * 主实例上先取一份新的请求视图再解析；补记失败不影响已返回的响应。
     */
    private void logReplay(String method, String path, String body, String query, Map<String, Object> headers, CallContext context,
                           InvocationResponse response, long durationMs) {
        if (context == null) return;
        try {
            if (platform.callOwner == null) platform.invocationView(method, path, view -> { view.invocation.recordReplay(method, path, body, query, headers, context, response, durationMs); return null; });
            else recordReplay(method, path, body, query, headers, context, response, durationMs);
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(InvocationService.class).warn("idempotent replay could not be logged", failure);
        }
    }

    void recordReplay(String httpMethod, String requestPath, String rawBody, String queryString, Map<String, Object> headers,
                      CallContext context, InvocationResponse response, long durationMs) {
        CallHit hit = new CallHit();
        hit.requestPath = requestPath;
        describeRequest(hit, context.channel(), context.address(), headers, rawBody, httpMethod, queryString);
        try { resolveCall(hit, httpMethod, requestPath, context.channel()); }
        catch (RuleException gone) { return; }
        if (!hit.recordable) return;
        hit.replayed = true;
        PublishedSnapshot snap = hit.snap;
        boolean pure = Platform.pureScript(snap.mode, snap.sql, snap.responseScript);
        hit.mode = "workflow".equals(snap.mode) ? "workflow" : snap.sql == null || snap.sql.isBlank() ? "groovy" : "sql";
        if (!pure) hit.datasourceId = snap.datasourceId;
        Map<String, Object> params;
        try {
            if ("workflow".equals(snap.mode)) {
                Map<String, Object> captured = new LinkedHashMap<>();
                captured.put("body", Platform.payload(parseCallBody(rawBody)));
                captured.put("query", rawQuery(queryString));
                params = Platform.maskParams(captured);
            } else if ("GET".equalsIgnoreCase(httpMethod)) params = Platform.maskParams(ParamBinder.payloadFromQuery(snap.params, queryString));
            else params = Platform.maskParams(Platform.payload(parseCallBody(rawBody)));
        } catch (RuntimeException unreadable) { params = Map.of(); }
        int status = response.status();
        boolean ok = status >= 200 && status < 400;
        JsonNode body = services.mapper.valueToTree(response.body());
        String errorId = ok ? null : text(body, "errorId");
        if (!ok) hit.errorCode = text(body, "code");
        recordOpenCall(hit, context.address(), params, ok ? "success" : "failed",
                codeOf(response.body(), Platform.shown(ok ? snap.successCode : snap.failureCode, ok ? "0000" : "9999")), status, durationMs,
                null, ok ? null : text(body, "message"), errorId, context.requestId(), response.body(), null);
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /** 记一次不逐条记录的拒绝；未启用日志库时不计。 */
    void countRejection(com.lingye.server.http.InvocationChannel channel, String reason, String endpointId) {
        if (services.callLogDatabase == null) return;
        services.callLogDatabase.reject((channel == null ? com.lingye.server.http.InvocationChannel.LOCAL : channel).name().toLowerCase(java.util.Locale.ROOT),
                reason, endpointId);
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** 已有幂等存储时返回守卫；从未有带键调用（存储尚未建立）时返回 null，不建目录或容量行。 */
    com.lingye.server.idempotency.InvocationIdempotency existingInvocationIdempotency() {
        var current = services.invocationIdempotency.get();
        if (current != null) return current;
        boolean exists = services.repository instanceof com.lingye.server.store.PostgresCatalogRepository postgres
                ? com.lingye.server.idempotency.PostgresInvocationIdempotencyStore.initialized(postgres.maintenanceDataSource())
                : com.lingye.server.idempotency.FileInvocationIdempotencyStore.initialized(services.dataDir.resolve("invocation-idempotency"));
        return exists ? invocationIdempotency() : null;
    }

    com.lingye.server.idempotency.InvocationIdempotency invocationIdempotency() {
        var current = services.invocationIdempotency.get();
        if (current != null) return current;
        synchronized (services.invocationIdempotency) {
            current = services.invocationIdempotency.get();
            if (current == null) {
                var limits = com.lingye.server.idempotency.IdempotencyLimits.configured();
                com.lingye.server.idempotency.InvocationIdempotencyStore store =
                        services.repository instanceof com.lingye.server.store.PostgresCatalogRepository postgres
                        ? new com.lingye.server.idempotency.PostgresInvocationIdempotencyStore(postgres.maintenanceDataSource(), limits)
                        : new com.lingye.server.idempotency.FileInvocationIdempotencyStore(services.dataDir.resolve("invocation-idempotency"), limits);
                current = new com.lingye.server.idempotency.InvocationIdempotency(store, services.secrets, limits);
                services.invocationIdempotency.set(current);
            }
            return current;
        }
    }
}
