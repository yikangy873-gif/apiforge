package com.lingye.server.sqlagent;

import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
import com.lingye.server.contract.EndpointRoutePolicy;
import com.lingye.server.RuleException;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

class SqlAgentRouteTest {
    @Test void statusUsesManagementAdmissionAndIsDisabledWithoutExplicitMode(@TempDir Path dir) throws Exception {
        assertTrue(RequestAdmission.management("/api/sql/agent/status"), "SQL Agent status must not enter published SQL invocation");
        assertFalse(RequestAdmission.management("/api/sql-agent/status"), "Previously valid business paths must remain in the published lane");
        assertThrows(RuleException.class, () -> EndpointRoutePolicy.validatePath("custom", "/api/sql/agent/status"));
        try (var server = new ContractServer(Platform.open(dir)); var client = HttpClient.newHttpClient()) {
            int port = server.start(0);
            var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sql/agent/status")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            var body = new ObjectMapper().readTree(response.body());
            assertFalse(body.path("enabled").asBoolean(true));
            assertFalse(body.has("csrfToken"));
            assertFalse(response.body().contains("LINGYE_AGENT_CREDENTIAL"));
            assertTrue(response.headers().firstValue("X-Request-Id").isPresent());
        }
    }

    @Test void legacyCreatesValidatesAndCancelsUsingRealMetadataWithoutBusinessExecution(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir); var remote = new SqlAgentServiceTest.Fixture(); var client = HttpClient.newHttpClient()) {
            try (var connection = pg.connection(); var statement = connection.createStatement()) { statement.execute("create table public.orders(id bigint primary key)"); }
            var platform = new Platform(dir.resolve("catalog"), new PgConnectionTester(), new VersionRegistry(dir.resolve("versions.json")), (source, secrets, timeout) -> {
                throw new AssertionError("SQL Agent must never open a business execution session");
            });
            var json = new ObjectMapper();
            var source = json.valueToTree(Map.of("name", "pg", "dbType", "PostgreSQL", "host", "127.0.0.1", "port", pg.port, "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
            platform.testConnection(source); String sourceId = (String) platform.createSource(source).get("id");
            String app = (String) platform.createApp(json.readTree("{\"name\":\"agent\",\"code\":\"agent\"}")).get("id");
            String endpoint = (String) platform.createEndpoint(app, json.readTree("{\"name\":\"query\",\"path\":\"/query\",\"method\":\"POST\",\"mode\":\"script\",\"params\":[]}")).get("id");
            var settings = SqlAgentSettings.from(Map.of("LINGYE_SQL_AGENT_MODE", "local-single-user", "LINGYE_AGENT_URL", remote.remoteUrl,
                    "LINGYE_AGENT_CREDENTIAL", "fixture-private-credential", "LINGYE_SQL_AGENT_ORIGINS", SqlAgentServiceTest.ORIGIN));
            try (var server = new ContractServer(platform, RequestAdmission.Limits.configured(), settings)) {
                int port = server.start(0); String base = "http://127.0.0.1:" + port;
                var status = client.send(HttpRequest.newBuilder(URI.create(base + "/api/sql/agent/status")).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, status.statusCode()); String csrf = json.readTree(status.body()).path("csrfToken").asString();
                ObjectNode create = SqlAgentServiceTest.draft(); ((ObjectNode)create.path("draft")).put("datasourceId", sourceId);
                create.putObject("examples").put("requestJson", "{\"data\":{\"id\":9007199254740993}}").put("responseJson", "[{\"id\":1}]");
                String path = base + "/api/apps/" + app + "/endpoints/" + endpoint + "/sql-agent/tasks";
                var rejected = client.send(HttpRequest.newBuilder(URI.create(path)).POST(HttpRequest.BodyPublishers.ofString(create.toString())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(403, rejected.statusCode()); assertEquals(0, remote.creates.get());
                var response = client.send(HttpRequest.newBuilder(URI.create(path)).header("X-SQL-Agent-CSRF", csrf).header("Origin", SqlAgentServiceTest.ORIGIN)
                        .header("X-Forwarded-For", "192.0.2.10").POST(HttpRequest.BodyPublishers.ofString(create.toString())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, response.statusCode(), response.body()); String task = json.readTree(response.body()).path("id").asString();
                assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
                ObjectNode refine = SqlAgentServiceTest.refinement(create, task);
                var refinement = client.send(HttpRequest.newBuilder(URI.create(path)).header("X-SQL-Agent-CSRF", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(refine.toString())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, refinement.statusCode(), refinement.body()); task = json.readTree(refinement.body()).path("id").asString();
                assertEquals(create.path("examples"), remote.requests.getLast().path("context").path("examples"));
                assertTrue(remote.requests.getLast().path("context").has("previousProposal"));
                var validation = client.send(HttpRequest.newBuilder(URI.create(path + "/" + task + "/validate")).header("X-SQL-Agent-CSRF", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(SqlAgentServiceTest.validationBody(create).toString())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, validation.statusCode(), validation.body()); assertTrue(json.readTree(validation.body()).path("canApply").asBoolean());
                assertEquals("", platform.getEndpoint(app, endpoint).get("sql"), "validation does not save or apply the generated SQL");
                var cancelled = client.send(HttpRequest.newBuilder(URI.create(path + "/" + task + "/cancel")).header("X-SQL-Agent-CSRF", csrf).POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(204, cancelled.statusCode()); assertEquals("", cancelled.body());
                var other = client.send(HttpRequest.newBuilder(URI.create(path.replace(endpoint, "other") + "/" + task)).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(404, other.statusCode());
                int countBefore = platform.listEndpoints(app).size();
                ObjectNode unsaved = create.deepCopy(); ((ObjectNode)unsaved.path("draft")).put("rowVersion", 0);
                String draftPath = base + "/api/apps/" + app + "/sql-agent/drafts/11111111-1111-4111-8111-111111111111/tasks";
                var draftResponse = client.send(HttpRequest.newBuilder(URI.create(draftPath)).header("X-SQL-Agent-CSRF", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(unsaved.toString())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, draftResponse.statusCode(), draftResponse.body());
                String draftTask = json.readTree(draftResponse.body()).path("id").asString();
                var draftValidation = client.send(HttpRequest.newBuilder(URI.create(draftPath + "/" + draftTask + "/validate")).header("X-SQL-Agent-CSRF", csrf)
                        .POST(HttpRequest.BodyPublishers.ofString(SqlAgentServiceTest.validationBody(unsaved).toString())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, draftValidation.statusCode(), draftValidation.body());
                assertEquals(countBefore, platform.listEndpoints(app).size(), "unsaved Agent must never create a catalog endpoint");

            }
        }
    }

    @Test void bootDiscoversAdapterAndProtectsStatusOrigin(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir); var client = HttpClient.newHttpClient();
             var boot = SpringApplication.run(LingyeApplication.class, "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                     "--lingye.data=" + dir.resolve("boot"), "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                     "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password", "--spring.flyway.enabled=false")) {
            int port = ((WebServerApplicationContext) boot).getWebServer().getPort(); URI uri = URI.create("http://127.0.0.1:" + port + "/api/sql/agent/status");
            var status = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode(), status.body()); assertFalse(new ObjectMapper().readTree(status.body()).path("enabled").asBoolean());
            var untrusted = client.send(HttpRequest.newBuilder(uri).header("Origin", "https://evil.example").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, untrusted.statusCode());
        }
    }

    @Test void formerlyAvailableStatusPathStillRunsPublishedGetAndPostInBothEntries(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir.resolve("pg")); var client = HttpClient.newHttpClient()) {
            Path data = dir.resolve("catalog"); var json = new ObjectMapper();
            try (var platform = Platform.open(data)) {
                var source = json.valueToTree(Map.of("name", "pg", "dbType", "PostgreSQL", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                platform.testConnection(source); String sourceId = (String) platform.createSource(source).get("id");
                String app = (String) platform.createApp(json.valueToTree(Map.of("name", "business", "code", "business"))).get("id");
                for (String method : List.of("GET", "POST")) {
                    var body = json.createObjectNode().put("name", method).put("path", "/api/sql-agent/status").put("pathMode", "custom")
                            .put("method", method).put("datasourceId", sourceId).put("sql", "SELECT 7 AS n");
                    body.putArray("params"); String endpoint = (String) platform.createEndpoint(app, body).get("id");
                    assertEquals("passed", platform.testEndpoint(app, endpoint, json.createObjectNode()).get("outcome"));
                    assertEquals(true, platform.publish(app, endpoint).get("ok"));
                }
            }
            for (var settings : List.of(SqlAgentSettings.from(Map.of()), SqlAgentSettings.from(Map.of("LINGYE_SQL_AGENT_MODE", "local-single-user",
                    "LINGYE_AGENT_URL", "http://127.0.0.1:1", "LINGYE_AGENT_CREDENTIAL", "fixture-credential")))) {
                try (var server = new ContractServer(Platform.open(data), RequestAdmission.Limits.configured(), settings)) {
                    assertPublishedStatusPath(client, server.start(0), json);
                }
            }
            try (var boot = SpringApplication.run(LingyeApplication.class, "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + data, "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password", "--spring.flyway.enabled=false")) {
                assertPublishedStatusPath(client, ((WebServerApplicationContext) boot).getWebServer().getPort(), json);
            }
        }
    }

    private void assertPublishedStatusPath(HttpClient client, int port, ObjectMapper json) throws Exception {
        for (String method : List.of("GET", "POST")) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sql-agent/status"))
                    .method(method, "POST".equals(method) ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody()).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(7, json.readTree(response.body()).path("rows").path(0).path("n").asInt(), response.body());
            assertFalse(json.readTree(response.body()).has("enabled"), "Business responses must not be replaced with Agent status");
        }
    }
}
