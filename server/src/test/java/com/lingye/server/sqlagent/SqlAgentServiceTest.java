package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import com.lingye.server.metadata.MetadataService;
import com.lingye.server.sql.SqlAnalysis;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class SqlAgentServiceTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String ORIGIN = "http://localhost:15173";
    static final String ACTOR = "local-developer";

    @Test void putAndDeleteKeepTheirMethodsInAgentContext() throws Exception {
        try (Fixture f = new Fixture()) {
            for (String method : List.of("PUT", "DELETE")) {
                ObjectNode body = draft().put("idempotencyKey", "method-" + method);
                ((ObjectNode)body.path("draft")).put("method", method);
                f.create(body);
                assertEquals(method, f.requests.getLast().path("context").path("requestMethod").asString());
                assertEquals("dotted", f.requests.getLast().path("context").path("requestPathStyle").asString());
            }
        }
    }

    @Test void workbenchContextAlwaysSelectsTheServerOwnedQueryPlanMode() throws Exception {
        try (Fixture f = new Fixture()) {
            for (String mode : List.of("", "generate", "discuss")) {
                ObjectNode body = draft().put("idempotencyKey", "query-plan-mode-" + (mode.isEmpty() ? "default" : mode));
                if (!mode.isEmpty()) body.put("interactionMode", mode);
                f.create(body);
                JsonNode submitted = f.requests.getLast();
                assertEquals("query-plan.v1", submitted.path("context").path("generationMode").asString());
                assertTrue(submitted.path("context").path("supportsSingleObjectResponse").asBoolean());
                assertEquals(mode, submitted.path("context").path("interactionMode").asString());
                assertEquals(AgentJson.hash(submitted.path("context")), submitted.path("contextDigest").asString());
            }
        }
    }

    @Test void browserCannotOverrideTheServerOwnedQueryPlanMode() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode topLevel = draft().put("generationMode", "free-sql");
            assertStatus(400, () -> f.create(topLevel));
            ObjectNode context = draft(); context.putObject("context").put("generationMode", "free-sql");
            assertStatus(400, () -> f.create(context));
            ObjectNode nestedDraft = draft(); ((ObjectNode) nestedDraft.path("draft")).put("generationMode", "free-sql");
            assertStatus(400, () -> f.create(nestedDraft));
            assertEquals(0, f.creates.get(), "untrusted mode overrides must never reach the public service");
        }
    }

    @Test void browserCannotOverrideSingleObjectRuntimeCapability() throws Exception {
        try (Fixture f = new Fixture()) {
            assertStatus(400, () -> f.create(draft().put("supportsSingleObjectResponse", false)));
            var context=draft();context.putObject("context").put("supportsSingleObjectResponse",false);
            assertStatus(400, () -> f.create(context));
            var nested=draft();((ObjectNode)nested.path("draft")).put("supportsSingleObjectResponse",false);
            assertStatus(400, () -> f.create(nested));
            assertEquals(0,f.creates.get());
        }
    }

    @Test void queryPlanFailuresUseOnlyRecognizedRemoteCodesAndFixedLocalMessages() throws Exception {
        try (Fixture f = new Fixture()) {
            String taskId = f.create(draft()).path("id").asString();
            Map<String, String> expected = Map.of(
                "QUERY_PLAN_INVALID", "生成的查询计划未通过校验，请核对所选表、请求和返回 JSON 后重新生成。你的输入已保留。",
                "QUERY_PLAN_UNSUPPORTED", "当前查询计划暂不支持这类需求，请简化为受支持的查询，或在工作台手动配置。你的输入已保留。");
            f.task.put("status", "failed").put("errorMessage", "fixture-private-credential");
            for (var entry : expected.entrySet()) {
                f.task.put("errorCode", entry.getKey());
                JsonNode visible = f.service.get(f.request(null), "app", "endpoint", taskId);
                assertEquals(entry.getValue(), visible.path("errorMessage").asString());
                assertFalse(visible.toString().contains("fixture-private-credential"));
                f.task.put("errorCode", "VALIDATION_FAILED").putArray("diagnostics").addObject()
                    .put("code", entry.getKey()).put("message", "fixture-private-credential");
                assertEquals(entry.getValue(), f.service.get(f.request(null), "app", "endpoint", taskId).path("errorMessage").asString());
            }
            f.task.put("errorCode", "MODEL_AUTH_FAILED");
            assertFalse(f.service.get(f.request(null), "app", "endpoint", taskId).path("errorMessage").asString().contains("查询计划"));
            f.task.put("errorCode", "VALIDATION_FAILED").putArray("diagnostics").addObject()
                .put("code", "UNKNOWN").put("message", "QUERY_PLAN_INVALID fixture-private-credential");
            JsonNode unknown = f.service.get(f.request(null), "app", "endpoint", taskId);
            assertFalse(unknown.path("errorMessage").asString().contains("查询计划"));
            assertFalse(unknown.toString().contains("fixture-private-credential"));
        }
    }

    @Test void discussionAndExplicitGenerationCarryOwnedFrozenHistory() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft().put("interactionMode", "discuss");
            String root = f.create(first).path("id").asString();
            makeDiscussion(f.task, "可以按编号查询，请确认返回形状。");
            assertEquals("discuss", f.requests.getFirst().path("context").path("interactionMode").asString());
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", root, validationBody(first)));
            ObjectNode second = first.deepCopy().put("idempotencyKey", "discussion-two-123").put("conversationTaskId", root);
            ((ObjectNode)second.path("requirements")).put("businessLogic", "返回列表，参数使用字符串");
            String next = f.create(second).path("id").asString();
            var history = f.requests.getLast().path("context").path("conversationHistory");
            assertEquals(2, history.size());
            assertEquals(first.path("requirements").path("businessLogic"), history.get(0).path("content"));
            assertEquals("可以按编号查询，请确认返回形状。", history.get(1).path("content").asString());
            makeDiscussion(f.task, "按字符串参数匹配，返回列表。");
            ObjectNode generation = second.deepCopy().put("idempotencyKey", "explicit-generate-123").put("interactionMode", "generate").put("conversationTaskId", next);
            ((ObjectNode)generation.path("requirements")).put("businessLogic", "根据以上讨论生成");
            String generated = f.create(generation).path("id").asString();
            assertEquals(4, f.requests.getLast().path("context").path("conversationHistory").size());
            assertEquals("返回列表，参数使用字符串", f.requests.getLast().path("context").path("conversationHistory").get(2).path("content").asString());
            assertTrue(f.service.validate(f.auth(), "app", "endpoint", generated, validationBody(generation)).path("canApply").asBoolean());
            assertEquals(1, f.access.analyses.get(), "only explicit application validation should analyze a proposal");
        }
    }

    @Test void discussionLineageRejectsChangedScopeModeAndUnboundedHistory() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft().put("interactionMode", "discuss");
            String root=f.create(first).path("id").asString(); makeDiscussion(f.task, "请补充");
            ObjectNode next=first.deepCopy().put("idempotencyKey", "discussion-next-123").put("conversationTaskId", root);
            assertStatus(404, () -> f.service.create(f.auth(), "app", "other", next));
            ObjectNode changed=next.deepCopy(); ((ObjectNode)changed.path("draft")).put("sql", "select id from public.orders");
            assertStatus(409, () -> f.create(changed));
            ObjectNode sameKey=first.deepCopy().put("interactionMode", "generate"); assertStatus(409, () -> f.create(sameKey));
            ObjectNode conflicting=next.deepCopy().put("refineTaskId", root); assertStatus(400, () -> f.create(conflicting));
            ObjectNode invalid=first.deepCopy().put("interactionMode", "apply"); assertStatus(400, () -> f.create(invalid));
            ObjectNode injected=next.deepCopy(); injected.putArray("conversationHistory"); assertStatus(400, () -> f.create(injected));
            makeDiscussion(f.task, "汉".repeat(11000));
            assertStatus(400, () -> f.create(next));
            assertEquals(1, f.creates.get());
        }
    }

    @Test void discussionCreationRetryKeepsExactHistoryAndMode() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first=draft().put("interactionMode", "discuss");
            String root=f.create(first).path("id").asString();makeDiscussion(f.task, "返回列表吗？");
            ObjectNode next=first.deepCopy().put("idempotencyKey", "discuss-retry-123").put("conversationTaskId", root);
            f.failCreateOnce=true;assertStatus(503, () -> f.create(next));
            int gets=f.getIds.size();makeDiscussion(f.tasks.get(root), "changed remote content must not change retries");
            f.create(next); assertEquals(gets, f.getIds.size());
            assertEquals(f.requests.get(1), f.requests.get(2));
        }
    }

    static void makeClarification(ObjectNode task) {
        task.put("status","needs_clarification");
        ((ObjectNode)task.path("result")).put("status","needs_clarification").putNull("proposal").putArray("questions").addObject().put("id","q1").put("text","确认当前查询规则吗？");
    }

    static void makeDiscussion(ObjectNode task, String message) {
        task.put("status", "discussed");task.putObject("validation").put("staticChecksPassed", false).put("runtimeVerified", false);
        task.putObject("result").put("status", "discussed").put("message", message);
    }

    @Test void discussionGenerationClarificationKeepsFrozenHistoryAfterParentExpiry() throws Exception {
        MutableClock clock=new MutableClock();
        try(Fixture f=new Fixture(Duration.ofSeconds(15),100,clock)) {
            ObjectNode first=draft().put("interactionMode","discuss");
            String root=f.create(first).path("id").asString();makeDiscussion(f.task,"请确认过滤方式");
            clock.millis+=Duration.ofMinutes(10).toMillis();
            ObjectNode generate=first.deepCopy().put("idempotencyKey","history-generate-123").put("interactionMode","generate").put("conversationTaskId",root);
            String next=f.create(generate).path("id").asString();makeClarification(f.task);
            JsonNode frozen=f.requests.getLast().path("context").path("conversationHistory").deepCopy();
            ObjectNode answer=continuation(generate,next);answer.remove("conversationTaskId");
            String result=f.create(answer).path("id").asString();
            assertEquals(frozen,f.requests.getLast().path("context").path("conversationHistory"));
            assertEquals(f.requests.get(1).path("contextDigest"),f.requests.getLast().path("contextDigest"));
            clock.millis+=Duration.ofMinutes(21).toMillis();f.getIds.clear();
            assertTrue(f.service.validate(f.auth(),"app","endpoint",result,validationBody(answer)).path("canApply").asBoolean());
            assertEquals(List.of(result),f.getIds);
        }
    }

    @Test void changedResponseExampleDoesNotInheritOldShapeConsentThroughDiscussion() throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode first=draft();first.putObject("examples").put("responseJson","{\"id\":1}");
            String root=f.create(first).path("id").asString();
            ObjectNode refine=refinement(first,root);String next=f.create(refine).path("id").asString();
            assertTrue(f.requests.getLast().path("context").has("confirmedResponseShape"));
            ObjectNode discuss=refine.deepCopy().put("idempotencyKey","change-shape-123").put("interactionMode","discuss").put("conversationTaskId",next);discuss.remove("refineTaskId");
            ((ObjectNode)discuss.path("examples")).put("responseJson","{\"newId\":1}");
            f.create(discuss);
            assertFalse(f.requests.getLast().path("context").has("confirmedResponseShape"));
        }
    }

    @Test void groovyInputRowsNeverImplyConsentToChangeFinalResponseToAList() throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode first=draft();first.putObject("examples").put("responseJson","{\"id\":1}");
            String root=f.create(first).path("id").asString();
            ObjectNode response=(ObjectNode)f.task.path("result").path("proposal").path("responseContract");
            response.put("shape","array").putObject("envelope").put("json","{\"version\":\"groovy-response.v1\",\"script\":\"return [id:1]\"}");
            ObjectNode discuss=first.deepCopy().put("idempotencyKey","groovy-discuss-123").put("interactionMode","discuss").put("conversationTaskId",root);
            f.create(discuss);assertFalse(f.requests.getLast().path("context").has("confirmedResponseShape"));
            f.create(refinement(first,root));assertFalse(f.requests.getLast().path("context").has("confirmedResponseShape"));
        }
    }

    @Test void allClarificationQuestionsAndAnswersSurviveSwitchToDiscussion() throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode first=draft().put("interactionMode","generate");String root=f.create(first).path("id").asString();
            makeClarification(f.task);((ObjectNode)f.task.path("result")).putArray("questions").addObject().put("id","q1").put("text","手机号要精确还是模糊匹配？");
            ObjectNode answer=continuation(first,root);((ObjectNode)answer.path("answers").get(0)).put("value","  精确匹配，不用 LIKE  ");
            String next=f.create(answer).path("id").asString();
            makeClarification(f.task);((ObjectNode)f.task.path("result")).putArray("questions").addObject().put("id","q2").put("text","查不到员工时返回什么？");
            ObjectNode second=continuation(first,next).put("idempotencyKey","second-answer-123");
            ((ObjectNode)second.path("answers").get(0)).put("questionId","q2").put("value","返回空数组");
            String finalTask=f.create(second).path("id").asString();
            ObjectNode discuss=first.deepCopy().put("idempotencyKey","after-answers-123").put("interactionMode","discuss").put("conversationTaskId",finalTask);
            f.create(discuss);JsonNode history=f.requests.getLast().path("context").path("conversationHistory");
            assertTrue(history.toString().contains("手机号要精确还是模糊匹配？"));
            assertTrue(history.toString().contains("  精确匹配，不用 LIKE  "));
            assertTrue(history.toString().contains("查不到员工时返回什么？"));
            assertTrue(history.toString().contains("返回空数组"));
        }
    }

    @Test void validationFailureShowsSafeActionableCauseWithoutRemoteSecrets() throws Exception {
        try (Fixture f = new Fixture()) {
            var task=f.create(draft());
            f.task.put("status","failed").put("errorCode","VALIDATION_FAILED").put("errorMessage","fixture-private-credential");
            f.task.putArray("diagnostics").addObject().put("code","EXAMPLE_PARAMETER_TYPE").put("message","fixture-private-credential");
            var visible=f.service.get(f.request(null),"app","endpoint",task.path("id").asString());
            assertTrue(visible.path("errorMessage").asString().contains("参数类型"));
            assertTrue(visible.path("errorMessage").asString().contains("请求 JSON"));
            assertFalse(visible.toString().contains("fixture-private-credential"));
            ((ObjectNode)f.task.path("diagnostics").get(0)).put("code","GROOVY_SYNTAX");
            var scriptFailure=f.service.get(f.request(null),"app","endpoint",task.path("id").asString());
            assertTrue(scriptFailure.path("errorMessage").asString().contains("Groovy"));
            assertTrue(scriptFailure.path("errorMessage").asString().contains("括号"));
            assertFalse(scriptFailure.toString().contains("fixture-private-credential"));
            f.task.put("errorCode", "MODEL_OUTPUT_INVALID");
            var malformed=f.service.get(f.request(null),"app","endpoint",task.path("id").asString());
            assertTrue(malformed.path("errorMessage").asString().contains("格式"));
            assertFalse(malformed.path("errorMessage").asString().contains("配置"));
            assertFalse(malformed.toString().contains("fixture-private-credential"));
            for (String code:java.util.List.of("MODEL_TIMEOUT","MODEL_INCOMPLETE","MODEL_TRANSPORT_ERROR")) {
                f.task.put("errorCode",code);
                var message=f.service.get(f.request(null),"app","endpoint",task.path("id").asString()).path("errorMessage").asString();
                assertFalse(message.contains("配置"));
                assertTrue(message.contains("输入已保留"));
            }
            f.task.put("errorCode","MODEL_AUTH_FAILED");
            assertFalse(f.service.get(f.request(null),"app","endpoint",task.path("id").asString()).toString().contains("fixture-private-credential"));
        }
    }

    @Test void unsavedDraftRouteGeneratesAndValidatesWithoutReadingOrSavingEndpoint() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); ((ObjectNode)body.path("draft")).put("rowVersion", 0);
            String path = "/api/apps/app/sql-agent/drafts/11111111-1111-4111-8111-111111111111/tasks";
            SqlAgentHttp http = new SqlAgentHttp(f.service);
            assertTrue(SqlAgentHttp.matches(path));
            var created = http.handle("POST", path, f.auth(), new java.io.ByteArrayInputStream(body.toString().getBytes(StandardCharsets.UTF_8)));
            assertEquals(202, created.status());
            String id = created.body().path("id").asString();
            assertEquals(200, http.handle("GET", path + "/" + id, f.request(null), java.io.InputStream.nullInputStream()).status());
            var valid = http.handle("POST", path + "/" + id + "/validate", f.auth(), new java.io.ByteArrayInputStream(validationBody(body).toString().getBytes(StandardCharsets.UTF_8)));
            assertTrue(valid.body().path("canApply").asBoolean());
            assertEquals(0, f.access.endpointReads.get());
            assertStatus(404, () -> http.handle("GET", path.replace("11111111-1111", "22222222-2222") + "/" + id, f.request(null), java.io.InputStream.nullInputStream()));
            ObjectNode changed = validationBody(body); ((ObjectNode)changed.path("draft")).put("sql", "select 1");
            assertStatus(409, () -> http.handle("POST", path + "/" + id + "/validate", f.auth(), new java.io.ByteArrayInputStream(changed.toString().getBytes(StandardCharsets.UTF_8))));
            f.access.sourceRevision++;
            assertStatus(409, () -> http.handle("POST", path + "/" + id + "/validate", f.auth(), new java.io.ByteArrayInputStream(validationBody(body).toString().getBytes(StandardCharsets.UTF_8))));
        }
    }

    @Test void draftSessionsKeepAppBoundaryVersionAndExpiryGuards() throws Exception {
        MutableClock clock = new MutableClock();
        try (Fixture f = new Fixture(Duration.ofSeconds(15), 100, clock)) {
            ObjectNode body = draft();
            String session = "~draft-11111111-1111-4111-8111-111111111111";
            assertStatus(409, () -> f.service.create(f.auth(), "app", session, body));
            ((ObjectNode)body.path("draft")).put("rowVersion", 0);
            assertStatus(404, () -> f.service.create(f.auth(), "missing-app", session, body));
            assertEquals(0, f.creates.get());
            var task = f.service.create(f.auth(), "app", session, body);
            assertStatus(404, () -> f.service.get(f.request(null), "app", "endpoint", task.path("id").asString()));
            ObjectNode changed = body.deepCopy(); ((ObjectNode)changed.path("requirements")).put("businessLogic", "changed");
            assertStatus(409, () -> f.service.create(f.auth(), "app", session, changed));
            clock.millis += Duration.ofMinutes(31).toMillis();
            assertStatus(404, () -> f.service.get(f.request(null), "app", session, task.path("id").asString()));
            assertEquals(0, f.access.endpointReads.get());
        }
    }

    @Test void localBoundaryRequiresLiteralLoopbackHostExactOriginAndCsrf() throws Exception {
        try (Fixture f = new Fixture()) {
            var status = f.service.status(f.request(null));
            assertTrue(status.path("enabled").asBoolean());
            assertFalse(status.toString().contains("fixture-private-credential"));
            assertFalse(status.toString().contains(f.remoteUrl));
            assertStatus(403, () -> f.service.status(new LocalRequest("10.0.0.1", "localhost", null, null)));
            for (String host : List.of("evil.example", "localhost.evil.example", "localhost@evil.example", "127.0.0.2", "localhost,evil", "localhost:bad"))
                assertStatus(403, () -> f.service.status(new LocalRequest("127.0.0.1", host, null, null)));
            assertStatus(403, () -> f.service.status(new LocalRequest("127.0.0.1", "localhost", ORIGIN + ".evil", null)));
            assertStatus(403, () -> f.service.create(f.request("wrong"), "app", "endpoint", draft()));
            assertStatus(403, () -> f.service.create(f.request(null), "app", "endpoint", draft()));
            assertEquals(0, f.creates.get());
            assertTrue(f.service.status(new LocalRequest("::1", "[::1]:8080", null, null)).path("enabled").asBoolean());
        }
    }

    @Test void preparesAuthoritativeTablesAndMapsReadyProposalWithoutAnyExecutionPath() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft();
            ((ObjectNode) body.path("draft")).put("sql", "select id from public.orders");
            var task = f.create(body);
            var submitted = f.requests.getFirst();
            assertEquals(ACTOR, submitted.path("actorId").asString());
            assertEquals("local", submitted.path("tenantId").asString());
            assertEquals("POST", submitted.path("context").path("requestMethod").asString(), "the model needs the workbench method to generate compatible parameter paths");
            assertEquals(1, submitted.path("context").path("tables").size());
            assertFalse(submitted.toString().contains("fetchedAt"));
            assertFalse(submitted.toString().contains("fixture-private-credential"));
            assertEquals("int8", submitted.path("context").path("tables").get(0).path("columns").get(0).path("type").asString());
            var validated = f.service.validate(f.auth(), "app", "endpoint", task.path("id").asString(), validationBody(body));
            assertTrue(validated.path("canApply").asBoolean());
            JsonNode patch = validated.path("configPatch");
            assertEquals(Set.of("sql", "params", "jsonExample", "responseShape", "responseTemplate"), patch.propertyNames());
            assertEquals("", patch.path("responseTemplate").asString());
            assertEquals("integer", patch.path("params").get(0).path("type").asString());
            assertEquals("data.id", patch.path("params").get(0).path("requestPath").asString());
            assertEquals(1, f.access.analyses.get());
            assertTrue(f.access.refreshes.contains(true));
            assertEquals("fixture-private-credential", f.authorization.replace("Bearer ", ""));
            assertEquals(submitted.path("resourceRef").asString(), f.resourceHeader);
        }
    }

    @Test void explicitSelectionDoesNotRestoreTablesFromThePreviousDraftSql() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body=draft();
            ((ObjectNode)body.path("draft")).put("sql", "SELECT o.id FROM public.orders o JOIN public.order_items i ON o.id=i.id JOIN public.organizations g ON i.id=g.id");
            var task=f.create(body);
            var selected=f.requests.getLast().path("context").path("tables");
            assertEquals(1,selected.size(),"explicit selected tables are authoritative even when an old JOIN remains in the draft");
            assertEquals("orders",selected.get(0).path("name").asString());
            assertEquals(body.path("draft").path("sql"),f.requests.getLast().path("context").path("currentSql"),"old draft stays visible as reference, not metadata scope");
            assertTrue(f.service.validate(f.auth(),"app","endpoint",task.path("id").asString(),validationBody(body)).path("canApply").asBoolean());
        }
    }

    @Test void emptySelectionStillDiscoversTablesFromTheDraftSql() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body=draft();body.putArray("tables");
            ((ObjectNode)body.path("draft")).put("sql","SELECT o.id FROM public.orders o JOIN public.order_items i ON o.id=i.id");
            f.create(body);
            var tables=f.requests.getLast().path("context").path("tables");
            assertEquals(2,tables.size());
            assertEquals(Set.of("orders","order_items"),Set.of(tables.get(0).path("name").asString(),tables.get(1).path("name").asString()));
        }
    }

    @Test void createRetryFreezesPreparedBodyAndRejectsChangedInputForSameKey() throws Exception {
        try (Fixture f = new Fixture()) {
            f.failCreateOnce = true;
            ObjectNode body = draft();
            assertStatus(503, () -> f.create(body));
            f.access.columnType = "text";
            f.create(body);
            assertEquals(2, f.requests.size());
            assertEquals(f.requests.get(0), f.requests.get(1), "an unknown outcome must retry the identical prepared request");
            assertEquals(f.keys.get(0), f.keys.get(1));
            ObjectNode changed = body.deepCopy();
            ((ObjectNode) changed.path("requirements")).put("businessLogic", "changed");
            assertStatus(409, () -> f.create(changed));
        }
    }


    @Test void rejectedClarificationHistoryReleasesOnlyUnacceptedSnapshotForSameKeyCorrection() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); String id = f.create(first).path("id").asString();
            makeClarification(f.task);
            ObjectNode answer = continuation(first, id);
            ((ObjectNode)answer.path("answers").get(0)).put("value", "x".repeat(8000));
            f.rejectCreateStatus = 413; f.rejectCreateCode = "CLARIFICATION_HISTORY_LIMIT";
            RuleException rejected = assertStatus(413, () -> f.create(answer));
            assertEquals("CLARIFICATION_HISTORY_LIMIT", rejected.code);
            assertEquals(1, f.tasks.size(), "the rejected request was not admitted upstream");
            ObjectNode corrected = answer.deepCopy(); ((ObjectNode)corrected.path("answers").get(0)).put("value", "yes");
            f.rejectCreateStatus = 0;
            assertEquals("ready", f.create(corrected).path("status").asString());
            assertEquals(f.keys.get(1), f.keys.get(2), "the user can shorten a rejected answer with the same key");
            assertEquals("yes", f.requests.getLast().path("answers").get(0).path("value").asString());
            ObjectNode changedAfterAcceptance = corrected.deepCopy(); ((ObjectNode)changedAfterAcceptance.path("answers").get(0)).put("value", "different");
            assertStatus(409, () -> f.create(changedAfterAcceptance));
        }
    }


    @Test void historyRejectionNeverDiscardsAnAlreadyKnownTaskSnapshot() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); String id = f.create(first).path("id").asString();
            f.rejectCreateStatus = 413; f.rejectCreateCode = "CLARIFICATION_HISTORY_LIMIT";
            assertStatus(413, () -> f.create(first));
            ObjectNode changed = first.deepCopy(); ((ObjectNode)changed.path("requirements")).put("businessLogic", "changed");
            assertStatus(409, () -> f.create(changed));
            assertEquals(id, f.service.get(f.auth(), "app", "endpoint", id).path("id").asString());
        }
    }

    @Test void unknownCreationOutcomesKeepFrozenClarificationAndRejectSameKeyChanges() throws Exception {
        for (int rejectedStatus : List.of(503, 413)) {
            try (Fixture f = new Fixture()) {
                ObjectNode first = draft(); String id = f.create(first).path("id").asString();
                makeClarification(f.task);
                ObjectNode answer = continuation(first, id);
                f.rejectCreateStatus = rejectedStatus;
                f.rejectCreateCode = rejectedStatus == 503 ? "CLARIFICATION_HISTORY_LIMIT" : "UNRECOGNIZED_LIMIT";
                assertStatus(503, () -> f.create(answer));
                ObjectNode changed = answer.deepCopy(); ((ObjectNode)changed.path("answers").get(0)).put("value", "shorter");
                assertStatus(409, () -> f.create(changed));
                int gets = f.getIds.size();
                f.rejectCreateStatus = 0;
                f.create(answer);
                assertEquals(f.requests.get(1), f.requests.get(2));
                assertEquals(f.keys.get(1), f.keys.get(2));
                assertEquals(gets, f.getIds.size(), "unknown result retry must not re-read its ancestor");
            }
        }
    }

    @Test void continuationKeepsOriginalDigestAndRejectsCrossEndpointTaskAccess() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft();
            String id = f.create(first).path("id").asString();
            assertStatus(404, () -> f.service.get(f.auth(), "app", "other", id));
            assertStatus(404, () -> f.service.cancel(f.auth(), "app", "other", id));
            assertStatus(404, () -> f.service.validate(f.auth(), "app", "other", id, validationBody(first)));
            makeClarification(f.task);
            f.access.fetchedAt = "later";
            ObjectNode next = first.deepCopy().put("idempotencyKey", "next-round-123").put("previousTaskId", id);
            next.putArray("answers").addObject().put("questionId", "q1").put("value", "yes");
            f.create(next);
            assertEquals(f.requests.getFirst().path("contextDigest"), f.requests.getLast().path("contextDigest"));
            assertEquals(f.requests.getFirst().path("sourceRevision"), f.requests.getLast().path("sourceRevision"));
            assertEquals(f.requests.getFirst().path("context"), f.requests.getLast().path("context"));
        }
    }

    @Test void validateRejectsChangedDraftSelectionSavedVersionSourceAndStructure() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); String id = f.create(body).path("id").asString();
            ObjectNode modified = validationBody(body); ((ObjectNode) modified.path("draft")).put("sql", "select 2");
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, modified));
            ObjectNode selection = validationBody(body); selection.putArray("tables").addObject().put("schema", "public").put("name", "other");
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, selection));
            f.access.rowVersion++;
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            f.access.rowVersion--; f.access.sourceRevision++;
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            f.access.sourceRevision--; f.access.columnType = "text";
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
        }
    }

    @Test void validatesOnlyOwnedRemoteReadyResultAndCancellationBlocksApply() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); String id = f.create(body).path("id").asString();
            f.task.put("actorId", "another-actor");
            assertStatus(404, () -> f.service.get(f.auth(), "app", "endpoint", id));
            f.task.put("actorId", ACTOR).put("status", "generating");
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            f.task.put("status", "ready");
            f.service.cancel(f.auth(), "app", "endpoint", id);
            assertEquals(1, f.cancels.get());
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
        }
    }

    @Test void mappingRejectsLossyTypesEnvelopeBadBindingAndWriteSql() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); String id = f.create(body).path("id").asString();
            ObjectNode original = ((ObjectNode) f.task.path("result").path("proposal")).deepCopy();
            for (String type : List.of("date", "datetime", "uuid", "array", "json")) {
                ObjectNode p = original.deepCopy(); ((ObjectNode)p.path("parameters").get(0)).put("valueType", type);
                f.proposal(p);
                assertStatus(400, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            }
            ObjectNode envelope = original.deepCopy(); ((ObjectNode)envelope.path("responseContract")).putObject("envelope").put("json", "{}"); f.proposal(envelope);
            assertStatus(400, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            ObjectNode badExample = original.deepCopy(); ((ObjectNode)badExample.path("requestExample")).put("json", "{\"data\":{\"id\":\"oops\"}}"); f.proposal(badExample);
            assertStatus(400, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            f.proposal(original.deepCopy().put("sql", "delete from public.orders where id=:id"));
            assertStatus(400, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
        }
    }

    @Test void multilineSqlAndExactDecimalExamplesRemainLossless() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); String id = f.create(body).path("id").asString();
            ObjectNode proposal = (ObjectNode) f.task.path("result").path("proposal");
            proposal.put("sql", "SELECT id\nFROM public.orders\nWHERE id = :id");
            ((ObjectNode)proposal.path("parameters").get(0)).put("valueType", "number");
            ((ObjectNode)proposal.path("requestExample")).put("json", "{\"data\":{\"id\":12345678901234567890.12345678901234567890}}");
            var result = f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body));
            assertTrue(result.path("canApply").asBoolean());
            assertTrue(result.path("configPatch").path("jsonExample").asString().contains("12345678901234567890.1234567890123456789"));
        }
    }

    @Test void getContextDeclaresFlatScalarPathsAndOnlyFlatProposalCanBeApplied() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); ((ObjectNode)body.path("draft")).put("method", "GET");
            String id = f.create(body).path("id").asString(); JsonNode context = f.requests.getFirst().path("context");
            assertEquals("GET", context.path("requestMethod").asString()); assertEquals("flat", context.path("requestPathStyle").asString());
            assertEquals(JSON.readTree("[\"string\",\"integer\",\"number\",\"boolean\"]"), context.path("requestParameterTypes"));
            assertStatus(400, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
            ObjectNode p = (ObjectNode) f.task.path("result").path("proposal");
            ((ObjectNode)p.path("parameters").get(0)).put("requestPath", "id"); ((ObjectNode)p.path("requestExample")).put("json", "{\"id\":1}");
            var validated = f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body));
            assertTrue(validated.path("canApply").asBoolean()); assertTrue(validated.path("configPatch").path("params").get(0).path("requestPath").isNull());
        }
    }

    @Test void metadataConnectionFailuresKeepActionableSafeDiagnostics() throws Exception {
        for (RuleException failure : List.of(
                new RuleException(504, "fixture-private-jdbc-timeout", "private-field", "private-limit", null, null, "METADATA_TIMEOUT"),
                new RuleException(503, "fixture-private-jdbc-connection", "private-field", "private-limit", null, null, "METADATA_UNAVAILABLE"),
                new RuleException(422, "fixture-private-column-comment", "private-field", "private-limit", null, null, "METADATA_TOO_LARGE"))) {
            try (Fixture f = new Fixture()) {
                failure.details.put("private-detail", "fixture-private-credential");
                f.access.metadataFailure = failure;
                ObjectNode body = draft();
                RuleException error = assertStatus(failure.status, () -> f.create(body));
                assertEquals(failure.code, error.code);
                assertTrue(error.getMessage().contains("表结构"));
                assertFalse(error.getMessage().contains("fixture-private"));
                assertNull(error.field);
                assertNull(error.limit);
                assertTrue(error.details.isEmpty());
                assertEquals(0, f.creates.get(), "metadata failure must precede remote admission");
                f.access.metadataFailure = null;
                assertDoesNotThrow(() -> f.create(body), "metadata recovery may retry the unchanged input and key");
                assertEquals(1, f.creates.get());
            }
        }
    }

    @Test void unknownMetadataFailuresStillHideInternalDetails() throws Exception {
        try (Fixture f = new Fixture()) {
            f.access.metadataFailure = new RuleException(500, "fixture-private-credential", null, null, null, null, "METADATA_INTERNAL");
            RuleException error = assertStatus(503, () -> f.create(draft()));
            assertEquals("SQL_AGENT_UNAVAILABLE", error.code);
            assertFalse(error.getMessage().contains("fixture-private"));
            assertEquals(0, f.creates.get());
        }
    }

    @Test void metadataFailureAndContextOverflowNeverContactRemote() throws Exception {
        try (Fixture f = new Fixture()) {
            f.access.fail = true;
            assertStatus(503, () -> f.create(draft()));
            assertEquals(0, f.creates.get());
            f.access.fail = false; f.access.comment = "x".repeat(132000);
            assertStatus(400, () -> f.create(draft().put("idempotencyKey", "second-create-123")));
            assertEquals(0, f.creates.get());
        }
    }

    @Test void transportRejectsRedirectOversizeAndSlowResponsesWithSanitizedErrors() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int code : List.of(302, 503)) {
                f.responseCode = code;
                RuleException error = assertStatus(503, () -> f.create(draft().put("idempotencyKey", "response-" + code)));
                assertFalse(error.getMessage().contains(f.remoteUrl));
                assertFalse(error.getMessage().contains("fixture-private-credential"));
            }
            f.responseCode = 200; f.oversize = true;
            assertStatus(503, () -> f.create(draft().put("idempotencyKey", "oversize-123")));
            f.oversize = false; f.delayMillis = 3500;
            long begin = System.nanoTime();
            assertStatus(503, () -> f.create(draft().put("idempotencyKey", "timeout-123")));
            assertTrue(Duration.ofNanos(System.nanoTime() - begin).compareTo(Duration.ofMillis(3400)) < 0, "entire response has a three-second deadline");
        }
    }

    @Test void preparationBudgetIncludesMetadataAndCapacityDoesNotEvictProtectedKeys() throws Exception {
        try (Fixture f = new Fixture(Duration.ofMillis(70), 1)) {
            f.access.delayMillis = 300;
            assertStatus(503, () -> f.create(draft()));
            assertEquals(0, f.creates.get());
        }
        try (Fixture f = new Fixture(Duration.ofSeconds(15), 1)) {
            f.create(draft());
            assertStatus(429, () -> f.create(draft().put("idempotencyKey", "another-create-123")));
        }
    }

    @Test void snapshotExpiresAfterThirtyMinutesAndFreesCapacity() throws Exception {
        MutableClock clock = new MutableClock();
        try (Fixture f = new Fixture(Duration.ofSeconds(15), 1, clock)) {
            String id = f.create(draft()).path("id").asString();
            clock.millis += Duration.ofMinutes(30).toMillis();
            assertStatus(404, () -> f.service.get(f.auth(), "app", "endpoint", id));
            assertNotNull(f.create(draft().put("idempotencyKey", "after-expiry-123")));
        }
    }

    @Test void savedRevisionChangingDuringStaticValidationBlocksApplication() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode body = draft(); String id = f.create(body).path("id").asString();
            f.access.onAnalyze = () -> f.access.savedRevision = "concurrently-changed";
            assertStatus(409, () -> f.service.validate(f.auth(), "app", "endpoint", id, validationBody(body)));
        }
    }

    @Test void invalidUrlsAndImplicitModeStayDisabledWithoutLeakingCredential() {
        for (String url : List.of("example.test", "//example.test", "https://user:secret@example.test", "https://example.test/?token=secret", "file:///tmp/agent", "http://example.test/#secret")) {
            var settings = SqlAgentSettings.from(Map.of("LINGYE_SQL_AGENT_MODE", "local-single-user", "LINGYE_AGENT_URL", url, "LINGYE_AGENT_CREDENTIAL", "secret", "LINGYE_AGENT_CONSOLE_URL", url));
            try (var service = new SqlAgentService(settings, new Access())) {
                var status = service.status(new LocalRequest("127.0.0.1", "localhost", null, null));
                assertFalse(status.path("enabled").asBoolean()); assertFalse(status.has("consoleUrl")); assertFalse(status.toString().contains("secret"));
            }
        }
        var implicit = SqlAgentSettings.from(Map.of("LINGYE_AGENT_URL", "http://localhost:8080", "LINGYE_AGENT_CREDENTIAL", "secret"));
        try (var service = new SqlAgentService(implicit, new Access())) { assertFalse(service.status(new LocalRequest("127.0.0.1", "localhost", null, null)).path("enabled").asBoolean()); }
    }


    @Test void readyRefinementUsesCurrentExamplesAndOnlyFrozenServerProposal() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft();
            first.putObject("examples").put("requestJson", "{\"id\":9007199254740993}").put("responseJson", "[{\"id\":1}]");
            String id = f.create(first).path("id").asString();
            ((ObjectNode)f.task.path("result")).put("assistant", "untrusted extra result field").putObject("previousProposal").put("history", "not forwarded");
            ObjectNode refine = refinement(first, id);
            ((ObjectNode)refine.path("examples")).put("requestJson", "{\"id\":9007199254740995}");
            f.create(refine);
            JsonNode submitted = f.requests.getLast(), context = submitted.path("context");
            assertEquals(refine.path("examples"), context.path("examples"));
            assertEquals(Set.of("requirements", "assumptions", "proposal"), context.path("previousProposal").propertyNames());
            assertEquals("select id from public.orders where id=:id", context.path("previousProposal").path("proposal").path("sql").asString());
            assertFalse(context.path("previousProposal").has("previousProposal"));
            assertFalse(submitted.has("refineTaskId"));
            assertFalse(context.has("confirmedResponseShape"), "array examples do not need an object-shape confirmation marker");
            assertNotEquals(f.requests.getFirst().path("contextDigest"), submitted.path("contextDigest"));
            assertEquals(f.requests.getFirst().path("sourceRevision"), submitted.path("sourceRevision"));
            assertEquals(Boolean.TRUE, f.access.refreshes.getLast(), "refinement must re-read real metadata");
        }
    }


    @Test void refinementShapeConfirmationComesOnlyFromUnchangedExampleAndReadyServerProposal() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); first.putObject("examples").put("responseJson", "{\"id\":1}");
            String root = f.create(first).path("id").asString();
            ObjectNode next = refinement(first, root);
            f.create(next);
            assertEquals("rows", f.requests.getLast().path("context").path("confirmedResponseShape").asString());
            next = refinement(first, root).put("idempotencyKey", "changed-example-123");
            ((ObjectNode)next.path("examples")).put("responseJson", "{\"id\":2}");
            f.create(next);
            assertFalse(f.requests.getLast().path("context").has("confirmedResponseShape"));
            ObjectNode injected = draft().put("confirmedResponseShape", "rows");
            assertStatus(400, () -> f.create(injected));
        }
    }

    @Test void refinementRejectsNonReadyCancelledCrossResourceAndUnverifiedTasks() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); String id = f.create(first).path("id").asString();
            ObjectNode refine = refinement(first, id);
            for (String status : List.of("queued", "generating", "needs_clarification", "failed", "cancelled", "timed_out")) {
                f.task.put("status", status);
                assertStatus(409, () -> f.create(refine));
            }
            f.task.put("status", "ready");
            ((ObjectNode)f.task.path("validation")).put("staticChecksPassed", false);
            assertStatus(409, () -> f.create(refine));
            ((ObjectNode)f.task.path("validation")).put("staticChecksPassed", true);
            assertStatus(404, () -> f.service.create(f.auth(), "app", "other", refine));
            f.task.put("actorId", "wrong-actor");
            assertStatus(404, () -> f.create(refine));
            f.task.put("actorId", ACTOR);
            f.service.cancel(f.auth(), "app", "endpoint", id);
            assertStatus(409, () -> f.create(refine));
            assertEquals(1, f.creates.get());
        }
    }

    @Test void refinementRejectsChangedDraftSelectedTablesSavedSourceOrStructure() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); String id = f.create(first).path("id").asString();
            ObjectNode refine = refinement(first, id);
            ObjectNode changedDraft = refine.deepCopy(); ((ObjectNode)changedDraft.path("draft")).put("sql", "select id from public.orders");
            assertStatus(409, () -> f.create(changedDraft));
            ObjectNode changedTables = refine.deepCopy(); changedTables.putArray("tables").addObject().put("schema", "public").put("name", "other");
            assertStatus(409, () -> f.create(changedTables));
            f.access.rowVersion++;
            assertStatus(409, () -> f.create(refine));
            f.access.rowVersion--; f.access.savedRevision = "another-saved-revision";
            assertStatus(409, () -> f.create(refine));
            f.access.savedRevision = "saved-revision"; f.access.sourceRevision++;
            assertStatus(409, () -> f.create(refine));
            f.access.sourceRevision--; f.access.columnType = "text";
            assertStatus(409, () -> f.create(refine));
            assertEquals(1, f.creates.get());
        }
    }

    @Test void clarificationRequiresClarificationTaskAndUnchangedExplicitOriginalInputs() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); first.putObject("examples").put("requestJson", "{\"id\":1}");
            String id = f.create(first).path("id").asString();
            ObjectNode next = continuation(first, id);
            assertStatus(409, () -> f.create(next));
            makeClarification(f.task);
            for (String name : List.of("requirements", "relations", "examples", "draft", "tables")) {
                ObjectNode changed = next.deepCopy();
                if (name.equals("examples")) ((ObjectNode)changed.path(name)).put("requestJson", "{\"id\":2}");
                if (name.equals("requirements")) ((ObjectNode)changed.path(name)).put("businessLogic", "different requirement");
                if (name.equals("relations")) changed.putArray(name).add("different relation");
                if (name.equals("draft")) ((ObjectNode)changed.path(name)).put("sql", "select id from public.orders");
                if (name.equals("tables")) changed.putArray(name).addObject().put("schema", "public").put("name", "other");
                assertStatus(409, () -> f.create(changed));
            }
            ObjectNode removedExamples = next.deepCopy(); removedExamples.remove("examples");
            assertStatus(409, () -> f.create(removedExamples));
            f.create(next);
            assertEquals(f.requests.getFirst().path("contextDigest"), f.requests.getLast().path("contextDigest"));
        }
    }

    @Test void refinedClarificationRetainsProjectionAndValidatesAfterAncestorsExpire() throws Exception {
        MutableClock clock = new MutableClock();
        try (Fixture f = new Fixture(Duration.ofSeconds(15), 100, clock)) {
            ObjectNode first = draft(); first.putObject("examples").put("requestJson", "{\"id\":9007199254740993}").put("responseJson", "{\"id\":1}");
            String root = f.create(first).path("id").asString();
            clock.millis += Duration.ofMinutes(10).toMillis();
            ObjectNode refine = refinement(first, root);
            String refining = f.create(refine).path("id").asString();
            JsonNode frozen = f.requests.getLast().path("context").path("previousProposal").deepCopy();
            assertEquals("rows", f.requests.getLast().path("context").path("confirmedResponseShape").asString());
            makeClarification(f.task);
            clock.millis += Duration.ofMinutes(10).toMillis();
            ObjectNode next = continuation(refine, refining);
            String finalId = f.create(next).path("id").asString();
            assertEquals(frozen, f.requests.getLast().path("context").path("previousProposal"));
            assertEquals("rows", f.requests.getLast().path("context").path("confirmedResponseShape").asString());
            assertEquals(f.requests.get(1).path("contextDigest"), f.requests.getLast().path("contextDigest"));
            clock.millis += Duration.ofMinutes(21).toMillis();
            assertStatus(404, () -> f.service.get(f.auth(), "app", "endpoint", root));
            assertStatus(404, () -> f.service.get(f.auth(), "app", "endpoint", refining));
            f.getIds.clear();
            var result = f.service.validate(f.auth(), "app", "endpoint", finalId, validationBody(next));
            assertTrue(result.path("canApply").asBoolean());
            assertEquals(Set.of("sql", "params", "jsonExample", "responseShape", "responseTemplate"), result.path("configPatch").propertyNames());
            assertEquals(List.of(finalId), f.getIds, "validation must not look up expired ancestors");
        }
    }

    @Test void unknownRefinementCreationRetriesIdenticalRequestWithoutReadingAncestorAgain() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft(); String id = f.create(first).path("id").asString();
            ObjectNode refine = refinement(first, id);
            f.failCreateOnce = true;
            assertStatus(503, () -> f.create(refine));
            assertEquals(2, f.requests.size());
            int gets = f.getIds.size();
            f.tasks.remove(id);
            f.access.columnType = "text";
            f.create(refine);
            assertEquals(gets, f.getIds.size());
            assertEquals(f.requests.get(1), f.requests.get(2));
            assertEquals(f.keys.get(1), f.keys.get(2));
        }
    }

    @Test void conversationInputsAndCombinedContextRemainBounded() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode invalid = draft(); invalid.putNull("examples");
            assertStatus(400, () -> f.create(invalid));
            ObjectNode badExample = draft(); badExample.putObject("examples").put("requestJson", "{\"id\":1} {}"); assertStatus(400, () -> f.create(badExample));
            ObjectNode both = continuation(draft(), "other-task").put("refineTaskId", "ready-task");
            assertStatus(400, () -> f.create(both));
            for (String name : List.of("assistant", "system", "previousProposal")) {
                ObjectNode injected = draft(); injected.putObject(name).put("sql", "select 1");
                assertStatus(400, () -> f.create(injected));
            }
            ObjectNode overBody = draft(); ((ObjectNode)overBody.path("draft")).put("jsonExample", "x".repeat(144 * 1024));
            assertStatus(400, () -> f.create(overBody));
            f.access.comment = "x".repeat(75000);
            ObjectNode first = draft(); String root = f.create(first).path("id").asString();
            ((ObjectNode)f.task.path("result").path("requirements")).put("businessLogic", "x".repeat(60000));
            assertStatus(400, () -> f.create(refinement(first, root)));
            assertEquals(1, f.creates.get());
        }
    }

    static ObjectNode refinement(ObjectNode first, String id) {
        ObjectNode next = first.deepCopy().put("idempotencyKey", "refine-round-123").put("refineTaskId", id);
        next.remove("previousTaskId"); next.remove("answers");
        ((ObjectNode)next.path("requirements")).put("businessLogic", "Use fuzzy matching instead");
        return next;
    }
    static ObjectNode continuation(ObjectNode first, String id) {
        ObjectNode next = first.deepCopy().put("idempotencyKey", "answer-round-123").put("previousTaskId", id);
        next.remove("refineTaskId");
        next.putArray("answers").addObject().put("questionId", "q1").put("value", "yes");
        return next;
    }

    static final class MutableClock extends Clock {
        long millis = 100000;
        public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return this; }
        public java.time.Instant instant() { return java.time.Instant.ofEpochMilli(millis); }
        public long millis() { return millis; }
    }

    static ObjectNode draft() {
        return (ObjectNode) JSON.readTree("""
          {"idempotencyKey":"create-task-123", "draft":{"mode":"script","method":"POST","datasourceId":"source","rowVersion":1,"sql":"","params":[],"jsonExample":"","responseShape":"rows","responseTemplate":"old template","responseEncoding":"legacy"},
           "tables":[{"schema":"public","name":"orders"}],"requirements":{"businessLogic":"查订单","inputs":["id 整数"],"outputs":["id"]},"relations":[]}
          """);
    }
    static ObjectNode validationBody(ObjectNode create) { ObjectNode n = JSON.createObjectNode(); n.set("draft", create.path("draft").deepCopy()); n.set("tables", create.path("tables").deepCopy()); return n; }
    static RuleException assertStatus(int status, org.junit.jupiter.api.function.Executable action) { RuleException error = assertThrows(RuleException.class, action); assertEquals(status, error.status, error.getMessage()); return error; }

    static final class Access implements SqlAgentService.Access {
        volatile long rowVersion = 1, sourceRevision = 1, delayMillis;
        volatile String columnType = "int8", fetchedAt = "now", comment = "", savedRevision = "saved-revision";
        volatile Runnable onAnalyze = () -> {};
        volatile boolean fail;
        volatile RuleException metadataFailure;
        final AtomicInteger endpointReads = new AtomicInteger();
        final AtomicInteger analyses = new AtomicInteger(); final List<Boolean> refreshes = new CopyOnWriteArrayList<>();
        public void app(String app) { if (!"app".equals(app)) throw RuleException.notFound("app missing"); }
        public JsonNode endpoint(String app, String endpoint) { endpointReads.incrementAndGet(); return JSON.createObjectNode().put("id", endpoint).put("appId", app).put("rowVersion", rowVersion).put("revisionId", savedRevision).put("datasourceId", "source"); }
        public SqlAgentService.Source source(String id) { return new SqlAgentService.Source(sourceRevision, "public"); }
        public MetadataService.TableStructure table(String id, String schema, String name, boolean refresh) {
            refreshes.add(refresh);
            if (metadataFailure != null) throw metadataFailure;
            if (fail) throw RuleException.coded(503, "fixture unavailable");
            try { if (delayMillis > 0) Thread.sleep(delayMillis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw RuleException.coded(503, "interrupted"); }
            return new MetadataService.TableStructure(schema, name, comment, List.of(new MetadataService.ColumnInfo("id", columnType, false, null, "", true, true)), List.of(), fetchedAt);
        }
        public SqlAnalysis.Analysis analyze(JsonNode body) { analyses.incrementAndGet(); onAnalyze.run(); return SqlAnalysis.analyze(body.path("sql").asString(), body.path("method").asString()); }
    }

    static final class Fixture implements AutoCloseable {
        final HttpServer remote; final ExecutorService executor = Executors.newCachedThreadPool(); final Access access = new Access(); final SqlAgentService service;
        final List<JsonNode> requests = new CopyOnWriteArrayList<>(); final List<String> keys = new CopyOnWriteArrayList<>();
        final Map<String, ObjectNode> tasks = new ConcurrentHashMap<>(); final List<String> getIds = new CopyOnWriteArrayList<>();
        final AtomicInteger creates = new AtomicInteger(), cancels = new AtomicInteger(); final String remoteUrl;
        volatile ObjectNode task; volatile boolean failCreateOnce, oversize; volatile int responseCode = 200; volatile long delayMillis;
        volatile String authorization, resourceHeader, rejectCreateCode; volatile int rejectCreateStatus;
        Fixture() throws Exception { this(Duration.ofSeconds(15), 100); }
        Fixture(Duration preparation, int capacity) throws Exception { this(preparation, capacity, Clock.systemUTC()); }
        Fixture(Duration preparation, int capacity, Clock clock) throws Exception {
            remote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); remote.setExecutor(executor);
            remoteUrl = "http://127.0.0.1:" + remote.getAddress().getPort();
            remote.createContext("/v1/agents/sql-interface/tasks", exchange -> {
                try {
                    authorization = exchange.getRequestHeaders().getFirst("Authorization"); resourceHeader = exchange.getRequestHeaders().getFirst("X-Agent-Resource");
                    if (exchange.getRequestURI().getPath().endsWith("/cancel")) { cancels.incrementAndGet(); exchange.sendResponseHeaders(204, -1); return; }
                    if (exchange.getRequestMethod().equals("POST")) {
                        creates.incrementAndGet(); JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes()); requests.add(request); keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                        if (rejectCreateStatus != 0) {
                            byte[] bytes = JSON.createObjectNode().put("code", rejectCreateCode).put("message", "fixture-private-credential").toString().getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(rejectCreateStatus, bytes.length); exchange.getResponseBody().write(bytes); return;
                        }
                        task = ready(request, "task-" + creates.get()); tasks.put(task.path("id").asString(), task);
                    }
                    if (delayMillis > 0) Thread.sleep(delayMillis);
                    boolean create = exchange.getRequestMethod().equals("POST");
                    int status = create && failCreateOnce ? 503 : responseCode; if (create) failCreateOnce = false;
                    ObjectNode responseTask = task;
                    if (!create) {
                        String taskId = exchange.getRequestURI().getPath().substring("/v1/agents/sql-interface/tasks/".length());
                        getIds.add(taskId); responseTask = tasks.get(taskId);
                        if (responseTask == null) { exchange.sendResponseHeaders(404, -1); return; }
                    }
                    if (status == 302) exchange.getResponseHeaders().set("Location", remoteUrl + "/secret-target");
                    byte[] bytes = (oversize ? "x".repeat(200000) : responseTask.toString()).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, bytes.length); exchange.getResponseBody().write(bytes);
                } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            }); remote.start();
            var settings = SqlAgentSettings.from(Map.of("LINGYE_SQL_AGENT_MODE", "local-single-user", "LINGYE_AGENT_URL", remoteUrl, "LINGYE_AGENT_CREDENTIAL", "fixture-private-credential", "LINGYE_AGENT_TENANT", "local", "LINGYE_SQL_AGENT_ORIGINS", ORIGIN));
            service = new SqlAgentService(settings, access, clock, preparation, capacity);
        }
        LocalRequest request(String csrf) { return new LocalRequest("127.0.0.1", "localhost:18081", ORIGIN, csrf); }
        LocalRequest auth() { return request(service.status(request(null)).path("csrfToken").asString()); }
        JsonNode create(ObjectNode body) { return service.create(auth(), "app", "endpoint", body); }
        void proposal(ObjectNode p) { ((ObjectNode) task.path("result")).set("proposal", p); }
        public void close() { service.close(); remote.stop(0); executor.shutdownNow(); }
    }
    static ObjectNode ready(JsonNode request, String id) {
        ObjectNode task = JSON.createObjectNode().put("id", id).put("status", "ready").put("agentId", "sql-interface").put("contractVersion", "sql.generate.v1").put("artifactType", "sql-interface-proposal");
        for (String name : List.of("actorId", "tenantId", "resourceRef", "contextDigest", "sourceRevision")) task.set(name, request.path(name));
        task.putObject("validation").put("staticChecksPassed", true).put("runtimeVerified", false);
        task.set("result", JSON.readTree("""
          {"status":"proposed","questions":[],"requirements":{"businessLogic":"Find orders","relations":[],"inputs":[],"outputs":[]},"assumptions":[],"proposal":{"sql":"select id from public.orders where id=:id", "parameters":[{"name":"id","valueType":"integer","required":true,"nullable":false,"requestPath":"data.id","itemType":null,"defaultValue":null}],"requestExample":{"json":"{}"},"responseContract":{"shape":"rows","fields":[{"name":"id","valueType":"integer"}],"envelope":null},"outputFields":["id"],"usedTables":[{"schema":"public","name":"orders"}],"changeSummary":[]}}
          """));
        ((ObjectNode) task.path("result").path("proposal").path("requestExample")).put("json", "{\"data\":{\"id\":1}}");
        return task;
    }
}
