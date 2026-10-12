package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class SqlAnalyzeContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void analyzeIsReadOnlyAndDoesNotNeedDatasource(@TempDir Path dir) throws Exception {
        AtomicInteger opens = new AtomicInteger();
        Platform platform = new Platform(dir, req -> { throw new AssertionError("no connection probe"); },
                new VersionRegistry(dir.resolve("versions.json")), (source, secrets, timeout) -> {
                    opens.incrementAndGet(); throw new AssertionError("no business connection");
                });
        ContractServer server = new ContractServer(platform);
        int port = server.start(0);
        try {
            String[] sql = {
                "SELECT 2 * 3 AS product", "SELECT * FROM t",
                "WITH p AS (SELECT :staffId::numeric AS inner_value) SELECT inner_value AS manualrecovery FROM p",
                "WITH p AS (SELECT 1 AS x) UPDATE t SET a=1 WHERE id=:id RETURNING id",
                "WITH changed AS (UPDATE t SET a=1 WHERE id=:id RETURNING id) SELECT count(*) AS n FROM changed",
                "SELECT FROM", "SELECT $$:hidden;$$ AS literal, :visible::int AS n -- :ignored\n"
            };
            String[] statuses = {"valid", "invalid", "valid", "invalid", "invalid", "unverified", "valid"};
            for (int i = 0; i < sql.length; i++) {
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sql/analyze"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("sql", sql[i], "method", i == 3 ? "GET" : "POST"))))
                        .build();
                HttpResponse<String> res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, res.statusCode(), res.body());
                JsonNode body = mapper.readTree(res.body());
                assertEquals(statuses[i], body.path("status").asString(), body.toString());
                if (i == 0) assertEquals("product", body.path("statements").get(0).path("predictedColumns").get(0).asString());
                if (i == 2) {
                    assertEquals("manualrecovery", body.path("statements").get(0).path("predictedColumns").get(0).asString());
                    assertEquals(mapper.valueToTree(List.of("staffId")), body.path("parameters"));
                }
                if (i == 6) assertEquals(mapper.valueToTree(List.of("visible")), body.path("parameters"));
                if (!"valid".equals(statuses[i])) {
                    assertTrue(body.path("diagnostics").size() > 0);
                    assertTrue(body.path("diagnostics").get(0).has("statementIndex"));
                    assertTrue(body.path("diagnostics").get(0).has("range"));
                }
            }
            var controller = new com.lingye.server.admin.AdminCompatController(platform);
            assertEquals("valid", controller.analyzeSql(mapper.valueToTree(Map.of("sql", "SELECT 1 AS n", "method", "GET"))).status());
            assertEquals(0, opens.get());
            assertFalse(Files.exists(dir.resolve("contract-catalog.json")));
        } finally { server.stop(); }
    }
}
