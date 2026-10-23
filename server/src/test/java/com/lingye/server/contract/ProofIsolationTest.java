package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Path;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ProofIsolationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private Runnable duringExecute = () -> {};
    private Platform platform;
    private String appId, endpointId, sourceId;
    private Map<String, Object> config;
    private List<Object> lastBindings = List.of();
    private final List<Platform> opened = new java.util.ArrayList<>();

    /** 关闭本用例打开的全部 Platform，停掉后台日志写入，再由 JUnit 清理临时目录。 */
    @AfterEach void closePlatforms() {
        for (int i = opened.size() - 1; i >= 0; i--) opened.get(i).close();
    }

    private Platform openPlatform(Path dir) {
        var created = new Platform(dir, request -> ConnectionTester.Probe.ok("16",16,true), new VersionRegistry(dir.resolve("versions.json")),
            (source, secrets, timeout) -> new SqlSession() {
                public void begin(int timeout) {}
                public QueryResult execute(String sql, List<Object> params, int timeout, int maxRows) { lastBindings=params; duringExecute.run(); return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true); }
                public void commit() {}
                public boolean rollback() { return true; }
                public void close() {}
            });
        opened.add(created);
        return created;
    }
    private void setup(Path dir) {
        platform = openPlatform(dir);
        appId = (String) platform.createApp(mapper.valueToTree(Map.of("name","proof","code","proof"))).get("id");
        var source = source("first");
        platform.testConnection(mapper.valueToTree(source));
        sourceId = (String) platform.createSource(mapper.valueToTree(source)).get("id");
        config = new LinkedHashMap<>(Map.of("name","test","path","/test","method","POST","datasourceId",sourceId,"sql","SELECT 1 AS n","params",List.of(),"responseTemplate","{\"code\":\"x\",\"data\":{{data}}}","successCode","OLD"));
        endpointId = (String) platform.createEndpoint(appId,mapper.valueToTree(config)).get("id");
    }
    static Map<String, Object> source(String host) {
        return Map.of("name","source","dbType","postgresql","host",host,"port",5432,"database","postgres","schema","public","username","user","password","fixture-secret");
    }
    @Test void responseChangesNeedFreshProofAndKeepPublishedSnapshot(@TempDir Path dir) throws Exception {
        setup(dir);
        config.put("jsonExample","{\"publishedParam\":\"example\"}");
        config.put("params",List.of(Map.of("sourceKey","publishedParam","name","publishedParam","type","string","required",false)));
        platform.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) platform.getEndpoint(appId,endpointId).get("rowVersion")).longValue()));
        assertTrue(platform.getEndpoint(appId,endpointId).containsKey("publishedContract"));
        assertNull(platform.getEndpoint(appId,endpointId).get("publishedContract"));
        platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        assertEquals(true,platform.publish(appId,endpointId).get("ok"));
        var published=platform.getEndpoint(appId,endpointId);
        String oldRevision = (String) published.get("revisionId");
        var expectedContract=new LinkedHashMap<String,Object>();
        for(String field:List.of("revisionId","revisionNumber","method","path","pathMode","successHttpStatus","transport","requestPath","contentType","jsonExample","params","responseScript","responseEncoding","responseShape","responseTemplate","successCode","successMessage","failureCode","failureMessage"))
            expectedContract.put(field,published.get(field));
        assertEquals("", expectedContract.get("responseScript"));
        assertEquals(mapper.valueToTree(expectedContract),mapper.valueToTree(published.get("publishedContract")));
        config.put("successCode","NEW");
        var changed=platform.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) platform.getEndpoint(appId,endpointId).get("rowVersion")).longValue()));
        assertNotEquals(oldRevision,changed.get("revisionId"));
        assertEquals("untested",changed.get("testStatus"));
        assertEquals(false,platform.publish(appId,endpointId).get("ok"));
        assertEquals("OLD",mapper.valueToTree(platform.openInvoke("POST","proof/test",mapper.createObjectNode())).path("code").asString());
        config.put("method","GET"); config.put("path","/draft");
        config.put("jsonExample","{\"draftParam\":2}");
        config.put("params",List.of(Map.of("sourceKey","draftParam","name","draftParam","type","number","required",false)));
        config.put("responseEncoding","structured"); config.put("responseShape","array");
        config.put("responseTemplate","{\"code\":\"draft\",\"rows\":{{data}}}");
        config.put("successMessage","draft success"); config.put("failureCode","DRAFT_FAIL"); config.put("failureMessage","draft failure");
        platform.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) platform.getEndpoint(appId,endpointId).get("rowVersion")).longValue()));
        assertEquals(mapper.valueToTree(expectedContract),mapper.valueToTree(platform.getEndpoint(appId,endpointId).get("publishedContract")));
        var restored=openPlatform(dir);
        assertEquals(mapper.valueToTree(expectedContract),mapper.valueToTree(restored.getEndpoint(appId,endpointId).get("publishedContract")));
        var saved=mapper.readTree(java.nio.file.Files.readString(dir.resolve("contract-catalog.json")));
        assertFalse(saved.path("endpoints").get(0).has("publishedContract"));
        restored.offline(appId,endpointId);
        assertNull(restored.getEndpoint(appId,endpointId).get("publishedContract"));
        assertNull(openPlatform(dir).getEndpoint(appId,endpointId).get("publishedContract"));
    }
    @Test void datasourceChangeInvalidatesTestEvenWhenConnectionRetested(@TempDir Path dir) {
        setup(dir);
        platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        assertEquals(true,platform.getEndpoint(appId,endpointId).get("testCurrent"));
        platform.testConnection(mapper.valueToTree(source("second")));
        platform.updateSource(sourceId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(source("second"))).put("rowVersion", ((Number) platform.getSource(sourceId).get("rowVersion")).longValue()));
        assertEquals(false,platform.getEndpoint(appId,endpointId).get("testCurrent"));
        assertEquals(false,platform.publish(appId,endpointId).get("ok"));
        platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        assertEquals(true,platform.publish(appId,endpointId).get("ok"));
    }

    @Test void publishedParameterProjectionDoesNotExposeMutableSnapshotValues(@TempDir Path dir) {
        setup(dir);
        var defaultValue=Map.of("nested",List.of("default"));
        var exampleValue=Map.of("nested",List.of("example"));
        config.put("sql","SELECT :doc::jsonb AS n");
        config.put("params",List.of(Map.of("sourceKey","doc","name","doc","type","jsonb","required",false,
                "hasDefault",true,"defaultValue",defaultValue,"exampleValue",exampleValue)));
        platform.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) platform.getEndpoint(appId,endpointId).get("rowVersion")).longValue()));
        platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        assertEquals(true,platform.publish(appId,endpointId).get("ok"));
        Object projection=((Map<?,?>)platform.getEndpoint(appId,endpointId).get("publishedContract")).get("params");
        if(projection instanceof List<?> list) {
            var param=(Param)list.get(0);
            ((List<?>)((Map<?,?>)param.defaultValue()).get("nested")).clear();
            ((List<?>)((Map<?,?>)param.exampleValue()).get("nested")).clear();
        } else {
            var param=((tools.jackson.databind.JsonNode)projection).get(0);
            ((tools.jackson.databind.node.ArrayNode)param.path("defaultValue").path("nested")).removeAll();
            ((tools.jackson.databind.node.ArrayNode)param.path("exampleValue").path("nested")).removeAll();
        }
        var next=mapper.valueToTree(platform.getEndpoint(appId,endpointId).get("publishedContract")).path("params").get(0);
        assertEquals(mapper.valueToTree(defaultValue),next.path("defaultValue"));
        assertEquals(mapper.valueToTree(exampleValue),next.path("exampleValue"));
        platform.openInvoke("POST","proof/test",mapper.createObjectNode());
        assertEquals(defaultValue,((com.lingye.server.engine.ParamBinder.TypedValue)lastBindings.get(0)).value());
    }
    @Test void lateTestCannotQualifyDifferentRevision(@TempDir Path dir) {
        setup(dir);
        duringExecute=()-> { config.put("responseShape","array"); platform.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) platform.getEndpoint(appId,endpointId).get("rowVersion")).longValue())); };
        var test=platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        assertEquals(true,test.get("draft"));
        assertNull(test.get("testedRevisionId"));
        assertEquals("untested",platform.getEndpoint(appId,endpointId).get("testStatus"));
    }
    @Test void staticFailurePreviewUsesConfiguredShell(@TempDir Path dir) {
        setup(dir);
        var test=mapper.valueToTree(platform.testEndpoint(appId,endpointId,mapper.valueToTree(Map.of("sql","SELECT * FROM t","failureCode","INVALID"))));
        assertEquals("INVALID",test.path("responsePreview").path("body").path("code").asString());
        assertTrue(test.path("responsePreview").path("body").path("data").isNull());
    }
    @Test void legacyPublishedCatalogWithoutSnapshotKeepsServing(@TempDir Path dir) throws Exception {
        setup(dir);
        platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        platform.publish(appId,endpointId);
        var file=dir.resolve("contract-catalog.json");
        var catalog=(tools.jackson.databind.node.ObjectNode)mapper.readTree(java.nio.file.Files.readString(file));
        var endpoint=(tools.jackson.databind.node.ObjectNode)catalog.path("endpoints").get(0);
        endpoint.remove("publishedSnapshot");endpoint.remove("revisionHistory");endpoint.remove("responseEncoding");endpoint.remove("testedSourceVersion");
        endpoint.put("publishedStamp","legacy-existing-proof");
        java.nio.file.Files.writeString(file,mapper.writeValueAsString(catalog));
        var restored=openPlatform(dir);
        assertEquals(false,restored.getEndpoint(appId,endpointId).get("testCurrent"));
        assertEquals("OLD",mapper.valueToTree(restored.openInvoke("POST","proof/test",mapper.createObjectNode())).path("code").asString());
        assertEquals(false,restored.getEndpoint(appId,endpointId).get("draftDiffersFromPublished"));
    }

    @Test void legacyEffectiveCodesMigrateOnceWithoutChangingHistory(@TempDir Path dir) throws Exception {
        setup(dir); platform.testEndpoint(appId,endpointId,mapper.createObjectNode()); platform.publish(appId,endpointId);
        config.put("successCode","EFFECTIVE"); platform.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) platform.getEndpoint(appId,endpointId).get("rowVersion")).longValue()));
        var file=dir.resolve("contract-catalog.json");
        var catalog=(tools.jackson.databind.node.ObjectNode)mapper.readTree(java.nio.file.Files.readString(file));
        catalog.remove("schemaVersion");
        java.nio.file.Files.writeString(file,mapper.writeValueAsString(catalog));
        var restored=openPlatform(dir);
        assertEquals("EFFECTIVE",mapper.valueToTree(restored.openInvoke("POST","proof/test",mapper.createObjectNode())).path("code").asString());
        config.put("successCode","LATER");restored.updateEndpoint(appId,endpointId,((tools.jackson.databind.node.ObjectNode) mapper.valueToTree(config)).put("rowVersion", ((Number) restored.getEndpoint(appId,endpointId).get("rowVersion")).longValue()));
        assertEquals("EFFECTIVE",mapper.valueToTree(openPlatform(dir).openInvoke("POST","proof/test",mapper.createObjectNode())).path("code").asString());
        var saved=mapper.readTree(java.nio.file.Files.readString(file));
        assertEquals(2,saved.path("schemaVersion").asInt());
        assertEquals("OLD",saved.path("endpoints").get(0).path("revisionHistory").get(0).path("successCode").asString());
    }

    @Test void rollbackDuringTestCannotQualifyNewEquivalentRevision(@TempDir Path dir) {
        setup(dir);
        assertEquals("passed", platform.testEndpoint(appId, endpointId, mapper.createObjectNode()).get("outcome"));
        assertEquals(true, platform.publish(appId, endpointId).get("ok"));
        String revision=(String)platform.getEndpoint(appId,endpointId).get("revisionId");
        duringExecute=()->platform.rollback(appId,endpointId,mapper.valueToTree(Map.of("revisionId",revision,"rowVersion",platform.getEndpoint(appId,endpointId).get("rowVersion"))));
        var result=platform.testEndpoint(appId,endpointId,mapper.createObjectNode());
        assertEquals(true,result.get("draft"));
        assertEquals(revision,result.get("revisionId"));
        assertNull(result.get("testedRevisionId"));
        assertEquals("untested", platform.getEndpoint(appId, endpointId).get("testStatus"));
    }

}
