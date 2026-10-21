package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class GetTransportContractTest {
    @Test void queryDecodedExactlyOnceAndExplicitNullTestRejected(@TempDir Path dir) throws Exception {
        var mapper=new ObjectMapper();
        var p=new Platform(dir,req->ConnectionTester.Probe.ok("16",16,true),new VersionRegistry(dir.resolve("versions.json")),(source,secrets,timeout)->new SqlSession(){
            public void begin(int timeout){} public QueryResult execute(String sql,List<Object> params,int timeout,int maxRows){return new QueryResult(List.of("text"),List.of(params),-1,true);}
            public void commit(){} public boolean rollback(){return true;} public void close(){}
        });
        String app=(String)p.createApp(mapper.valueToTree(Map.of("name","get","code","get"))).get("id");
        p.testConnection(mapper.valueToTree(ProofIsolationTest.source("test")));
        String source=(String)p.createSource(mapper.valueToTree(ProofIsolationTest.source("test"))).get("id");
        String id=(String)p.createEndpoint(app,mapper.valueToTree(Map.of("name","get","path","/get","method","GET","datasourceId",source,"sql","SELECT :text AS text","params",List.of(Map.of("sourceKey","text","name","text","type","string","required",true,"nullable",true))))).get("id");
        assertEquals("passed",p.testEndpoint(app,id,mapper.valueToTree(Map.of("payload",Map.of("text","test")))).get("outcome"));
        assertEquals(true,p.publish(app,id).get("ok"));
        var server=new TestServer(p);int port=server.start(0);
        try {
            for(String expected:List.of("A&B", "+ % 中文", "%2B")) {
                var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/open/get/get?text="+URLEncoder.encode(expected,StandardCharsets.UTF_8))).GET().build();
                var response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),response.body());
                assertEquals(expected,mapper.readTree(response.body()).path("rows").get(0).path("text").asString());
            }
            var nil=mapper.createObjectNode();nil.putObject("payload").putNull("text");
            var result=p.testEndpoint(app,id,nil);
            assertEquals("failed",result.get("outcome"));assertEquals("text",result.get("field"));
        } finally {server.stop();}
    }
}
