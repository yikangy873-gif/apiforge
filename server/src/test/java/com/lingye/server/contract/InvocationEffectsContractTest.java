package com.lingye.server.contract;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class InvocationEffectsContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void failureAfterIndependentCommitExposesEffectsInResponseAndLog(@TempDir Path dir) {
        var fixture = new BusinessGroovyContractTest();
        try (var platform = fixture.platform(dir)) {
            String app = fixture.createApp(platform);
            String source = fixture.createSource(platform, "synthetic");
            String script = BusinessGroovyContractTest.JDBC_SCRIPT
                    .replace("return tx.execute {", "def result = tx.execute {")
                    .replace("  }\n}", "    if (params.fail) { throw new IllegalArgumentException('after commit') }\n"
                            + "    return result\n  }\n}");
            String id = (String) platform.createEndpoint(app, fixture.config(script).put("datasourceId", source)).get("id");
            assertEquals("passed", platform.testEndpoint(app, id,
                    json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"},\"fail\":false}}")).get("outcome"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            var failed = platform.openHttp("POST", "/api/open/biz/business",
                    "{\"data\":{\"name\":\"live\"},\"fail\":true}", null, Map.of(), "fixture", "effects-failure");
            assertEquals(400, failed.status());
            assertEquals(1, fixture.commits.get());
            var effects = json.valueToTree(failed.body()).path("executionEffects");
            assertEquals("committed", effects.path("transactionStatus").asString());
            assertEquals(1, effects.path("committedTransactions").asInt());
            assertTrue(effects.path("sideEffectsPossible").asBoolean());
            assertFalse(effects.path("safeToRetry").asBoolean());
            var logs = json.valueToTree(platform.listCallLogs(null, null, null, "10", "0"));
            assertTrue(logs.toString().contains("executionEffects"), logs.toString());
        }
    }
}
