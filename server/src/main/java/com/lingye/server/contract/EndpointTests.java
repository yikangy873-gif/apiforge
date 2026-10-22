package com.lingye.server.contract;

import static com.lingye.server.contract.EndpointFields.text;
import com.lingye.server.RuleException;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.sqlasset.SqlAssetLibrary;
import com.lingye.server.workflow.WorkflowEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 测试与试跑：工作台测试（已保存修订或草稿，SQL + 返回脚本 / 仅 Groovy / 流程），测试证明的记录，
 * 修订历史的查看与历史修订试跑。执行经由 ScriptExecution；目录会话能力与加锁由所属 Platform 实例提供，
 * 原先加锁的入口在 Platform 中仍以同步方法包装，锁语义不变。
 */
final class EndpointTests {
    private final Platform platform;
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    private final CatalogStore store;

    EndpointTests(Platform platform) {
        this.platform = platform;
        this.services = platform.services;
        this.state = platform.state;
        this.views = platform.views;
        this.store = platform.store;
    }

    Map<String,Object> testEndpoint(String appId,String id,JsonNode body) {return testEndpoint(appId,id,body,null);}

    Map<String, Object> testEndpoint(String appId, String id, JsonNode body,String requestId) {
        Endpoint endpoint = testConfiguration(appId, id);
        String routeMode = EndpointRoutePolicy.mode(body, endpoint.pathMode);
        int routeStatus = EndpointRoutePolicy.status(body, endpoint.successHttpStatus);
        String routeTransport = com.lingye.server.http.EndpointTransport.fromBody(body, endpoint.transport);
        if (body != null && (body.has("path") || body.has("pathMode"))) {
            String checkedPath = body.has("path") && !body.path("path").isNull() ? body.path("path").asString(endpoint.path) : endpoint.path;
            EndpointRoutePolicy.validatePath(routeMode, checkedPath);
        }
        if("workflow".equals(text(body,"mode",endpoint.mode))) {
            Platform.validateBusinessMode("workflow", text(body, "sql", endpoint.sql), EndpointFields.responseScript(body, endpoint));
            return testWorkflow(appId,id,body,endpoint,requestId);
        }
        // 与保存（endpointFrom）共用 EndpointFields 规范化，同一配置在两侧取值一致，测试证明才能对上已保存版本。
        String sql = EndpointFields.sql(body, endpoint.sql);
        String method = EndpointFields.method(body, endpoint.method);
        List<Param> params = body.path("params").isArray() ? Platform.params(body.path("params")) : endpoint.params;
        int timeout = EndpointFields.timeoutSec(body, endpoint.timeoutSec);
        int maxReturn = EndpointFields.maxReturnRows(body, endpoint.maxReturnRows);
        int maxAffected = EndpointFields.maxAffectedRows(body, endpoint.maxAffectedRows);
        Map<String, Object> payload = Platform.payload(body.path("payload"));
        String datasourceId = EndpointFields.datasourceId(body, endpoint.datasourceId);
        ResponseRenderer.Config response = responseConfig(body, endpoint);
        long sourceVersion = -1;
        Map<String, Object> result;
        try {
            Platform.validateBusinessMode("script", sql, response.responseScript());
            if (Platform.pureScript("script", sql, response.responseScript())) {
                result = platform.execution.execute(null, sql, method, params, payload, timeout, maxReturn, maxAffected, response, routeStatus,
                        null, testRequest(method, payload, body), body.path("allowExternalCalls").asBoolean(false));
            } else {
            if (datasourceId == null || datasourceId.isBlank()) throw RuleException.bad("请先选择数据源");
            Source source = platform.sourceSnapshot(datasourceId);
            sourceVersion = source.configVersion;
            if (!"connected".equals(source.status)) throw RuleException.bad("数据源还没连接成功，不能测");
            result = platform.execution.execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, routeStatus,
                    null, testRequest(method, payload, body), body.path("allowExternalCalls").asBoolean(false));
            }
        } catch (RuleException e) {
            if (ScriptExecution.sourceBusy(e)) throw e;
            result = ExecutionResults.failedBody(sql, method, e.getMessage());
            result.put("responsePreview", platform.execution.failurePreview(response, e));
            result.put("code", e.resolvedCode()); result.put("limitExceeded", "超时".equals(e.limit) ? "timeout" : e.limit);
            if (e.field != null) result.put("field", e.field);
        }
        // 试跑只用请求里的临时配置；绝不改已保存的 sql/params/method/limits/datasourceId/published。
        // 仅当试跑指纹与已保存版本一致时，才把 testStatus 等写回已保存版本（发布门禁只认已保存版本）。
        result.put("externalCallsPossible", Platform.usesHttp(response));
        long testedSourceVersion = sourceVersion;
        final Map<String, Object> completed = result;
        return platform.catalogOperation(() -> {
        synchronized (platform) {
        String draftStamp = ConfigFingerprint.of(new ConfigFingerprint.Parts(method, endpoint.path, sql, timeout, maxReturn, maxAffected,
                endpoint.jsonExample, datasourceId, params, response, "script", null, null, routeMode, routeStatus, routeTransport));
        Endpoint current = platform.requireEndpoint(appId, id);
        boolean matchesSaved = Objects.equals(current.revisionId, endpoint.revisionId)
                && (Platform.pureScript("script", sql, response.responseScript()) || state.sources.stream().anyMatch(item -> item.id.equals(datasourceId) && item.configVersion == testedSourceVersion && "connected".equals(item.status)))
                && draftStamp.equals(ConfigFingerprint.of(current))
                && response.equals(endpoint.responseConfig())
                && !body.path("draft").asBoolean(false)
                && (!body.has("revisionId") || Objects.equals(body.path("revisionId").asString(), endpoint.revisionId))
                && (!body.has("path") || Objects.equals(body.path("path").asString(), endpoint.path))
                && (!body.has("jsonExample") || Objects.equals(body.path("jsonExample").asString(), endpoint.jsonExample));
        completed.put("draft", !matchesSaved);
        completed.put("revisionId", endpoint.revisionId);
        completed.put("revisionNumber", endpoint.revisionNumber);
        if (matchesSaved) {
            current.testStatus = String.valueOf(completed.get("outcome"));
            current.testedAt = String.valueOf(completed.get("testedAt"));
            current.testedRevisionId = current.revisionId;
            current.testedRevisionNumber = current.revisionNumber;
            current.testedSourceVersion = testedSourceVersion;
            // testedStamp = 配置指纹/修订 ID，禁止再写时间（修 S03）
            current.testedStamp = current.revisionId;
            current.outputFields = "passed".equals(completed.get("outcome")) ? Platform.strings(completed.get("outputFields")) : List.of();
            Map<String, Object> summary = new LinkedHashMap<>(completed);
            summary.remove("result");
            summary.remove("responsePreview");
            if (Platform.usesHttp(response)) summary.put("httpRuntimeId", services.groovyRuntimeId);
            current.lastTest = services.mapper.writeValueAsString(summary);
            current.updatedAt = Platform.now();
            completed.put("testedRevisionId", current.testedRevisionId);
            completed.put("testedRevisionNumber", current.testedRevisionNumber);
            platform.note("current.test", current.name, current.testStatus);
            platform.save();
        } else {
            completed.put("testedRevisionId", null);
            completed.put("testedRevisionNumber", null);
            platform.note("endpoint.test", endpoint.name, "draft:" + completed.get("outcome"));
        }
        return completed;
        }
        });
    }

    /** 修订历史列表（含当前草稿与已归档快照）。 */
    List<Map<String, Object>> listRevisions(String appId, String id) {
        Endpoint endpoint = platform.requireEndpoint(appId, id);
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        String appCode = platform.requireApp(endpoint.appId).code;
        for (PublishedSnapshot snap : endpoint.revisionHistory) {
            if (snap == null || snap.revisionId == null || !seen.add(snap.revisionId)) continue;
            rows.add(RevisionHistory.summary(snap, snap.revisionId.equals(endpoint.publishedRevisionId), false, appCode));
        }
        if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null
                && seen.add(endpoint.publishedSnapshot.revisionId)) {
            rows.add(RevisionHistory.summary(endpoint.publishedSnapshot, true, false, appCode));
        }
        if (endpoint.revisionId != null && seen.add(endpoint.revisionId)) {
            rows.add(RevisionHistory.summary(store.snapshotOf(endpoint), endpoint.revisionId.equals(endpoint.publishedRevisionId), true, appCode));
        }
        return rows;
    }

    Map<String, Object> getRevision(String appId, String endpointId, String revisionId) {
        synchronized (platform) {
            return captureRevision(appId, endpointId, revisionId, false).view();
        }
    }

    Map<String, Object> testRevision(String appId, String endpointId, String revisionId, JsonNode body, String requestId) {
        RevisionTrial.Request input = RevisionTrial.parseRequest(body);
        RevisionTrial trial;
        synchronized (platform) {
            trial = captureRevision(appId, endpointId, revisionId, true);
        }
        long started = System.nanoTime();
        Map<String, Object> result = runRevisionTrial(trial, input, requestId);
        result.put("durationMs", Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
        RevisionTrial.stamp(result, trial, requestId);
        return result;
    }

    RevisionTrial captureRevision(String appId, String endpointId, String revisionId, boolean prepareWorkflow) {
        Endpoint endpoint = platform.requireEndpoint(appId, endpointId);
        if (revisionId == null || revisionId.isBlank()) throw RuleException.notFound("找不到修订");
        PublishedSnapshot snap = RevisionHistory.find(endpoint, revisionId);
        if (snap == null) throw RuleException.notFound("找不到修订 " + revisionId);
        String mode = snap.mode == null || snap.mode.isBlank() ? "script" : snap.mode;
        String pathMode = snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode;
        int successStatus = snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus;
        String transport = com.lingye.server.http.EndpointTransport.stored(snap.transport);
        String appCode = platform.requireApp(endpoint.appId).code;
        String frozenName = snap.frozenSource != null && snap.frozenSource.path("name").isString() ? snap.frozenSource.path("name").asString().trim() : "";
        String liveName = "";
        if (snap.datasourceId != null) {
            liveName = state.sources.stream().filter(source -> source.id.equals(snap.datasourceId)).map(source -> source.name).findFirst().orElse("");
        }
        String datasourceName = !frozenName.isEmpty() ? frozenName : liveName;
        Source source = null;
        String sourceProblem = null;
        try {
            if (snap.frozenSource != null && snap.frozenSource.isObject()) source = platform.sourceNode(snap.frozenSource.deepCopy());
            else if (snap.datasourceId != null && !snap.datasourceId.isBlank()) source = platform.sourceSnapshot(snap.datasourceId);
            else sourceProblem = "请先选择数据源";
        } catch (RuleException error) {
            sourceProblem = error.getMessage();
        }
        JsonNode plan = null;
        String planProblem = null;
        if (prepareWorkflow && "workflow".equals(mode)) {
            try {
                if (snap.frozenWorkflow != null && snap.frozenWorkflow.isObject()) plan = snap.frozenWorkflow.deepCopy();
                else if (snap.workflow != null && snap.workflow.isObject()) {
                    JsonNode mapping = snap.responseMapping == null || snap.responseMapping.isNull() ? services.mapper.createObjectNode() : snap.responseMapping.deepCopy();
                    plan = WorkflowEngine.prepare(snap.workflow.deepCopy(), mapping, snap.method, snap.datasourceId,
                            (code, rev) -> SqlAssetLibrary.resolve(platform.sqlAssets(), endpoint.appId, code, rev));
                }
            } catch (RuleException error) {
                planProblem = error.getMessage();
            }
        }
        boolean published = endpoint.published && endpoint.publishedSnapshot != null && revisionId.equals(endpoint.publishedSnapshot.revisionId);
        return new RevisionTrial(snap.revisionId, snap.revisionNumber, published, revisionId.equals(endpoint.revisionId), mode, snap.method, snap.path,
                pathMode, successStatus, transport, EndpointRoutePolicy.requestPath(appCode, pathMode, snap.path),
                snap.contentType == null || snap.contentType.isBlank() ? "application/json" : snap.contentType,
                snap.datasourceId, datasourceName.isEmpty() ? null : datasourceName, snap.jsonExample == null ? "" : snap.jsonExample,
                snap.params == null ? List.of() : List.copyOf(snap.params),
                snap.responseEncoding, snap.responseShape, snap.responseTemplate == null ? "" : snap.responseTemplate, snap.responseScript,
                snap.successCode, snap.successMessage, snap.failureCode, snap.failureMessage,
                RevisionTrial.storedStamp(snap.extensions, "createdAt"), RevisionTrial.storedStamp(snap.extensions, "publishedAt"),
                snap.sql == null ? "" : snap.sql, snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows, plan, planProblem, source, sourceProblem);
    }

    Map<String, Object> runRevisionTrial(RevisionTrial trial, RevisionTrial.Request input, String requestId) {
        try { Platform.validateBusinessMode(trial.mode, trial.sql, trial.response.responseScript()); }
        catch (RuleException error) { return failedTrial(trial, error.getMessage()); }
        if (Platform.pureScript(trial.mode, trial.sql, trial.response.responseScript())) {
            Map<String, Object> bound = "GET".equalsIgnoreCase(trial.method) ? input.query() : input.payload();
            return platform.execution.execute(null, trial.sql, trial.method, trial.params, bound, trial.timeoutSec, trial.maxReturnRows,
                    trial.maxAffectedRows, trial.response, trial.successHttpStatus, null,
                    ExecutionResults.requestContext(input.payload(), input.query(), input.headers()), input.allowExternalCalls());
        }
        if (trial.sourceProblem != null) return failedTrial(trial, trial.sourceProblem);
        if (trial.planProblem != null) return failedTrial(trial, trial.planProblem);
        if (trial.source == null || !"connected".equals(Platform.activeStatus(trial.source))) return failedTrial(trial, "数据源还没连接成功，不能测");
        if ("workflow".equals(trial.mode)) return runWorkflowTrial(trial, input, requestId);
        Map<String, Object> bound = "GET".equalsIgnoreCase(trial.method) ? input.query() : input.payload();
        RollbackProbe[] holder = new RollbackProbe[1];
        Map<String, Object> result = platform.execution.execute(trial.source, trial.sql, trial.method, trial.params, bound, trial.timeoutSec, trial.maxReturnRows, trial.maxAffectedRows, trial.response, trial.successHttpStatus, holder,
                ExecutionResults.requestContext(input.payload(), input.query(), input.headers()), input.allowExternalCalls());
        RollbackProbe.honor(result, holder[0]);
        return result;
    }

    Map<String, Object> runWorkflowTrial(RevisionTrial trial, RevisionTrial.Request input, String requestId) {
        if (trial.plan == null || !trial.plan.isObject()) return failedTrial(trial, "这个版本没有可执行的流程快照");
        long deadline = platform.execution.operationDeadline(trial.timeoutSec);
        RollbackProbe probe;
        try { probe = new RollbackProbe(platform.execution.openSession(trial.source, trial.timeoutSec, deadline)); }
        catch (RuleException error) {
            if (ScriptExecution.sourceBusy(error)) throw error;
            var result = failedTrial(trial, error.getMessage());
            result.put("code", error.resolvedCode()); result.put("limitExceeded", "超时".equals(error.limit) ? "timeout" : error.limit);
            result.put("responsePreview", platform.execution.failurePreview(trial.response, error));
            return result;
        }
        Map<String, Object> result = workflowTestResult(WorkflowEngine.execute(trial.plan, new WorkflowEngine.Request(input.payload(), input.query(), input.headers(), ExecutionResults.workflowContext(requestId, trial.method, trial.requestPath)), new ScriptExecutor.Limits(trial.timeoutSec, trial.maxReturnRows, trial.maxAffectedRows), probe, false, trial.responseEncoding, deadline), trial.successHttpStatus);
        RollbackProbe.honor(result, probe);
        return result;
    }

    Map<String, Object> failedTrial(RevisionTrial trial, String message) {
        Map<String, Object> result = ExecutionResults.failedBody(trial.sql, trial.method, message);
        result.put("responsePreview", platform.execution.failurePreview(trial.response, RuleException.bad(message)));
        return result;
    }

    ResponseRenderer.Config responseConfig(JsonNode body, Endpoint endpoint) {
        return new ResponseRenderer.Config(EndpointFields.responseShape(body, endpoint), platform.responseTemplate(body, endpoint),
                EndpointFields.resultText(body, "successCode", endpoint.successCode, "0000", 40, "成功码"),
                EndpointFields.resultText(body, "successMessage", endpoint.successMessage, "成功", 80, "成功说明"),
                EndpointFields.resultText(body, "failureCode", endpoint.failureCode, "9999", 40, "失败码"),
                EndpointFields.resultText(body, "failureMessage", endpoint.failureMessage, "失败", 80, "失败说明"), EndpointFields.responseEncoding(body, endpoint), EndpointFields.responseScript(body, endpoint));
    }

    Map<String, Object> testRequest(String method, Map<String, Object> payload, JsonNode input) {
        if (input.has("allowExternalCalls") && !input.path("allowExternalCalls").isBoolean())
            throw RuleException.bad("allowExternalCalls 必须是布尔值", "allowExternalCalls");
        return ExecutionResults.requestContext("GET".equals(method) ? Map.of() : payload,
                "GET".equals(method) ? payload : RevisionTrial.objectField(input, "query"), RevisionTrial.headerField(input));
    }

    /** 与原 Platform 同步方法同锁：在所属实例上复制测试所用配置。 */
    Endpoint testConfiguration(String appId, String id) {
        synchronized (platform) {
            Endpoint current = platform.requireEndpoint(appId, id);
            Endpoint copy = new Endpoint(current.id,current.appId,current.name,current.path,current.method,current.contentType,
                    current.datasourceId,current.jsonExample,List.copyOf(current.params),current.sql,current.timeoutSec,
                    current.maxReturnRows,current.maxAffectedRows,current.createdAt);
            copy.mode=current.mode; copy.workflow=current.workflow; copy.responseMapping=current.responseMapping; copy.frozenWorkflow=current.frozenWorkflow;
            copy.revisionId=current.revisionId;
            copy.revisionNumber=current.revisionNumber;
            copy.responseShape=current.responseShape; copy.responseTemplate=current.responseTemplate;
            copy.responseScript=current.responseScript;
            copy.responseEncoding=current.responseEncoding;
            copy.successCode=current.successCode; copy.successMessage=current.successMessage;
            copy.failureCode=current.failureCode; copy.failureMessage=current.failureMessage;
            copy.pathMode=current.pathMode; copy.successHttpStatus=current.successHttpStatus; copy.transport=current.transport;
            return copy;
        }
    }

    Map<String,Object> workflowTestResult(WorkflowEngine.Result r, int successStatus) {
        Map<String,Object> out=new LinkedHashMap<>();out.put("committed",r.committed());out.put("rolledBack",r.rolledBack());out.put("transactionStatus",r.transactionStatus());out.put("outcome",r.ok()?"passed":"unknown".equals(r.transactionStatus())?"unknown":"failed");out.put("testedAt",Platform.now());out.put("limitExceeded","TIMEOUT".equals(r.code())?"timeout":null);out.put("statements",List.of());out.put("outputFields",List.of());out.put("workflowSteps",r.steps());out.put("failedStep",r.failedStep());out.put("code",r.code());out.put("message",r.error());out.put("responsePreview",services.renderer.preview(r.ok()?successStatus:"TIMEOUT".equals(r.code())?504:"unknown".equals(r.transactionStatus())?500:400,r.ok()?r.body():Map.of("message",r.error()==null?"执行失败":r.error())));return out;
    }

    WorkflowEngine.Result executeWorkflowTest(JsonNode plan, WorkflowEngine.Request request, ScriptExecutor.Limits limits, Source source, String encoding, long deadline) {
        SqlSession session;
        try { session = platform.execution.openSession(source, limits.timeoutSeconds(), deadline); }
        catch (RuleException error) { if (ScriptExecution.sourceBusy(error)) throw error; return new WorkflowEngine.Result(false, false, false, "not_started", null, List.of(), null, error.getMessage(), error.resolvedCode()); }
        return WorkflowEngine.execute(plan, request, limits, session, false, encoding, deadline);
    }

    Map<String,Object> testWorkflow(String appId,String id,JsonNode body,Endpoint saved,String requestId) {
        ObjectNode merged=services.mapper.valueToTree(views.endpointView(saved));for(var entry:body.properties())merged.set(entry.getKey(),entry.getValue());
        Endpoint temporary=platform.endpointAdmin.endpointFrom(appId,id,merged,saved);Source source=platform.sourceSnapshot(temporary.datasourceId);long version=source.configVersion;
        Map<String,Object> requestBody=Platform.payload(body.path("payload"));Map<String,Object> query=body.path("query").isObject()?Platform.payload(body.path("query")):"GET".equals(temporary.method)?requestBody:Map.of();
        long deadline=platform.execution.operationDeadline(temporary.timeoutSec);
        String requestPath=EndpointRoutePolicy.requestPath(platform.requireApp(appId).code,temporary.pathMode,temporary.path);
        var result=workflowTestResult(executeWorkflowTest(temporary.frozenWorkflow,new WorkflowEngine.Request(requestBody,query,Platform.payload(body.path("headers")),ExecutionResults.workflowContext(requestId,temporary.method,requestPath)),new ScriptExecutor.Limits(temporary.timeoutSec,temporary.maxReturnRows,temporary.maxAffectedRows),source,temporary.responseEncoding,deadline),temporary.successHttpStatus);
        return platform.catalogOperation(()->{synchronized(platform){Endpoint current=platform.requireEndpoint(appId,id);
            boolean matches=Objects.equals(current.revisionId,saved.revisionId)&&ConfigFingerprint.of(temporary).equals(ConfigFingerprint.of(current))&&!body.path("draft").asBoolean(false)&&(!body.has("revisionId")||saved.revisionId.equals(body.path("revisionId").asString()))&&state.sources.stream().anyMatch(s->s.id.equals(temporary.datasourceId)&&s.configVersion==version&&"connected".equals(s.status));
            result.put("draft",!matches);result.put("revisionId",saved.revisionId);result.put("revisionNumber",saved.revisionNumber);result.put("testedRevisionId",matches?current.revisionId:null);result.put("testedRevisionNumber",matches?current.revisionNumber:null);
            if(matches){current.testStatus=String.valueOf(result.get("outcome"));current.testedAt=String.valueOf(result.get("testedAt"));current.testedRevisionId=current.revisionId;current.testedRevisionNumber=current.revisionNumber;current.testedStamp=current.revisionId;current.testedSourceVersion=version;
                Map<String,Object> summary=new LinkedHashMap<>(result);summary.remove("responsePreview");summary.remove("workflowSteps");current.lastTest=services.mapper.writeValueAsString(summary);platform.save();}
            return result;
        }});
    }
}
