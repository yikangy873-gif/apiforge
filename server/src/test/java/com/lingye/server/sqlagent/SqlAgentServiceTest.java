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

    @Test void continuationKeepsOriginalDigestAndRejectsCrossEndpointTaskAccess() throws Exception {
        try (Fixture f = new Fixture()) {
            ObjectNode first = draft();
            String id = f.create(first).path("id").asString();
            assertStatus(404, () -> f.service.get(f.auth(), "app", "other", id));
            assertStatus(404, () -> f.service.cancel(f.auth(), "app", "other", id));
            assertStatus(404, () -> f.service.validate(f.auth(), "app", "other", id, validationBody(first)));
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
        final AtomicInteger analyses = new AtomicInteger(); final List<Boolean> refreshes = new CopyOnWriteArrayList<>();
        public JsonNode endpoint(String app, String endpoint) { return JSON.createObjectNode().put("id", endpoint).put("appId", app).put("rowVersion", rowVersion).put("revisionId", savedRevision).put("datasourceId", "source"); }
        public SqlAgentService.Source source(String id) { return new SqlAgentService.Source(sourceRevision, "public"); }
        public MetadataService.TableStructure table(String id, String schema, String name, boolean refresh) {
            refreshes.add(refresh);
            if (fail) throw RuleException.coded(503, "fixture unavailable");
            try { if (delayMillis > 0) Thread.sleep(delayMillis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw RuleException.coded(503, "interrupted"); }
            return new MetadataService.TableStructure(schema, name, comment, List.of(new MetadataService.ColumnInfo("id", columnType, false, null, "", true, true)), List.of(), fetchedAt);
        }
        public SqlAnalysis.Analysis analyze(JsonNode body) { analyses.incrementAndGet(); onAnalyze.run(); return SqlAnalysis.analyze(body.path("sql").asString(), body.path("method").asString()); }
    }

    static final class Fixture implements AutoCloseable {
        final HttpServer remote; final ExecutorService executor = Executors.newCachedThreadPool(); final Access access = new Access(); final SqlAgentService service;
        final List<JsonNode> requests = new CopyOnWriteArrayList<>(); final List<String> keys = new CopyOnWriteArrayList<>();
        final AtomicInteger creates = new AtomicInteger(), cancels = new AtomicInteger(); final String remoteUrl;
        volatile ObjectNode task; volatile boolean failCreateOnce, oversize; volatile int responseCode = 200; volatile long delayMillis;
        volatile String authorization, resourceHeader;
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
                        task = ready(request, "task-" + creates.get());
                    }
                    if (delayMillis > 0) Thread.sleep(delayMillis);
                    int status = failCreateOnce ? 503 : responseCode; failCreateOnce = false;
                    if (status == 302) exchange.getResponseHeaders().set("Location", remoteUrl + "/secret-target");
                    byte[] bytes = (oversize ? "x".repeat(200000) : task.toString()).getBytes(StandardCharsets.UTF_8);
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
          {"status":"proposed","questions":[],"assumptions":[],"proposal":{"sql":"select id from public.orders where id=:id", "parameters":[{"name":"id","valueType":"integer","required":true,"nullable":false,"requestPath":"data.id","itemType":null,"defaultValue":null}],"requestExample":{"json":"{}"},"responseContract":{"shape":"rows","fields":[{"name":"id","valueType":"integer"}],"envelope":null},"outputFields":["id"],"usedTables":[{"schema":"public","name":"orders"}],"changeSummary":[]}}
          """));
        ((ObjectNode) task.path("result").path("proposal").path("requestExample")).put("json", "{\"data\":{\"id\":1}}");
        return task;
    }
}
