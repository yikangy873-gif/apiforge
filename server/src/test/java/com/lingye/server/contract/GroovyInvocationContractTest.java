package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class GroovyInvocationContractTest {
    final ObjectMapper json = new ObjectMapper();
    Platform platform(Path dir, AtomicInteger opened) {
        return platform(dir, opened, new com.lingye.server.transform.GroovyHttpClient.Settings(java.util.Set.of()));
    }
    Platform platform(Path dir, AtomicInteger opened, com.lingye.server.transform.GroovyHttpClient.Settings settings) {
        return new Platform(dir, req -> ConnectionTester.Probe.ok("16",16,true),new VersionRegistry(dir.resolve("versions.json")),(s,k,t)-> {
            opened.incrementAndGet();
            return new SqlSession() {
                public void begin(int t) {} public QueryResult execute(String sql,List<Object> values,int t,int max) { return new QueryResult(List.of("n"),List.of(List.of(7)), -1,true); }
                public void commit() {} public boolean rollback() { return true; } public void close() {}
            };
        }, null, com.lingye.server.datasource.BusinessExecutionSettings.configured(), settings);
    }
    String app(Platform p) { return (String)p.createApp(json.valueToTree(Map.of("name","http","code","http"))).get("id"); }
    ObjectNode endpoint(String method, String script) {
        return json.createObjectNode().put("name",method).put("path","/same").put("method",method).put("sql","").put("responseScript",script);
    }
    @Test void pureScriptsSupportFourMethodsAndPublishedSnapshotsWithoutDatasource(@TempDir Path dir) {
        var opened = new AtomicInteger();
        try(var p=platform(dir,opened)) {
            String app=app(p);
            for(String method:List.of("GET","POST","PUT","DELETE")) {
                var config=endpoint(method,"return [value: params.value, raw: request."+(method.equals("GET")?"query":"body")+".value, count: rows.size()]");
                config.set("params",json.valueToTree(List.of(Map.of("name","value","sourceKey","value","type","string","required",true))));
                String id=(String)p.createEndpoint(app,config).get("id");
                var tested=p.testEndpoint(app,id,json.valueToTree(Map.of("payload",Map.of("value","a\"b\\c"))));
                assertEquals("passed",tested.get("outcome"),tested.toString());
                assertEquals("not_applicable",tested.get("transactionStatus"));
                assertEquals(false,tested.get("rolledBack"));
                assertEquals(List.of(),tested.get("statements"));
                assertEquals(true,p.publish(app,id).get("ok"));
                var result=p.openHttp(method,"/api/open/http/same",method.equals("GET")?"{}":"{\"value\":\"live\"}",method.equals("GET")?"value=live":null,Map.of(),"fixture","fixture");
                assertEquals(200,result.status(),result.toString());
                assertEquals("live",json.valueToTree(result.body()).path("value").asString());
                assertEquals("live",json.valueToTree(result.body()).path("raw").asString());
            }
            assertEquals(0,opened.get());
        }
    }
    @Test void sqlRowsAndRequestAreAvailableTogether(@TempDir Path dir) {
        var opened=new AtomicInteger();
        try(var p=platform(dir,opened)) {
            String app=app(p);
            var source=json.valueToTree(ProofIsolationTest.source("test"));p.testConnection(source);
            String sourceId=(String)p.createSource(source).get("id");
            var config=endpoint("PUT","return [sql: rows.singleOrNull().n, input: request.body.name]").put("sql","SELECT 7 AS n").put("datasourceId",sourceId);
            String id=(String)p.createEndpoint(app,config).get("id");
            var tested=p.testEndpoint(app,id,json.valueToTree(Map.of("payload",Map.of("name","hello"))));
            assertEquals("passed",tested.get("outcome"),tested.toString());
            var preview=json.valueToTree(tested).path("responsePreview").path("body");
            assertEquals(7,preview.path("sql").asInt());assertEquals("hello",preview.path("input").asString());
            assertEquals(true,tested.get("rolledBack"));assertEquals(1,opened.get());
        }
    }
    @Test void outboundHttpRequiresExplicitTestConsentAndHistoricalTestDoesNotUnlockDraft(@TempDir Path dir) throws Exception {
        var calls = new AtomicInteger(); var opened = new AtomicInteger();
        var remote = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        String origin = "http://127.0.0.1:" + remote.getAddress().getPort();
        remote.createContext("/echo", exchange -> {
            calls.incrementAndGet();
            var payload = json.readTree(exchange.getRequestBody().readAllBytes());
            byte[] output = json.writeValueAsBytes(Map.of("received",payload,"method",exchange.getRequestMethod()));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200,output.length);exchange.getResponseBody().write(output);exchange.close();
        });remote.start();
        String app; String id;
        try (var p = platform(dir,opened,new com.lingye.server.transform.GroovyHttpClient.Settings(java.util.Set.of(origin)))) {
            app=app(p);
            String script="def converted = [id: params.id, name: request.body.name]; def result = http.request([method: 'PUT', url: '"+origin+"/echo', body: converted]); return [remote: result.body, ok: result.status == 200]";
            var config=endpoint("POST",script);
            config.set("params",json.valueToTree(List.of(Map.of("name","id","sourceKey","id","type","integer","required",true))));
            id=(String)p.createEndpoint(app,config).get("id");
            var input=json.createObjectNode(); input.putObject("payload").put("id",123).put("name","quote \" / 中文");
            var denied=p.testEndpoint(app,id,input);
            assertEquals("EXTERNAL_CALL_CONFIRMATION_REQUIRED",denied.get("code")); assertEquals(0,calls.get());
            assertEquals(false,p.publish(app,id).get("ok"));
            input.put("allowExternalCalls",true);
            var tested=p.testEndpoint(app,id,input);
            assertEquals("passed",tested.get("outcome"),tested.toString());assertEquals(true,tested.get("externalCallsPossible"));
            assertEquals("PUT",json.valueToTree(tested).path("responsePreview").path("body").path("remote").path("method").asString());
            assertEquals(1,calls.get()); assertEquals(true,p.publish(app,id).get("ok"));
            String revision=(String)p.getEndpoint(app,id).get("revisionId");
            var updated=json.valueToTree(p.getEndpoint(app,id)); ((ObjectNode)updated).put("responseScript","return [newDraft: true]");
            p.updateEndpoint(app,id,updated);
            var history=p.testRevision(app,id,revision,input);
            assertEquals("passed",history.get("outcome"),history.toString());assertEquals("not_applicable",history.get("transactionStatus"));
            assertNull(history.get("testedRevisionId")); assertEquals(false,p.getEndpoint(app,id).get("testCurrent"));
            var invoked=p.openHttp("POST","/api/open/http/same",json.writeValueAsString(input.path("payload")),null,Map.of(),"fixture","live");
            assertEquals(200,invoked.status(),invoked.toString());assertEquals(3,calls.get());assertEquals(0,opened.get());
        } finally {remote.stop(0);}
    }

    /** 工作台试跑会把未选数据源写成空串，并带上已保存的修订号。 */
    ObjectNode workbenchBody(String revisionId, String path) {
        ObjectNode body = json.createObjectNode();
        body.put("mode", "script");
        body.putObject("workflow");
        body.putNull("responseMapping");
        body.put("method", "POST");
        body.put("datasourceId", "");
        body.put("sql", "");
        body.putArray("params");
        body.putObject("payload");
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        body.put("responseEncoding", "legacy");
        body.put("responseShape", "rows");
        body.put("responseTemplate", "");
        body.put("responseScript", "return [ok: true]");
        body.put("successCode", "0000");
        body.put("successMessage", "成功");
        body.put("failureCode", "9999");
        body.put("failureMessage", "失败");
        body.put("pathMode", "prefixed");
        body.put("path", path);
        body.put("successHttpStatus", 200);
        body.put("transport", "https");
        body.put("allowExternalCalls", false);
        body.put("draft", false);
        body.put("revisionId", revisionId);
        return body;
    }

    @Test void blankDatasourceIdCountsAsSavedPureGroovyTest(@TempDir Path dir) {
        try (var p = platform(dir, new AtomicInteger())) {
            String app = app(p);
            var created = p.createEndpoint(app, endpoint("POST", "return [ok: true]").put("name", "ping").put("path", "/ping"));
            String id = (String) created.get("id");
            String revision = (String) created.get("revisionId");
            assertNull(created.get("datasourceId"));
            assertEquals("untested", created.get("testStatus"));

            var tested = p.testEndpoint(app, id, workbenchBody(revision, "/ping"));
            assertEquals("passed", tested.get("outcome"), tested.toString());
            assertEquals(false, tested.get("draft"));
            assertEquals(revision, tested.get("testedRevisionId"));

            var whitespace = workbenchBody(revision, "/ping");
            whitespace.put("datasourceId", "  ");
            var blank = p.testEndpoint(app, id, whitespace);
            assertEquals(false, blank.get("draft"), blank.toString());
            assertEquals(revision, blank.get("testedRevisionId"));

            var explicitNull = workbenchBody(revision, "/ping");
            explicitNull.putNull("datasourceId");
            var cleared = p.testEndpoint(app, id, explicitNull);
            assertEquals(false, cleared.get("draft"), cleared.toString());
            assertEquals(revision, cleared.get("testedRevisionId"));

            var saved = p.getEndpoint(app, id);
            assertEquals("passed", saved.get("testStatus"));
            assertEquals(revision, saved.get("testedRevisionId"));
            assertEquals(true, saved.get("testCurrent"));
            var published = p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", revision)));
            assertEquals(true, published.get("ok"), published.toString());
            assertEquals(revision, p.getEndpoint(app, id).get("publishedRevisionId"));
        }
    }

    @Test void changedSqlOrResponseScriptStaysDraftAndCannotPublish(@TempDir Path dir) {
        try (var p = platform(dir, new AtomicInteger())) {
            String app = app(p);
            var sqlCreated = p.createEndpoint(app, endpoint("POST", "return [ok: true]").put("name", "ping_sql").put("path", "/ping-sql"));
            String sqlId = (String) sqlCreated.get("id");
            String sqlRevision = (String) sqlCreated.get("revisionId");
            var sqlBody = workbenchBody(sqlRevision, "/ping-sql");
            sqlBody.put("sql", "SELECT 1 AS n");
            var sqlTest = p.testEndpoint(app, sqlId, sqlBody);
            assertEquals(true, sqlTest.get("draft"), sqlTest.toString());
            assertNull(sqlTest.get("testedRevisionId"));
            assertEquals("untested", p.getEndpoint(app, sqlId).get("testStatus"));
            assertNull(p.getEndpoint(app, sqlId).get("testedRevisionId"));
            assertEquals(false, p.publish(app, sqlId, json.valueToTree(Map.of("expectedRevisionId", sqlRevision))).get("ok"));

            var scriptCreated = p.createEndpoint(app, endpoint("POST", "return [ok: true]").put("name", "ping_script").put("path", "/ping-script"));
            String scriptId = (String) scriptCreated.get("id");
            String scriptRevision = (String) scriptCreated.get("revisionId");
            var scriptBody = workbenchBody(scriptRevision, "/ping-script");
            scriptBody.put("responseScript", "return [ok: false]");
            var scriptTest = p.testEndpoint(app, scriptId, scriptBody);
            assertEquals("passed", scriptTest.get("outcome"), scriptTest.toString());
            assertEquals(true, scriptTest.get("draft"));
            assertNull(scriptTest.get("testedRevisionId"));
            assertEquals("untested", p.getEndpoint(app, scriptId).get("testStatus"));
            assertNull(p.getEndpoint(app, scriptId).get("testedRevisionId"));
            assertEquals(false, p.publish(app, scriptId, json.valueToTree(Map.of("expectedRevisionId", scriptRevision))).get("ok"));
        }
    }

    @Test void emptyScriptCannotPassAndMissingParamsFailBeforeHttp(@TempDir Path dir) {
        try(var p=platform(dir,new AtomicInteger())) {
            String app=app(p);
            String id=(String)p.createEndpoint(app,endpoint("DELETE","")).get("id");
            assertEquals("failed",p.testEndpoint(app,id,json.createObjectNode()).get("outcome"));
            assertEquals(false,p.publish(app,id).get("ok"));
        }
    }

}
