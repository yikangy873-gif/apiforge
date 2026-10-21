package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowContextBudgetTest {
    final ObjectMapper json=new ObjectMapper();
    long acquisitionMillis; int begins, queries, closes; List<Object> lastBindings=List.of();
    Platform platform; String app, endpoint;
    void setup(Path dir,Object mapping) {
        platform=new Platform(dir,r->ConnectionTester.Probe.ok("16",16,true),new VersionRegistry(dir.resolve("versions.json")),(source,secrets,timeout)->{
            try {Thread.sleep(acquisitionMillis);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}
            return new SqlSession(){
                public void begin(int t){begins++;}public void commit(){}public boolean rollback(){return true;}public void close(){closes++;}
                public QueryResult execute(String sql,List<Object> params,int t,int max){queries++;lastBindings=new ArrayList<>(params);return new QueryResult(List.of("id"),List.of(List.of(1)),-1,true);}
            };
        });
        var source=json.valueToTree(Map.of("name","source","host","localhost","port",5432,"database","postgres","schema","public","username","test","password","fixture"));
        platform.testConnection(source);String ds=(String)platform.createSource(source).get("id");
        app=(String)platform.createApp(json.valueToTree(Map.of("name","ctx","code","ctx"))).get("id");
        endpoint=(String)platform.createEndpoint(app,json.valueToTree(Map.of("name","flow","path","/flow","mode","workflow","datasourceId",ds,"timeoutSec",1,"workflow",Map.of("steps",List.of(Map.of("name","query","sql","SELECT 1 AS id"))),"responseMapping",mapping))).get("id");
    }
    @Test void testAndHttpInvocationExposeContextWithSameResponseRequestId(@TempDir Path dir)throws Exception {
        setup(dir,Map.of("requestId",Map.of("ref","/context/requestId"),"method",Map.of("ref","/context/method"),"path",Map.of("ref","/context/path"),"serverTime",Map.of("ref","/context/serverTime")));
        try {
            var test=platform.testEndpoint(app,endpoint,json.createObjectNode());assertEquals("passed",test.get("outcome"));
            var preview=json.valueToTree(test).path("responsePreview").path("body");assertFalse(preview.path("requestId").asString().isBlank());assertEquals("POST",preview.path("method").asString());
            assertEquals(true,platform.publish(app,endpoint).get("ok"));
            var server=new TestServer(platform);int port=server.start(0);
            try {var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/open/ctx/flow")).POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type","application/json").build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),response.body());var result=json.readTree(response.body());
                assertEquals(response.headers().firstValue("X-Request-Id").orElseThrow(),result.path("requestId").asString());assertEquals("/api/open/ctx/flow",result.path("path").asString());java.time.Instant.parse(result.path("serverTime").asString());
            }finally{server.stop();}
        }finally{platform.close();}
    }
    @Test void postQueryBindingsUseTheirDeclaredTypes(@TempDir Path dir)throws Exception {
        setup(dir,Map.of("ref","/steps/query/data"));
        try {
            var config=json.valueToTree(platform.getEndpoint(app,endpoint));
            ((tools.jackson.databind.node.ObjectNode)config).set("workflow",json.readTree("""
              {"steps":[{"name":"query","sql":"SELECT :id AS id","params":[{"name":"id","type":"integer","required":true}],"bindings":{"id":{"ref":"/request/query/id"}}}]}
              """));
            platform.updateEndpoint(app,endpoint,config);
            assertEquals("passed",platform.testEndpoint(app,endpoint,json.valueToTree(Map.of("query",Map.of("id",42)))).get("outcome"));
            assertEquals(true,platform.publish(app,endpoint).get("ok"));
            var server=new TestServer(platform);int port=server.start(0);
            try {
                var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/open/ctx/flow?id=42&accessToken=query-secret")).POST(HttpRequest.BodyPublishers.ofString("{\"note\":\"keep\",\"apiToken\":\"body-secret\"}")).header("Content-Type","application/json").build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),response.body());
                assertEquals(42,((Number)lastBindings.getFirst()).intValue());
                var row=json.valueToTree(platform.listCallLogs(app,endpoint,null,"20","0").get("items")).get(0);
                assertEquals("keep",row.path("requestParams").path("body").path("note").asString());
                assertEquals("***",row.path("requestParams").path("body").path("apiToken").asString());
                assertEquals(42,row.path("requestParams").path("query").path("id").asInt());
                assertEquals("***",row.path("requestParams").path("query").path("accessToken").asString());
                String raw=java.nio.file.Files.readString(dir.resolve("open-calls.jsonl"));
                assertFalse(raw.contains("body-secret"));
                assertFalse(raw.contains("query-secret"));
            }finally{server.stop();}
        }finally{platform.close();}
    }
    @Test void formalErrorsPreserveBusinessCodeAndTimeoutStatus(@TempDir Path dir) {
        setup(dir,Map.of("literal","ok"));
        try {
            var config=json.valueToTree(platform.getEndpoint(app,endpoint));
            ((tools.jackson.databind.node.ObjectNode)config).set("workflow",json.readTree("""
              {"steps":[{"name":"allowed","type":"assert","condition":{"op":"eq","left":{"ref":"/request/body/allowed"},"right":{"literal":true}},"errorCode":"ORDER_BLOCKED","errorMessage":"Not allowed"}]}
              """));
            platform.updateEndpoint(app,endpoint,config);
            assertEquals("passed",platform.testEndpoint(app,endpoint,json.valueToTree(Map.of("payload",Map.of("allowed",true)))).get("outcome"));
            assertEquals(true,platform.publish(app,endpoint).get("ok"));
            var business=assertThrows(com.lingye.server.RuleException.class,()->platform.openInvoke("POST","ctx/flow",json.valueToTree(Map.of("allowed",false))));assertEquals("ORDER_BLOCKED",business.resolvedCode());
            var request=(jakarta.servlet.http.HttpServletRequest)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{jakarta.servlet.http.HttpServletRequest.class},(proxy,method,args)->switch(method.getName()) {
                case "getRequestURI"->"/api/open/ctx/flow";case "getMethod"->"POST";case "getHeaderNames"->Collections.emptyEnumeration();case "getAttribute"->"boot-request";default->null;
            });
            var controller=new com.lingye.server.openapi.OpenInvokeController(platform);
            var bootError=controller.invoke(request,json.valueToTree(Map.of("allowed",false)));assertEquals("ORDER_BLOCKED",json.valueToTree(bootError.getBody()).path("code").asString());
            acquisitionMillis=1100;
            var timeout=assertThrows(com.lingye.server.RuleException.class,()->platform.openInvoke("POST","ctx/flow",json.valueToTree(Map.of("allowed",true))));assertEquals(504,timeout.status);assertEquals("TIMEOUT",timeout.resolvedCode());
        }finally{platform.close();}
    }
    @Test void connectionAcquisitionConsumesTheSameDeadline(@TempDir Path dir) {
        setup(dir,Map.of("literal","ok"));acquisitionMillis=1100;
        try {var result=platform.testEndpoint(app,endpoint,json.createObjectNode());assertEquals("failed",result.get("outcome"));assertEquals(0,begins);assertEquals(0,queries);assertEquals(1,closes);}finally{platform.close();}
    }
}
