package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.store.PostgresCatalogRepository;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class SourceExecutionIsolationTest {
    @TempDir Path dir;
    private static final long LOCK = 29108473;
    private final ObjectMapper json = new ObjectMapper();

    @Test void admissionRejectionsDoNotWaitForTheDurableBusinessJournal() throws Exception {
        try (var fixture = new Fixture(); var blocker = fixture.pg.connection()) {
            blocker.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var held = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            try {
                for (int i = 0; i < 4; i++) held.add(fixture.call("/isolation/a", "{}"));
                fixture.awaitBlocked(4);
                assertSourceBusy(fixture.prompt(fixture.call("/isolation/a", "{}")));
                assertEquals(0, ((Number) fixture.platform.listCallLogs("", "", "", "50", "0").get("total")).intValue(),
                        "A pre-transaction admission refusal must not serialize, lock or force a business journal record; the HTTP 429 remains visible to the caller");
                assertEquals(200, fixture.prompt(fixture.call("/isolation/b", "{}")).statusCode());
            } finally {
                blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                for (var request : held) assertEquals(200, request.get(5, TimeUnit.SECONDS).statusCode());
            }
        }
    }

    @Test void slowSourceHasBoundedWaitersWhileAnotherSourceAndTestsRemainAvailable() throws Exception {
        try (var fixture = new Fixture(); var blocker = fixture.pg.connection()) {
            blocker.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var held = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            try {
                for (int i = 0; i < 4; i++) held.add(fixture.call("/isolation/a", "{}"));
                fixture.awaitBlocked(4);
                var queued = List.of(fixture.call("/isolation/a", "{}"), fixture.call("/isolation/a", "{}"), fixture.call("/isolation/a", "{}"));
                for (var request : queued) assertSourceBusy(fixture.prompt(request));
                assertEquals(4, fixture.blocked(), "Rejected and expired source waiters must never execute SQL");
                assertEquals(200, fixture.prompt(fixture.call("/isolation/b", "{}")).statusCode());
                var fastTest = fixture.call(fixture.testPath, "{\"sql\":\"SELECT 7 AS n\",\"draft\":true}");
                assertEquals("passed", json.readTree(fixture.prompt(fastTest).body()).path("outcome").asString());
                assertEquals(200, fixture.prompt(fixture.get("/api/apps")).statusCode());
            } finally {
                blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                for (var request : held) assertEquals(200, request.get(5, TimeUnit.SECONDS).statusCode());
            }
            assertEquals(200, fixture.prompt(fixture.call("/isolation/a", "{}")).statusCode(), "Source capacity must recover after leases close");
        }
    }

    @Test void testExecutionsCannotConsumeThePublishedReservation() throws Exception {
        try (var fixture = new Fixture(); var blocker = fixture.pg.connection()) {
            blocker.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var tests = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            var calls = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            try {
                tests.add(fixture.call(fixture.testPath, "{}"));
                tests.add(fixture.call(fixture.testPath, "{}"));
                fixture.awaitBlocked(2);
                var rejected = fixture.prompt(fixture.call(fixture.testPath, "{}"));
                assertSourceBusy(rejected);
                for (int i = 0; i < 4; i++) calls.add(fixture.call("/isolation/a", "{}"));
                fixture.awaitBlocked(6);
                assertEquals(200, fixture.prompt(fixture.call("/isolation/b", "{}")).statusCode());
            } finally {
                blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                for (var request : tests) assertEquals("passed", json.readTree(request.get(5, TimeUnit.SECONDS).body()).path("outcome").asString());
                for (var request : calls) assertEquals(200, request.get(5, TimeUnit.SECONDS).statusCode());
            }
        }
    }

    @Test void lockWaitInOneDatabaseDoesNotBlockASecondDatabase() throws Exception {
        try (var fixture = new Fixture(true); var blocker = java.sql.DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + fixture.pg.port + "/slow_database", "lingye", "fixture-password")) {
            blocker.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var held = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            try {
                for (int i = 0; i < 4; i++) held.add(fixture.call("/isolation/a", "{}"));
                fixture.awaitBlocked(4);
                assertSourceBusy(fixture.prompt(fixture.call("/isolation/a", "{}")));
                assertEquals(200, fixture.prompt(fixture.call("/isolation/b", "{}")).statusCode());
            } finally {
                blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                for (var request : held) assertEquals(200, request.get(5, TimeUnit.SECONDS).statusCode());
            }
        }
    }

    @Test void databaseStatementTimeoutReturnsTheTestPermitForBothFollowingTests() throws Exception {
        try (var fixture = new Fixture(); var blocker = fixture.pg.connection()) {
            blocker.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var following = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            try {
                var timed = fixture.call(fixture.testPath, "{\"timeoutSec\":1,\"draft\":true}");
                fixture.awaitBlocked(1);
                var response = timed.get(4, TimeUnit.SECONDS);
                assertEquals(200, response.statusCode());
                assertEquals("timeout", json.readTree(response.body()).path("limitExceeded").asString(), response.body());
                following.add(fixture.call(fixture.testPath, "{}"));
                following.add(fixture.call(fixture.testPath, "{}"));
                fixture.awaitBlocked(2);
            } finally {
                blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                for (var request : following) assertEquals("passed", json.readTree(request.get(5, TimeUnit.SECONDS).body()).path("outcome").asString());
            }
        }
    }

    private void assertSourceBusy(HttpResponse<String> response) {
        assertEquals(429, response.statusCode(), response.body());
        assertEquals("SOURCE_BUSY", json.readTree(response.body()).path("code").asString(), response.body());
    }

    private final class Fixture implements AutoCloseable {
        final IsolatedPostgres pg;
        final Platform platform;
        final TestServer server;
        final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        final int port;
        final String testPath;

        Fixture() throws Exception { this(false); }

        Fixture(boolean separateDatabases) throws Exception {
            pg = new IsolatedPostgres(dir);
            if (separateDatabases) try (var connection = pg.connection(); var statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE slow_database");
                statement.execute("CREATE DATABASE fast_database");
            }
            platform = new Platform(dir.resolve("catalog"), new PgConnectionTester(), new VersionRegistry(dir.resolve("versions.json")), null,
                    new PostgresCatalogRepository("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password"));
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "source-isolation", "code", "source-isolation"))).get("id");
            String first = source("source-a", separateDatabases ? "slow_database" : "postgres");
            String second = source("source-b", separateDatabases ? "fast_database" : "postgres");
            String endpoint = publish(app, first, "/isolation/a", "SELECT 1 AS n FROM pg_advisory_xact_lock(" + LOCK + ")");
            publish(app, second, "/isolation/b", "SELECT 2 AS n");
            testPath = "/api/apps/" + app + "/endpoints/" + endpoint + "/test";
            server = new TestServer(platform, new RequestAdmission.Limits(8, 4, 16, 4, Duration.ofSeconds(2)));
            port = server.start(0);
        }

        private String source(String name, String database) {
            var source = json.valueToTree(Map.of("name", name, "host", "127.0.0.1", "port", pg.port, "database", database, "schema", "public", "username", "lingye", "password", "fixture-password", "options", "ApplicationName=" + name));
            assertEquals(true, platform.testConnection(source).get("ok"));
            return (String) platform.createSource(source).get("id");
        }

        private String publish(String app, String source, String path, String sql) {
            String endpoint = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", path.replace('/', '-'), "path", path, "pathMode", "custom", "method", "POST", "datasourceId", source, "sql", sql, "timeoutSec", 10))).get("id");
            assertEquals("passed", platform.testEndpoint(app, endpoint, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, endpoint).get("ok"));
            return endpoint;
        }

        CompletableFuture<HttpResponse<String>> call(String path, String body) {
            return http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        CompletableFuture<HttpResponse<String>> get(String path) {
            return http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> prompt(CompletableFuture<HttpResponse<String>> request) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!request.isDone() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(request.isDone(), "A saturated source must reject within its short admission wait, independently of the SQL timeout");
            return request.get();
        }

        int blocked() throws Exception {
            try (var connection = pg.connection(); var rows = connection.createStatement().executeQuery("SELECT count(*) FROM pg_stat_activity WHERE wait_event='advisory' AND application_name IN ('source-a','source-b')")) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }

        void awaitBlocked(int expected) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (blocked() < expected && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(expected, blocked());
        }

        public void close() throws Exception {
            try { server.stop(); } finally { try { http.close(); } finally { pg.close(); } }
        }
    }
}
