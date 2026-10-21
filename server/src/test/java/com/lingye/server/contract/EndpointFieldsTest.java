package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 保存与测试共用的字段规范化：同一配置的不同写法在两侧得到同一取值，测试证明能对上已保存版本。 */
class EndpointFieldsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void normalizesEachFieldTheSameWayForSaveAndTest() throws Exception {
        JsonNode body = json.readTree("{\"method\":\" post \",\"datasourceId\":\"  \",\"sql\":null,\"timeoutSec\":null}");
        assertEquals("POST", EndpointFields.method(body, "GET"));
        assertNull(EndpointFields.datasourceId(body, "ds-1"));
        assertEquals("SELECT 1", EndpointFields.sql(body, "SELECT 1"));
        assertEquals(30, EndpointFields.timeoutSec(body, 30));
        JsonNode missing = json.createObjectNode();
        assertEquals("POST", EndpointFields.method(missing, null));
        assertEquals("", EndpointFields.sql(missing, null));
        assertEquals(5, EndpointFields.timeoutSec(missing, null));
        assertEquals(1000, EndpointFields.maxReturnRows(missing, null));
        assertEquals(1, EndpointFields.maxAffectedRows(missing, null));
        assertEquals("ds-1", EndpointFields.datasourceId(missing, "ds-1"));
        RuleException bad = assertThrows(RuleException.class, () -> EndpointFields.method(json.readTree("{\"method\":\"PATCH\"}"), null));
        assertEquals("method", bad.field);
        assertThrows(RuleException.class, () -> EndpointFields.timeoutSec(json.readTree("{\"timeoutSec\":0}"), null));
    }

    @Test void equivalentSpellingsInATestRequestCountAsTheSavedRevision(@TempDir Path dir) throws Exception {
        try (Platform platform = Platform.open(dir)) {
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "fields", "code", "fields"))).get("id");
            ObjectNode saved = json.createObjectNode().put("name", "ping").put("path", "/ping").put("method", "POST")
                    .put("sql", "").put("responseScript", "return [ok: true]");
            String id = (String) platform.createEndpoint(app, saved).get("id");
            String revision = (String) platform.getEndpoint(app, id).get("revisionId");
            // 工作台可能带来大小写/空白不同的方法和空白数据源；规范化后与已保存配置一致，应记为已保存版本测试。
            ObjectNode request = saved.deepCopy().put("method", " post ").put("datasourceId", " ").put("draft", false).put("revisionId", revision);
            request.set("payload", json.createObjectNode());
            Map<String, Object> result = platform.testEndpoint(app, id, request);
            assertEquals("passed", result.get("outcome"));
            assertEquals(false, result.get("draft"), result.toString());
            assertEquals(revision, result.get("testedRevisionId"));
            ObjectNode changed = request.deepCopy().put("responseScript", "return [ok: false]");
            assertEquals(true, platform.testEndpoint(app, id, changed).get("draft"));
        }
    }
}
