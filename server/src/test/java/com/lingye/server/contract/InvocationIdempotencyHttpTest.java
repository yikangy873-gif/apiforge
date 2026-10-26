package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.*;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;

class InvocationIdempotencyHttpTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void mainAndBootShareAdmissionAndPreserveWireResponses(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("catalog");
        try (var pg = new IsolatedPostgres(dir.resolve("pg"));
             var p = Platform.open(data);
             var server = new TestServer(p);
             var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            try (var connection = pg.connection(); var sql = connection.createStatement()) {
                sql.execute("CREATE TABLE idem_counter(id integer PRIMARY KEY,n integer); INSERT INTO idem_counter VALUES (1,0)");
            }
            var source = json.valueToTree(Map.of("name","fixture","host","127.0.0.1","port",pg.port,
                    "database","postgres","schema","public","username","lingye","password","fixture-password"));
            assertEquals(true, p.testConnection(source).get("ok"));
            String sourceId = (String)p.createSource(source).get("id");
            String app = (String)p.createApp(json.valueToTree(Map.of("name","idempotency","code","idem"))).get("id");
            for (String method : java.util.List.of("POST","PUT","DELETE")) {
                String path = "/idem-" + method.toLowerCase();
                var config = json.createObjectNode().put("name",method).put("method",method).put("path",path)
                        .put("pathMode", method.equals("POST") ? "prefixed" : "custom").put("datasourceId",sourceId)
                        .put("sql","UPDATE idem_counter SET n=n+1 WHERE id=1; SELECT n FROM idem_counter WHERE id=1");
                config.putArray("params");
                String id = (String)p.createEndpoint(app,config).get("id");
                var tested = p.testEndpoint(app,id,json.createObjectNode());
                assertEquals("passed",tested.get("outcome"),tested.toString());
                assertEquals(true,p.publish(app,id).get("ok"));
            }
            int mainPort = server.start(0);
            try (var boot = SpringApplication.run(LingyeApplication.class,
                    "--server.port=0","--server.address=127.0.0.1","--spring.main.banner-mode=off",
                    "--lingye.data="+data,"--spring.flyway.enabled=false",
                    "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")) {
                int bootPort = ((WebServerApplicationContext)boot).getWebServer().getPort();
                for (String method : java.util.List.of("POST","PUT","DELETE")) {
                    String path = (method.equals("POST")?"/api/open/idem":"")+"/idem-"+method.toLowerCase();
                    String key = "http-"+method+"-00001";
                    var first = http.send(request(mainPort,method,path,key,"{}").build(),HttpResponse.BodyHandlers.ofString());
                    var replay = http.send(request(bootPort,method,path,key,"{}").build(),HttpResponse.BodyHandlers.ofString());
                    assertEquals(200,first.statusCode(),first.body());
                    assertEquals(first.statusCode(),replay.statusCode(),replay.body());
                    assertEquals(first.body(),replay.body());
                    var conflict = http.send(request(bootPort,method,path,key,"{\"different\":true}").build(),HttpResponse.BodyHandlers.ofString());
                    assertEquals(409,conflict.statusCode(),conflict.body());
                    for(int port : new int[]{mainPort,bootPort}) {
                        var duplicate = http.send(request(port,method,path,"duplicate-0001","{}")
                                .header("Idempotency-Key","duplicate-0002").build(),HttpResponse.BodyHandlers.ofString());
                        assertEquals(400,duplicate.statusCode(),duplicate.body());
                        var status = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/admin/invocations/status"))
                                .header("Content-Type","application/json").timeout(Duration.ofSeconds(5))
                                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("method",method,"path",path,"key",key))))
                                .build(),HttpResponse.BodyHandlers.ofString());
                        assertEquals(200,status.statusCode(),status.body());
                        var body = json.readTree(status.body());
                        assertEquals("completed",body.path("state").asString(),status.body());
                        assertEquals(body.path("completedAt").asLong()+24L*3_600_000,body.path("expiresAt").asLong(),status.body());
                        assertFalse(body.has("responseBody"));
                    }
                }
                var capacity = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+bootPort+"/api/admin/infra/idempotency"))
                        .timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(200,capacity.statusCode(),capacity.body());
                var usage = json.readTree(capacity.body());
                assertTrue(usage.path("initialized").asBoolean(),capacity.body());
                assertEquals(3,usage.path("records").asInt(),capacity.body());
                assertEquals(0,usage.path("unknownRecords").asInt(),capacity.body());
                assertEquals(24,usage.path("retentionHours").asInt(),capacity.body());
                assertTrue(usage.path("purge").isObject(),capacity.body());
                assertTrue(usage.path("configMatchesStore").asBoolean(),capacity.body());
                assertTrue(usage.path("keyedCallsAccepted").asBoolean(),capacity.body());
                // Raised through one entry, the other entry sees the new stored capacity without a restart.
                long raisedBytes=usage.path("maxStoredBytes").asLong()*2;
                var raise = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+bootPort+"/api/admin/infra/idempotency/capacity"))
                        .header("Content-Type","application/json").timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("maxRecords",usage.path("maxRecords").asInt()+5,
                                "maxStoredBytes",raisedBytes,"maxResponseBytes",usage.path("maxResponseBytes").asInt())))).build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(200,raise.statusCode(),raise.body());
                assertEquals(usage.path("maxRecords").asInt(),json.readTree(raise.body()).path("previous").path("maxRecords").asInt(),raise.body());
                var after = json.readTree(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+mainPort+"/api/admin/infra/idempotency"))
                        .timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofString()).body());
                assertEquals(raisedBytes,after.path("maxStoredBytes").asLong(),after.toString());
                assertFalse(after.path("configMatchesStore").asBoolean(),after.toString());
                assertEquals(usage.path("maxStoredBytes").asLong(),after.path("configured").path("maxStoredBytes").asLong(),after.toString());
                var settled = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+mainPort+"/api/admin/invocations/resolve"))
                        .header("Content-Type","application/json").timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("method","POST","path","/api/open/idem/idem-post",
                                "key","http-POST-00001","createdAt",1L,"resolution","not_executed")))).build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(409,settled.statusCode(),settled.body());
                assertEquals("IDEMPOTENCY_NOT_UNKNOWN",json.readTree(settled.body()).path("code").asString(),settled.body());
                try(var connection=pg.connection();var sql=connection.createStatement();var rows=sql.executeQuery("SELECT n FROM idem_counter WHERE id=1")) {
                    assertTrue(rows.next());assertEquals(3,rows.getInt(1),"Retries must not repeat writes");
                }
            }
        }
    }

    private HttpRequest.Builder request(int port,String method,String path,String key,String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type","application/json").header("Idempotency-Key",key)
                .method(method,HttpRequest.BodyPublishers.ofString(body));
    }
}
