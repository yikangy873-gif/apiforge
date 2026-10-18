package com.lingye.server.bootstrap.web;

import com.lingye.server.contract.Platform;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.http.ResponseIoGuard;
import com.lingye.server.openapi.PublishedRouteHandlerMapping;
import com.lingye.server.sql.SqlSession;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.HttpRequestHandler;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class PublishedRouteResponseDeadlineTest {
    @Test void customRouteDeadlineStartsAfterSqlAndCoversManualSerialization(@TempDir Path directory) throws Exception {
        var sqlEntered = new CountDownLatch(1);
        var continueSql = new CountDownLatch(1);
        var aborted = new CountDownLatch(1);
        var invoking = new AtomicBoolean();
        var requestOwner = new AtomicReference<Thread>();
        var body = new BlockingBody();
        var bytesWritten = new AtomicInteger();
        var json = new ObjectMapper();
        // An explicitly empty catalog keeps this fixture independent of any local catalog or migration.
        Files.writeString(directory.resolve("contract-catalog.json"), "{\"schemaVersion\":2,\"apps\":[],\"sources\":[],\"endpoints\":[]}");
        try (var platform = new Platform(directory, request -> ConnectionTester.Probe.ok("16", 16, true),
                new VersionRegistry(null), (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int timeoutSeconds) {}
                    public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
                        if (!invoking.get()) return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                        sqlEntered.countDown();
                        try { assertTrue(continueSql.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException error) { throw new AssertionError("The write deadline interrupted SQL", error); }
                        return new QueryResult(List.of("n"), List.of(List.of(body)), -1, true);
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                });
                var guard = new ResponseIoGuard(new ResponseIoGuard.Settings(200, 100, 1000, 1));
                var owners = Executors.newSingleThreadExecutor()) {
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "deadline", "code", "deadline"))).get("id");
            var source = json.valueToTree(Map.of("name", "fixture", "dbType", "postgresql", "host", "fixture", "port", 5432,
                    "database", "postgres", "schema", "public", "username", "fixture", "password", "fixture-secret"));
            assertEquals(true, platform.testConnection(source).get("ok"));
            String sourceId = (String) platform.createSource(source).get("id");
            var endpoint = json.createObjectNode().put("name", "deadline").put("method", "POST")
                    .put("path", "/manual/deadline").put("pathMode", "custom").put("datasourceId", sourceId)
                    .put("sql", "SELECT 1 AS n").put("timeoutSec", 3600).put("responseScript", "");
            endpoint.putArray("params");
            String endpointId = (String) platform.createEndpoint(app, endpoint).get("id");
            assertEquals("passed", platform.testEndpoint(app, endpointId, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, endpointId).get("ok"));
            HttpServletRequest request = request();
            HttpRequestHandler handler = new ExposedMapping(platform).handler(request);
            assertNotNull(handler);
            invoking.set(true);
            var call = owners.submit(() -> {
                requestOwner.set(Thread.currentThread());
                try (var scope = guard.scope(aborted::countDown)) {
                    request.setAttribute(ResponseDeadlineAdvice.SCOPE, scope);
                    try {
                        assertThrows(IOException.class, () -> handler.handleRequest(request,
                                new DeadlineServletResponse(response(bytesWritten), scope)));
                        assertTrue(scope.expired());
                    } finally { request.removeAttribute(ResponseDeadlineAdvice.SCOPE); }
                }
                assertFalse(Thread.currentThread().isInterrupted(), "The completed request must clear its own deadline interrupt");
            });
            try {
                assertTrue(sqlEntered.await(2, TimeUnit.SECONDS));
                assertFalse(aborted.await(650, TimeUnit.MILLISECONDS), "SQL may outlast the HTTP write budget");
                continueSql.countDown();
                assertTrue(body.serializing.await(2, TimeUnit.SECONDS), "The custom handler must reach its manual serializer");
                assertTrue(aborted.await(2, TimeUnit.SECONDS), "Manual JSON serialization must be inside the HTTP write deadline");
                call.get(2, TimeUnit.SECONDS);
                assertTrue(body.interrupted.get(), "The deadline must wake the serializer on its request owner");
                assertEquals(3, body.reads.get(), "Precommit budgeting and call logging precede the manual serialization");
                assertEquals(0, bytesWritten.get(), "An expired serializer must not emit late response bytes");
                owners.submit(() -> {
                    assertSame(requestOwner.get(), Thread.currentThread());
                    assertFalse(Thread.currentThread().isInterrupted());
                    try { assertFalse(new CountDownLatch(1).await(300, TimeUnit.MILLISECONDS)); }
                    catch (InterruptedException late) { fail("A completed request interrupted a reused servlet thread", late); }
                }).get(2, TimeUnit.SECONDS);
            } finally {
                continueSql.countDown();
                body.release.countDown();
                try { call.get(2, TimeUnit.SECONDS); }
                catch (java.util.concurrent.ExecutionException alreadyAsserted) { /* Keep the original boundary assertion on failure. */ }
            }
        }
    }

    /** Let the real platform's budget and call-log capture run, then block only the HTTP serialization. */
    public static final class BlockingBody {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicBoolean interrupted = new AtomicBoolean();
        final CountDownLatch serializing = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        public int getValue() {
            if (reads.incrementAndGet() <= 2) return 1;
            serializing.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS), "The serializer was never released"); }
            catch (InterruptedException deadline) { interrupted.set(true); }
            return 1;
        }
    }

    private static final class ExposedMapping extends PublishedRouteHandlerMapping {
        ExposedMapping(Platform platform) { super(platform); }
        HttpRequestHandler handler(HttpServletRequest request) { return (HttpRequestHandler) super.getHandlerInternal(request); }
    }

    private static HttpServletRequest request() {
        var attributes = new HashMap<String, Object>();
        var input = new ByteArrayInputStream("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var stream = new ServletInputStream() {
            public int read() { return input.read(); }
            public boolean isFinished() { return input.available() == 0; }
            public boolean isReady() { return true; }
            public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
        };
        return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMethod" -> "POST";
                    case "getRequestURI" -> "/manual/deadline";
                    case "getInputStream" -> stream;
                    case "getHeaderNames" -> Collections.emptyEnumeration();
                    case "getQueryString" -> null;
                    case "getRemoteAddr" -> "local";
                    case "getAttribute" -> attributes.get((String) args[0]);
                    case "setAttribute" -> { attributes.put((String) args[0], args[1]); yield null; }
                    case "removeAttribute" -> { attributes.remove((String) args[0]); yield null; }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static HttpServletResponse response(AtomicInteger bytesWritten) {
        var stream = new ServletOutputStream() {
            public void write(int value) { bytesWritten.incrementAndGet(); }
            public boolean isReady() { return true; }
            public void setWriteListener(WriteListener listener) { throw new UnsupportedOperationException(); }
        };
        return (HttpServletResponse) Proxy.newProxyInstance(HttpServletResponse.class.getClassLoader(), new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOutputStream" -> stream;
                    case "setStatus", "setContentType", "setHeader" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
