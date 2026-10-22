package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 同一应用下接口重名：提前给出字段级提示，不落到写库冲突，也不记一条没发生的创建。 */
class EndpointNameUniquenessTest {
    final ObjectMapper json = new ObjectMapper();

    ObjectNode groovy(String name, String path) {
        return json.createObjectNode().put("name", name).put("path", path).put("sql", "").put("responseScript", "return [ok: true]");
    }

    @Test void duplicateNameInSameAppIsRejectedOnCreateAndRename(@TempDir Path dir) throws Exception {
        try (var platform = new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> { throw new AssertionError("不应连接业务库"); })) {
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "a", "code", "a"))).get("id");
            String other = (String) platform.createApp(json.valueToTree(Map.of("name", "b", "code", "b"))).get("id");
            platform.createEndpoint(app, groovy("测试", "/one"));
            var second = platform.createEndpoint(app, groovy("另一个", "/two"));
            long auditLines = Files.readAllLines(dir.resolve("audit.log")).size();

            var created = assertThrows(RuleException.class, () -> platform.createEndpoint(app, groovy("测试", "/three")));
            assertEquals(400, created.status);
            assertEquals("name", created.field);
            assertTrue(created.getMessage().contains("同名接口「测试」"), created.getMessage());
            assertEquals(auditLines, Files.readAllLines(dir.resolve("audit.log")).size(), "失败的创建不能记审计");
            assertEquals(2, platform.listEndpoints(app).size());

            ObjectNode rename = groovy("测试", "/two").put("rowVersion", ((Number) second.get("rowVersion")).longValue());
            var renamed = assertThrows(RuleException.class, () -> platform.updateEndpoint(app, (String) second.get("id"), rename));
            assertEquals("name", renamed.field);

            platform.createEndpoint(other, groovy("测试", "/one"));
            ObjectNode keep = groovy("另一个", "/two-changed").put("rowVersion", ((Number) second.get("rowVersion")).longValue());
            assertEquals("另一个", platform.updateEndpoint(app, (String) second.get("id"), keep).get("name"), "保留自己的名字不算重名");
        }
    }
}
