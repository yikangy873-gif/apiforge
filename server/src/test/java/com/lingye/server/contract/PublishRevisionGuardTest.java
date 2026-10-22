package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.*;
import static org.junit.jupiter.api.Assertions.*;

class PublishRevisionGuardTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();
    int port;
    JsonNode call(String method, String path, Object body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json").method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return json.readTree(response.body());
    }
    Platform platform(Path dir) {
        return new Platform(dir, r -> ConnectionTester.Probe.ok("16",16,true), new VersionRegistry(dir.resolve("versions.json")),
            (source,secrets,timeout) -> new SqlSession() {
                public void begin(int timeout) {}
                public QueryResult execute(String sql,List<Object> params,int timeout,int maxRows) { return new QueryResult(List.of("n"),List.of(List.of(1)),-1,true); }
                public void commit() {} public boolean rollback() { return true; } public void close() {}
            });
    }
    String setup() throws Exception {
        var source = ProofIsolationTest.source("first");
        call("POST","/api/datasources/test-connection",source,200);
        String ds=call("POST","/api/datasources",source,200).path("id").asString();
        String app=call("POST","/api/apps",Map.of("name","publish","code","publish"),200).path("id").asString();
        String base="/api/apps/"+app+"/endpoints";
        String id=call("POST",base,Map.of("name","n","path","/n","datasourceId",ds,"sql","SELECT 1 AS n"),200).path("id").asString();
        return base+"/"+id;
    }
    @Test void rejectsMissingMalformedAndStaleRevisionWithoutChangingOnline(@TempDir Path dir) throws Exception {
        try(var p=platform(dir)) {
            var server=new TestServer(p);port=server.start(0);
            try {
                String path=setup();
                String a=call("GET",path,null,200).path("revisionId").asString();
                call("POST",path+"/test",Map.of(),200);
                for(Object body:List.of(Map.of(),Map.of("expectedRevisionId"," "),Map.of("expectedRevisionId",123))) {
                    assertEquals("expectedRevisionId",call("POST",path+"/publish",body,400).path("field").asString());
                }
                call("POST",path+"/publish",null,400);
                call("POST",path+"/publish",Map.of("expectedRevisionId",a),200);
                var config=call("GET",path,null,200).deepCopy();
                ((tools.jackson.databind.node.ObjectNode)config).put("sql","SELECT 2 AS n");
                String b=call("PUT",path,config,200).path("revisionId").asString();
                call("POST",path+"/test",Map.of(),200);
                var conflict=call("POST",path+"/publish",Map.of("expectedRevisionId",a),409);
                assertEquals("PUBLISH_REVISION_CONFLICT",conflict.path("code").asString());
                assertEquals(b,conflict.path("currentRevisionId").asString());
                assertEquals(a,conflict.path("expectedRevisionId").asString());
                assertEquals(a,call("GET",path,null,200).path("publishedRevisionId").asString());
                call("POST",path+"/rollback",Map.of(),400);
                assertEquals(a,call("GET",path,null,200).path("publishedRevisionId").asString());
            } finally { server.stop(); }
        }
    }
    @Test void successReceiptContainsPublishedSnapshotAndKeepsTestGate(@TempDir Path dir) throws Exception {
        try(var p=platform(dir)) {
            var server=new TestServer(p);port=server.start(0);
            try {
                String path=setup();String rev=call("GET",path,null,200).path("revisionId").asString();
                var request=Map.of("expectedRevisionId",rev);
                assertFalse(call("POST",path+"/publish",request,200).path("ok").asBoolean());
                call("POST",path+"/test",Map.of(),200);
                var receipt=call("POST",path+"/publish",request,200);
                assertTrue(receipt.path("ok").asBoolean());
                assertEquals(rev,receipt.path("publishedContract").path("revisionId").asString());
                assertFalse(receipt.path("publishedAt").asString().isBlank());
                assertFalse(receipt.path("callUrl").asString().isBlank());
                var detail=call("GET",path,null,200);
                assertEquals(detail.path("publishedContract"),receipt.path("publishedContract"));
                assertEquals(detail.path("publishedAt"),receipt.path("publishedAt"));
            } finally { server.stop(); }
        }
    }

    @Test void detailExposesTheSamePublishBlockThatGatesPublish(@TempDir Path dir) throws Exception {
        try(var p=platform(dir)) {
            var server=new TestServer(p);port=server.start(0);
            try {
                String path=setup();
                var untested=call("GET",path,null,200);
                assertEquals("TEST_REQUIRED",untested.path("publishBlock").path("code").asString());
                var blocked=call("POST",path+"/publish",Map.of("expectedRevisionId",untested.path("revisionId").asString()),200);
                assertEquals(untested.path("publishBlock"),blocked.path("blockReasons").get(0));
                call("POST",path+"/test",Map.of(),200);
                var tested=call("GET",path,null,200);
                assertTrue(tested.path("publishBlock").isNull());
                String list=path.substring(0,path.lastIndexOf('/'));
                assertTrue(call("GET",list,null,200).get(0).path("publishBlock").isNull());
                var changed=tested.deepCopy();
                ((tools.jackson.databind.node.ObjectNode)changed).put("sql","SELECT 2 AS n");
                assertEquals("TEST_REQUIRED",call("PUT",path,changed,200).path("publishBlock").path("code").asString());
            } finally { server.stop(); }
        }
    }

    @Test void historicalRevisionCanBeRolledBackAndPublishedAsNewRevision(@TempDir Path dir) throws Exception {
        try (var p = platform(dir)) {
            var server = new TestServer(p); port = server.start(0);
            try {
                String path = setup();
                String first = call("GET", path, null, 200).path("revisionId").asText();
                call("POST", path + "/test", Map.of(), 200);
                call("POST", path + "/publish", Map.of("expectedRevisionId", first), 200);

                var changed = call("GET", path, null, 200).deepCopy();
                ((tools.jackson.databind.node.ObjectNode) changed).put("sql", "SELECT 2 AS n");
                String second = call("PUT", path, changed, 200).path("revisionId").asText();
                call("POST", path + "/test", Map.of(), 200);
                call("POST", path + "/publish", Map.of("expectedRevisionId", second), 200);

                var beforeRollback = call("GET", path, null, 200);
                var receipt = call("POST", path + "/rollback-publish", Map.of(
                        "revisionId", first,
                        "rowVersion", beforeRollback.path("rowVersion").asLong()), 200);
                assertTrue(receipt.path("ok").asBoolean());
                assertTrue(receipt.path("published").asBoolean());
                assertEquals(first, receipt.path("rolledBackFromRevisionId").asText());
                assertNotEquals(first, receipt.path("publishedRevisionId").asText());
                var afterRollback = call("GET", path, null, 200);
                assertEquals("SELECT 1 AS n", afterRollback.path("sql").asText());
                assertEquals(receipt.path("publishedRevisionId"), afterRollback.path("publishedRevisionId"));
            } finally { server.stop(); }
        }
    }
    @Test void postgresSecondInstanceCannotPublishAnotherEditorsTestedRevision(@TempDir Path dir) throws Exception {
        try (var pg = new com.lingye.server.support.IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            try (var first = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var second = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                var source = Map.of("name","pg","dbType","postgresql","host","127.0.0.1","port",pg.port,
                    "database","postgres","schema","public","username","lingye","password","fixture-password");
                first.testConnection(json.valueToTree(source));
                String ds = (String) first.createSource(json.valueToTree(source)).get("id");
                String app = (String) first.createApp(json.valueToTree(Map.of("name","publish","code","publish"))).get("id");
                var config = new LinkedHashMap<String,Object>(Map.of("name","n","path","/n","datasourceId",ds,"sql","SELECT 1 AS n"));
                var a = first.createEndpoint(app,json.valueToTree(config));String id = (String) a.get("id");
                first.testEndpoint(app,id,json.createObjectNode());
                first.publish(app,id,json.valueToTree(Map.of("expectedRevisionId",a.get("revisionId"))));
                // A second editor saves AND tests B; the first editor still intends to publish A.
                config.put("sql","SELECT 2 AS n");config.put("rowVersion",a.get("rowVersion"));
                var b = second.updateEndpoint(app,id,json.valueToTree(config));
                second.testEndpoint(app,id,json.createObjectNode());
                var controller = new com.lingye.server.admin.AdminCompatController(first);
                var conflict = assertThrows(com.lingye.server.RuleException.class, () -> controller.publish(app,id,
                    json.valueToTree(Map.of("expectedRevisionId",a.get("revisionId")))));
                assertEquals(409,conflict.status);
                assertEquals("PUBLISH_REVISION_CONFLICT",conflict.resolvedCode());
                assertEquals(a.get("revisionId"),second.getEndpoint(app,id).get("publishedRevisionId"));
                assertEquals(400,assertThrows(com.lingye.server.RuleException.class, () -> controller.publish(app,id,null)).status);
                var receipt = controller.publish(app,id,json.valueToTree(Map.of("expectedRevisionId",b.get("revisionId"))));
                assertEquals(b.get("revisionId"),receipt.get("publishedRevisionId"));
                assertEquals(b.get("revisionId"),second.getEndpoint(app,id).get("publishedRevisionId"));
                assertEquals(json.valueToTree(receipt.get("publishedContract")),json.valueToTree(second.getEndpoint(app,id).get("publishedContract")));
            }
        }
    }

}
