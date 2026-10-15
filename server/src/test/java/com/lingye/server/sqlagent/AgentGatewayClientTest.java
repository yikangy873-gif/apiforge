package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentGatewayClientTest {
    @Test void thirdConcurrentHttpRequestFailsFastWithoutQueuing() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var handlers = Executors.newCachedThreadPool(); var callers = Executors.newFixedThreadPool(2)) {
            server.setExecutor(handlers);
            server.createContext("/v1/agents/sql-interface/tasks", exchange -> {
                entered.countDown();
                try { release.await(2, TimeUnit.SECONDS); byte[] bytes = "{}".getBytes(); exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            }); server.start();
            try (var client = new AgentGatewayClient(settings(server))) {
                Future<?> first = callers.submit(() -> client.get("one", "resource"));
                Future<?> second = callers.submit(() -> client.get("two", "resource"));
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                assertEquals(429, assertThrows(RuleException.class, () -> client.get("three", "resource")).status);
                release.countDown(); first.get(1, TimeUnit.SECONDS); second.get(1, TimeUnit.SECONDS);
            }
        } finally { release.countDown(); server.stop(0); }
    }

    @Test void responseBodyStallIsIncludedInTotalDeadlineAndCancelsSocket() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var handlers = Executors.newCachedThreadPool()) {
            server.setExecutor(handlers);
            server.createContext("/v1/agents/sql-interface/tasks", exchange -> {
                try {
                    exchange.sendResponseHeaders(200, 0); exchange.getResponseBody().write('{'); exchange.getResponseBody().flush();
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            }); server.start();
            try (var client = new AgentGatewayClient(settings(server))) {
                long started = System.nanoTime();
                assertEquals(503, assertThrows(RuleException.class, () -> client.get("slow", "resource")).status);
                assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(3400)) < 0);
            } finally { release.countDown(); }
        } finally { release.countDown(); server.stop(0); }
    }

    @Test void onlyExplicitPreAdmissionHistoryRejectionExposesSafe413Code() throws Exception {
        AtomicInteger status = new AtomicInteger(413);
        AtomicReference<String> response = new AtomicReference<>("{\"code\":\"CLARIFICATION_HISTORY_LIMIT\",\"message\":\"fixture-private-credential at http://private.invalid\"}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/agents/sql-interface/tasks", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = response.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status.get(), bytes.length); exchange.getResponseBody().write(bytes);
            } finally { exchange.close(); }
        });
        server.start();
        try (var client = new AgentGatewayClient(settings(server))) {
            var body = AgentJson.object().put("resourceRef", "resource");
            RuleException rejected = assertThrows(RuleException.class, () -> client.create("clarification-123", body));
            assertEquals(413, rejected.status);
            assertEquals("CLARIFICATION_HISTORY_LIMIT", rejected.code);
            assertTrue(rejected.getMessage().contains("缩短"));
            assertFalse(rejected.getMessage().contains("fixture-private-credential"));
            assertFalse(rejected.getMessage().contains("private.invalid"));
            assertTrue(rejected.details.isEmpty());

            RuleException readRejection = assertThrows(RuleException.class, () -> client.get("prior-task", "resource"));
            assertEquals(503, readRejection.status, "a parent GET response cannot prove that a create was rejected");
            status.set(503);
            RuleException unknown = assertThrows(RuleException.class, () -> client.create("clarification-123", body));
            assertEquals(503, unknown.status);
            assertEquals("SQL_AGENT_UNAVAILABLE", unknown.code, "a code in a 503 body cannot prove non-admission");
            status.set(413);
            for (String untrusted : java.util.List.of("{}", "not json", "{\"code\":\"fixture-private-credential\"}",
                    "{\"code\":\"CLARIFICATION_HISTORY_LIMIT\"} {}", "{\"code\":\"CLARIFICATION_HISTORY_LIMIT\",\"code\":\"other\"}")) {
                response.set(untrusted);
                RuleException ambiguous = assertThrows(RuleException.class, () -> client.create("clarification-123", body));
                assertEquals(503, ambiguous.status, "unrecognized or malformed rejection cannot release an idempotency snapshot");
                assertEquals("SQL_AGENT_UNAVAILABLE", ambiguous.code);
                assertFalse(ambiguous.getMessage().contains("fixture-private-credential"));
            }
        } finally { server.stop(0); }
    }

    private static SqlAgentSettings settings(HttpServer server) {
        return SqlAgentSettings.from(Map.of("LINGYE_SQL_AGENT_MODE", "local-single-user", "LINGYE_AGENT_URL", "http://127.0.0.1:" + server.getAddress().getPort(), "LINGYE_AGENT_CREDENTIAL", "fixture-credential"));
    }
}
