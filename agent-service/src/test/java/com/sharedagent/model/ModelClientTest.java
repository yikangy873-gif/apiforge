package com.sharedagent.model;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ModelClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private HttpServer server;
    private java.util.concurrent.ExecutorService serverExecutor;
    private String origin;
    private ModelClient client;
    private final AtomicReference<JsonNode> request = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile String reply;
    private volatile int status;
    private volatile long headerDelayMs;
    private volatile long bodyDelayMs;
    private volatile boolean closeWithoutResponse;
    private final CountDownLatch started = new CountDownLatch(1);

    @BeforeEach void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/", this::handle);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new ModelClient(Set.of(origin));
        reply = chat("{\"ok\":true}", "stop");
        status = 200;
    }

    @AfterEach void stopServer() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            calls.incrementAndGet();
            path.set(exchange.getRequestURI().getPath());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            request.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
            started.countDown();
            if (closeWithoutResponse) return;
            if (headerDelayMs > 0) Thread.sleep(headerDelayMs);
            if (status == 302) exchange.getResponseHeaders().set("Location", origin + "/redirected");
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, 0); // chunked to exercise bounded streaming
            if (bodyDelayMs > 0) Thread.sleep(bodyDelayMs);
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private ModelEndpoint endpoint(String protocol, String mode, String effort) {
        return new ModelEndpoint(protocol, origin + "/v1/", "local-test", "bearer", "secret-test-key",
                mode, 5, 512, effort);
    }

    private JsonNode schema() {
        return JSON.readTree("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");
    }

    private JsonNode generate(String protocol, String mode, String effort) throws InterruptedException {
        return client.generate(endpoint(protocol, mode, effort), "system prompt", "user prompt", schema(), Instant.now().plusSeconds(10));
    }

    private static String chat(String content, String finish) {
        return JSON.writeValueAsString(JSON.createObjectNode().set("choices", JSON.createArrayNode().add(
                JSON.createObjectNode().put("finish_reason", finish).set("message", JSON.createObjectNode()
                        .put("role", "assistant").put("content", content)))));
    }

    private static String responses(String content, String state) {
        return JSON.writeValueAsString(JSON.createObjectNode().put("status", state).set("output", JSON.createArrayNode().add(
                JSON.createObjectNode().put("type", "message").put("role", "assistant").put("status", "completed")
                        .set("content", JSON.createArrayNode().add(JSON.createObjectNode().put("type", "output_text").put("text", content))))));
    }

    @Test void chatSendsSchemaAuthAndCompleteBasePath() throws Exception {
        assertTrue(generate("chat_completions", "json_schema", "high").path("ok").asBoolean());
        JsonNode body = request.get();
        assertEquals("/v1/chat/completions", path.get());
        assertEquals("Bearer secret-test-key", authorization.get());
        assertEquals("local-test", body.path("model").asText());
        assertEquals("system prompt", body.path("messages").get(0).path("content").asText());
        assertEquals("user prompt", body.path("messages").get(1).path("content").asText());
        assertEquals(512, body.path("max_completion_tokens").asInt());
        assertEquals("high", body.path("reasoning_effort").asText());
        assertEquals("json_schema", body.path("response_format").path("type").asText());
        assertEquals(schema(), body.path("response_format").path("json_schema").path("schema"));
        assertTrue(body.path("response_format").path("json_schema").path("strict").asBoolean());
    }

    @Test void preservesExactDecimalDefaultsFromModelOutput() throws Exception {
        reply=chat("{\"defaultValue\":12345678901234567890.1234567890123456789}","stop");
        var result=generate("chat_completions","text","");
        assertEquals(new java.math.BigDecimal("12345678901234567890.1234567890123456789"),result.path("defaultValue").decimalValue());
    }

    @Test void responsesSendsCorrectSchemaAndEffortShape() throws Exception {
        reply = responses("{\"ok\":true}", "completed");
        assertTrue(generate("responses", "json_schema", "low").path("ok").asBoolean());
        JsonNode body = request.get();
        assertEquals("/v1/responses", path.get());
        assertEquals("system prompt", body.path("instructions").asText());
        assertEquals("user prompt", body.path("input").asText());
        assertEquals(512, body.path("max_output_tokens").asInt());
        assertEquals("low", body.path("reasoning").path("effort").asText());
        assertEquals("json_schema", body.path("text").path("format").path("type").asText());
        assertEquals(schema(), body.path("text").path("format").path("schema"));
        assertTrue(body.path("text").path("format").path("strict").asBoolean());
        assertFalse(body.has("response_format"));
        assertFalse(body.has("reasoning_effort"));
    }

    @ParameterizedTest @ValueSource(strings = {"json_object", "text"})
    void chatUsesSelectedOutputModeWithoutOptionalReasoning(String mode) throws Exception {
        generate("chat_completions", mode, "");
        assertEquals(mode, request.get().path("response_format").path("type").asText());
        assertFalse(request.get().has("reasoning_effort"));
        assertFalse(request.get().path("response_format").has("json_schema"));
    }

    @ParameterizedTest @ValueSource(strings = {"json_object", "text"})
    void responsesUsesSelectedOutputModeWithoutOptionalReasoning(String mode) throws Exception {
        reply = responses("{\"ok\":true}", "completed");
        generate("responses", mode, "");
        assertEquals(mode, request.get().path("text").path("format").path("type").asText());
        assertFalse(request.get().has("reasoning"));
        assertFalse(request.get().path("text").path("format").has("schema"));
    }

    @Test void explicitUnauthenticatedEndpointDoesNotTransmitStoredKey() throws Exception {
        ModelEndpoint endpoint = new ModelEndpoint("chat_completions", origin, "local-test", "none", "must-not-send", "text", 5, 512, null);
        client.generate(endpoint, "system", "user", null, Instant.now().plusSeconds(5));
        assertEquals("/chat/completions", path.get());
        assertNull(authorization.get());
        assertFalse(request.get().toString().contains("must-not-send"));
    }

    @ParameterizedTest @ValueSource(ints = {302, 401, 429, 500})
    void providerErrorsAreSanitizedAndNeverRetriedOrRedirected(int code) {
        status = code;
        reply = "private provider body secret-test-key";
        ModelException failure = assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
        assertFalse(failure.toString().contains("secret-test-key"));
        assertFalse(failure.toString().contains("private provider"));
        assertNull(failure.getCause());
        assertEquals(1, calls.get());
    }

    @ParameterizedTest @ValueSource(strings = {"length", "content_filter", "tool_calls", "unknown"})
    void chatRejectsIncompleteOrNonTextCompletions(String finish) {
        reply = chat("{\"ok\":true}", finish);
        assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
    }

    @Test void chatRejectsRefusalEvenWhenContentLooksValid() {
        reply = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{}\",\"refusal\":\"private refusal text\"}}]}";
        ModelException failure = assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
        assertFalse(failure.toString().contains("private refusal"));
    }

    @ParameterizedTest @ValueSource(strings = {"incomplete", "failed", "in_progress", "cancelled"})
    void responsesRejectsAnyNonCompletedStatus(String state) {
        reply = responses("{\"ok\":true}", state);
        assertThrows(ModelException.class, () -> generate("responses", "text", ""));
    }

    @Test void responsesRejectsRefusal() {
        reply = "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"private refusal text\"}]}]}";
        assertThrows(ModelException.class, () -> generate("responses", "text", ""));
    }

    @ParameterizedTest @ValueSource(strings = {"[]", "null", "42", "{} {}", "{\"x\":1,\"x\":2}", "private malformed text"})
    void requiresExactlyOneValidJsonObject(String content) {
        reply = chat(content, "stop");
        ModelException failure = assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
        assertFalse(failure.toString().contains("private malformed"));
        assertNull(failure.getCause());
    }

    @Test void acceptsOnlyACompleteStandaloneJsonFence() throws Exception {
        reply=chat("```json\n{\"ok\":true}\n```", "stop");
        assertTrue(generate("chat_completions","text","").path("ok").asBoolean());
        for(String content:List.of("explanation\n```json\n{}\n```", "```json\n{} {}\n```", "```json\n{\"x\":1,\"x\":2}\n```", "```json\n{}\n```\nextra")) {
            reply=chat(content,"stop");
            assertThrows(ModelException.class,()->generate("chat_completions","text",""));
        }
    }

    @Test void classifiesTrailingContentAndDuplicateKeysWithoutLeakingNames() {
        reply=chat("{\"private\":1,\"private\":2}","stop");
        assertTrue(assertThrows(ModelException.class,()->generate("chat_completions","text","")).getMessage().contains("DUPLICATE_KEY"));
        reply=chat("{} {}","stop");
        assertTrue(assertThrows(ModelException.class,()->generate("chat_completions","text","")).getMessage().contains("TRAILING_CONTENT"));
    }

    @Test void malformedOutputReportsSafeLocationWithoutContent() {
        reply = chat("{\n\"private-key\": \"private-value\",\n}", "stop");
        ModelException failure = assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
        assertTrue(failure.getMessage().contains("JSON_SYNTAX"));
        assertTrue(failure.getMessage().contains("line=3"));
        assertFalse(failure.toString().contains("private"));
        assertNull(failure.getCause());
    }

    @ParameterizedTest @ValueSource(strings = {"{", "[]", "{}", "{\"choices\":[]}", "{\"choices\":[{\"message\":{\"content\":\"{}\"}}]}"})
    void rejectsMalformedProtocolEnvelope(String envelope) {
        reply = envelope;
        assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
    }

    @Test void acceptsResponsesReasoningAndTextParts() throws Exception {
        reply = "{\"status\":\"completed\",\"output\":[{\"type\":\"reasoning\",\"summary\":[]},{\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"{\\\"ok\\\":\"},{\"type\":\"output_text\",\"text\":\"true}\"}]}]}";
        assertTrue(generate("responses", "text", "").path("ok").asBoolean());
    }

    @Test void rejectsOutputOver64KiBInUtf8Bytes() {
        reply = chat("{\"text\":\"" + "界".repeat(22_000) + "\"}", "stop");
        assertEquals("MODEL_OUTPUT_TOO_LARGE", assertThrows(ModelException.class,
                () -> generate("chat_completions", "text", "")).code());
    }

    @Test void rejectsTransportOver128KiBBeforeJsonParsing() {
        reply = " ".repeat(128 * 1024 + 1);
        assertEquals("MODEL_RESPONSE_TOO_LARGE", assertThrows(ModelException.class,
                () -> generate("chat_completions", "text", "")).code());
    }

    @Test void acceptsOutputAt64KiBBoundary() throws Exception {
        reply = chat("{\"text\":\"" + "x".repeat(64 * 1024 - 11) + "\"}", "stop");
        assertEquals(64 * 1024 - 11, generate("chat_completions", "text", "").path("text").asText().length());
    }

    @Test void totalDeadlineBoundsSlowHeaders() {
        headerDelayMs = 2_000;
        Instant before = Instant.now();
        assertEquals("MODEL_TIMEOUT", assertThrows(ModelException.class, () -> client.generate(
                endpoint("chat_completions", "text", ""), "s", "u", null, Instant.now().plusMillis(250))).code());
        assertTrue(Duration.between(before, Instant.now()).toMillis() < 1_500);
    }

    @Test void totalDeadlineAlsoBoundsBodyThatStallsAfterHeaders() {
        bodyDelayMs = 2_000;
        Instant before = Instant.now();
        assertEquals("MODEL_TIMEOUT", assertThrows(ModelException.class, () -> client.generate(
                endpoint("chat_completions", "text", ""), "s", "u", null, Instant.now().plusMillis(250))).code());
        assertTrue(Duration.between(before, Instant.now()).toMillis() < 1_500);
    }

    @Test void expiredDeadlineDoesNotSendRequest() {
        assertEquals("MODEL_TIMEOUT", assertThrows(ModelException.class, () -> client.generate(
                endpoint("chat_completions", "text", ""), "s", "u", null, Instant.now().minusSeconds(1))).code());
        assertEquals(0, calls.get());
    }

    @Test void interruptionCancelsPendingHttpCall() throws Exception {
        bodyDelayMs = 4_000;
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try { generate("chat_completions", "text", ""); }
            catch (Throwable error) { outcome.set(error); }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        worker.interrupt();
        worker.join(1_000);
        assertFalse(worker.isAlive());
        assertInstanceOf(InterruptedException.class, outcome.get());
        assertEquals(1, calls.get());
    }

    @ParameterizedTest @ValueSource(strings = {"http://unlisted.invalid/v1", "file:///tmp/model", "http://user:password@127.0.0.1/v1", "https://allowed.test/v1?secret=key", "https://allowed.test/v1#fragment"})
    void rejectsUnsafeOrUnlistedTarget(String baseUrl) {
        ModelEndpoint endpoint = new ModelEndpoint("chat_completions", baseUrl, "m", "none", null, "text", 5, 512, "");
        ModelException failure = assertThrows(ModelException.class, () -> client.validateEndpoint(endpoint));
        assertFalse(failure.toString().contains("password"));
        assertFalse(failure.toString().contains("secret=key"));
    }

    @Test void emptyAllowlistDeniesAllTargets() {
        assertThrows(ModelException.class, () -> new ModelClient(Set.of()).validateEndpoint(endpoint("chat_completions", "text", "")));
    }

    @Test void whitelistRequiresExactSchemeHostAndPort() {
        ModelClient onlyHttps = new ModelClient(Set.of("https://127.0.0.1:" + server.getAddress().getPort()));
        assertThrows(ModelException.class, () -> onlyHttps.validateEndpoint(endpoint("chat_completions", "text", "")));
        ModelClient wrongPort = new ModelClient(Set.of("http://127.0.0.1:1"));
        assertThrows(ModelException.class, () -> wrongPort.validateEndpoint(endpoint("chat_completions", "text", "")));
    }

    @Test void rejectsAllowlistEntriesContainingPathCredentialsOrWildcard() {
        for (String value : Set.of("http://localhost/private", "http://user:secret@localhost", "*", "https://*.example.com"))
            assertThrows(ModelException.class, () -> new ModelClient(Set.of(value)));
    }

    @Test void explicitlyAuthorizedPrivateAndDefaultPortOriginsAreValid() {
        ModelClient internal = new ModelClient(Set.of("http://10.1.2.3:8080", "https://model.internal:443"));
        assertDoesNotThrow(() -> internal.validateEndpoint(new ModelEndpoint("responses", "http://10.1.2.3:8080/v1", "m", "none", null, "text", 45, 16384, "high")));
        assertDoesNotThrow(() -> internal.validateEndpoint(new ModelEndpoint("responses", "https://model.internal/v1", "m", "none", null, "text", 5, 256, "")));
    }

    @Test void validatesProtocolOutputAuthAndLimits() {
        ModelEndpoint valid = endpoint("chat_completions", "text", "");
        assertAll(
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint("other", valid.baseUrl(), "m", "none", null, "text", 5, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "other", null, "text", 5, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "bearer", "", "text", 5, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "bearer", "key\r\nHeader: value", "text", 5, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "none", null, "unknown", 5, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "", "none", null, "text", 5, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "none", null, "text", 46, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "none", null, "text", 4, 512, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "none", null, "text", 5, 255, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "none", null, "text", 5, 16385, ""))),
            () -> assertThrows(ModelException.class, () -> client.validateEndpoint(new ModelEndpoint(valid.protocol(), valid.baseUrl(), "m", "none", null, "text", 5, 512, "ultra")))
        );
    }

    @Test void schemaModeRequiresAnObjectSchemaBeforeRequest() {
        assertThrows(ModelException.class, () -> client.generate(endpoint("chat_completions", "json_schema", ""), "s", "u", null, Instant.now().plusSeconds(5)));
        assertEquals(0, calls.get());
    }

    @Test void endpointStringRepresentationDoesNotLeakCredential() {
        assertFalse(endpoint("chat_completions", "text", "").toString().contains("secret-test-key"));
    }

    @Test void chatRejectsNonAssistantRole() {
        reply = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"user\",\"content\":\"{}\"}}]}";
        assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
    }

    @Test void responsesRejectsIncompleteReasoningDespiteCompletedEnvelope() {
        reply = "{\"status\":\"completed\",\"output\":[{\"type\":\"reasoning\",\"status\":\"incomplete\",\"summary\":[]},{\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"{}\"}]}]}";
        assertThrows(ModelException.class, () -> generate("responses", "text", ""));
    }

    @Test void responsesRejectsIncompleteMessageDespiteCompletedEnvelope() {
        reply = responses("{}", "completed").replace("\"role\":\"assistant\",\"status\":\"completed\"", "\"role\":\"assistant\",\"status\":\"incomplete\"");
        assertThrows(ModelException.class, () -> generate("responses", "text", ""));
    }

    @Test void responsesRejectsUnexpectedToolOutput() {
        reply = "{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"name\":\"unexpected\",\"arguments\":\"{}\"}]}";
        assertThrows(ModelException.class, () -> generate("responses", "text", ""));
    }

    @Test void successfulHttpStatusDoesNotHideProviderErrorOrExposeItsMessage() {
        reply = "{\"error\":{\"message\":\"secret-test-key private provider failure\"},\"choices\":[]}";
        ModelException failure = assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
        assertEquals("MODEL_UPSTREAM_ERROR", failure.code());
        assertFalse(failure.toString().contains("secret-test-key"));
        assertFalse(failure.toString().contains("private provider"));
        assertNull(failure.getCause());
    }

    @Test void strictParsingAlsoAppliesToProtocolEnvelope() {
        reply = chat("{}", "stop") + " {}";
        assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
    }

    @Test void endpointTimeoutCapsALongerTaskDeadline() {
        bodyDelayMs = 7_000;
        Instant before = Instant.now();
        ModelException failure = assertThrows(ModelException.class, () -> client.generate(
                endpoint("chat_completions", "text", ""), "s", "u", null, Instant.now().plusSeconds(30)));
        assertEquals("MODEL_TIMEOUT", failure.code());
        assertTrue(Duration.between(before, Instant.now()).toMillis() < 6_500);
    }

    @Test void alreadyInterruptedThreadDoesNotStartHttpCall() throws Exception {
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().start(() -> {
            Thread.currentThread().interrupt();
            try { generate("chat_completions", "text", ""); }
            catch (Throwable failure) { outcome.set(failure); }
        });
        worker.join(1_000);
        assertFalse(worker.isAlive());
        assertInstanceOf(InterruptedException.class, outcome.get());
        assertEquals(0, calls.get());
    }

    @Test void disconnectedProviderIsNotRetried() {
        closeWithoutResponse = true;
        ModelException failure = assertThrows(ModelException.class, () -> generate("chat_completions", "text", ""));
        assertEquals("MODEL_TRANSPORT_ERROR", failure.code());
        assertEquals(1, calls.get());
        assertNull(failure.getCause());
    }

}
