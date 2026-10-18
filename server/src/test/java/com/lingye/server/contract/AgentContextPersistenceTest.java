package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class AgentContextPersistenceTest {
    final ObjectMapper json = new ObjectMapper();
    final PublishOnlySnapshotTest fixture = new PublishOnlySnapshotTest();
    @TempDir Path dir;

    ObjectNode context(String source) {
        var n=json.createObjectNode().put("schemaVersion",1).put("datasourceId",source);
        n.putArray("relations").add("orders.customer_id = customers.id，按业务说明关联");
        var r=n.putObject("requirements");r.put("businessLogic","按订单编号查询订单");r.putArray("inputs").add("id 必填整数");r.putArray("outputs").add("订单编号");return n;
    }
    @Test void fileContextSurvivesReopenWithoutChangingExecutableProofOrPublishedContract() throws Exception {
        String app,id,source;
        try(var p=fixture.filePlatform(dir)) {
            app=fixture.app(p,"agent_context");source=fixture.source(p);
            var created=p.createEndpoint(app,fixture.endpoint("query","/query",source,"SELECT 1 AS n"));id=(String)created.get("id");
            p.testEndpoint(app,id,json.createObjectNode());p.publish(app,id);
            var before=json.valueToTree(p.getEndpoint(app,id));var edit=(ObjectNode)before.deepCopy();edit.set("agentContext",context(source));
            var after=json.valueToTree(p.updateEndpoint(app,id,edit));
            assertEquals(context(source),after.path("agentContext"));assertEquals(before.path("revisionId"),after.path("revisionId"));
            assertEquals(before.path("publishedContract"),after.path("publishedContract"));assertTrue(after.path("testCurrent").asBoolean());
            assertFalse(after.path("draftDiffersFromPublished").asBoolean());assertFalse(after.path("publishedContract").has("agentContext"));
            var oldClient=(ObjectNode)after.deepCopy();oldClient.remove("agentContext");
            assertEquals(context(source),json.valueToTree(p.updateEndpoint(app,id,oldClient)).path("agentContext"));
        }
        try(var reopened=fixture.filePlatform(dir)){assertEquals(context(source),json.valueToTree(reopened.getEndpoint(app,id)).path("agentContext"));}
    }
    @Test void invalidContextDoesNotSaveAndSourceChangeClearsIt() throws Exception {
        try(var p=fixture.filePlatform(dir)) {
            String app=fixture.app(p,"agent_context"),source=fixture.source(p);var body=fixture.endpoint("query","/query",source,"SELECT 1 AS n");body.set("agentContext",context(source));
            var created=p.createEndpoint(app,body);String id=(String)created.get("id");
            var invalid=(ObjectNode)json.valueToTree(created);invalid.set("agentContext",context(source).put("schemaVersion",2));
            assertEquals(400,assertThrows(RuleException.class,()->p.updateEndpoint(app,id,invalid)).status);
            invalid.set("agentContext",context(source).put("unexpected","do not persist arbitrary payloads"));assertThrows(RuleException.class,()->p.updateEndpoint(app,id,invalid));
            var tooLarge=context(source);tooLarge.withObject("requirements").put("businessLogic","x".repeat(16385));invalid.set("agentContext",tooLarge);assertThrows(RuleException.class,()->p.updateEndpoint(app,id,invalid));
            assertEquals(context(source),json.valueToTree(p.getEndpoint(app,id)).path("agentContext"));
            var change=(ObjectNode)json.valueToTree(created);change.putNull("datasourceId");
            assertTrue(json.valueToTree(p.updateEndpoint(app,id,change)).path("agentContext").isNull());
        }
    }
    @Test void postgresContextRemainsEditorOnlyAndRollbackClearsOtherSourceContext() throws Exception {
        try(var pg=new IsolatedPostgres(dir.resolve("pg"))) {
            String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres",app,id,source;Path data=dir.resolve("catalog");
            try(var p=Platform.openPostgres(data,url,"lingye","fixture-password")) {
                app=fixture.app(p,"agent_pg");
                var src=json.valueToTree(Map.of("name","main","dbType","postgresql","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password"));
                p.testConnection(src);source=(String)p.createSource(src).get("id");
                var body=fixture.endpoint("query","/query",source,"SELECT 1 AS n");body.set("agentContext",context(source));id=(String)p.createEndpoint(app,body).get("id");
                p.testEndpoint(app,id,json.createObjectNode());p.publish(app,id);
                var before=json.valueToTree(p.getEndpoint(app,id));var edit=(ObjectNode)before.deepCopy();edit.set("agentContext",context(source));
                ((ObjectNode)edit.path("agentContext").path("requirements")).put("businessLogic","仅更新需求摘要");
                var after=json.valueToTree(p.updateEndpoint(app,id,edit));assertEquals(before.path("revisionId"),after.path("revisionId"));assertTrue(after.path("testCurrent").asBoolean());
                assertFalse(after.path("publishedContract").has("agentContext"));
            }
            try(var p=Platform.openPostgres(data,url,"lingye","fixture-password")) {
                var restored=json.valueToTree(p.getEndpoint(app,id));assertEquals("仅更新需求摘要",restored.path("agentContext").path("requirements").path("businessLogic").asString());assertTrue(restored.path("testCurrent").asBoolean());
                var src=json.valueToTree(Map.of("name","other","dbType","postgresql","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password"));p.testConnection(src);String other=(String)p.createSource(src).get("id");
                var edit=(ObjectNode)restored.deepCopy();edit.put("datasourceId",other);edit.set("agentContext",context(other));p.updateEndpoint(app,id,edit);
                var rolled=json.valueToTree(p.rollback(app,id,json.valueToTree(Map.of("revisionId",restored.path("publishedRevisionId").asString(),"rowVersion",p.getEndpoint(app,id).get("rowVersion")))));assertTrue(rolled.path("agentContext").isNull());
            }
        }
    }

    @Test void forceDeletingFileSourceClearsContextImmediatelyAndOnDisk() throws Exception {
        String app, id;
        try (var p = fixture.filePlatform(dir)) {
            app = fixture.app(p, "delete_context"); String source = fixture.source(p);
            var body = fixture.endpoint("query", "/query", source, "SELECT 1 AS n"); body.set("agentContext", context(source));
            id = (String) p.createEndpoint(app, body).get("id");
            p.deleteSource(source, true);
            var detached = json.valueToTree(p.getEndpoint(app, id));
            assertTrue(detached.path("datasourceId").isNull());
            assertTrue(detached.path("agentContext").isNull(), "Source deletion must discard source-bound editor context immediately");
            assertTrue(json.readTree(Files.readString(dir.resolve("contract-catalog.json"))).path("endpoints").get(0).path("agentContext").isNull());
        }
        try (var reopened = fixture.filePlatform(dir)) { assertTrue(json.valueToTree(reopened.getEndpoint(app, id)).path("agentContext").isNull()); }
    }

    @Test void forceDeletingPostgresSourceClearsPersistedContextBeforeAnotherRead() throws Exception {
        try (var pg = new IsolatedPostgres(dir.resolve("pg"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", app, id; Path data = dir.resolve("catalog");
            try (var p = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                app = fixture.app(p, "delete_pg_context");
                var src = json.valueToTree(Map.of("name", "main", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                p.testConnection(src); String source = (String) p.createSource(src).get("id");
                var body = fixture.endpoint("query", "/query", source, "SELECT 1 AS n"); body.set("agentContext", context(source));
                id = (String) p.createEndpoint(app, body).get("id"); p.deleteSource(source, true);
                try (var connection = pg.connection(); var query = connection.prepareStatement("SELECT runtime_json->'agentContext' FROM ly_endpoint WHERE id=?")) {
                    query.setObject(1, java.util.UUID.fromString(id));
                    try (var rows = query.executeQuery()) { assertTrue(rows.next()); assertEquals("null", rows.getString(1), "Deletion must persist cleared context without relying on reload normalization"); }
                }
                assertTrue(json.valueToTree(p.getEndpoint(app, id)).path("agentContext").isNull());
            }
            try (var reopened = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                assertTrue(json.valueToTree(reopened.getEndpoint(app, id)).path("agentContext").isNull());
            }
        }
    }
}
