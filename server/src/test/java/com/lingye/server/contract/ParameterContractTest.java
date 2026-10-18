package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ParameterContractTest {
    final ObjectMapper mapper=new ObjectMapper();
    List<Object> bound=new ArrayList<>();
    private Platform platform(Path dir) {
        return new Platform(dir, req->ConnectionTester.Probe.ok("16",16,true),new VersionRegistry(dir.resolve("versions.json")),(source,secrets,timeout)->new SqlSession(){
            public void begin(int timeout) {}
            public QueryResult execute(String sql,List<Object> params,int timeout,int maxRows){bound=new ArrayList<>(params);return new QueryResult(List.of("n"),List.of(List.of(1)),-1,true);}
            public void commit(){} public boolean rollback(){return true;} public void close(){}
        });
    }
    private Map<String,Object> config(List<Map<String,Object>> params,String sourceId){
        return new LinkedHashMap<>(Map.of("name","params","path","/params","datasourceId",sourceId,"method","POST","params",params,"sql","SELECT :limit AS n, :enabled AS enabled"));
    }
    @Test void defaultsPersistAndOnlyApplyToMissingKeys(@TempDir Path dir){
        Platform p=platform(dir);
        String app=(String)p.createApp(mapper.valueToTree(Map.of("name","p","code","p"))).get("id");
        p.testConnection(mapper.valueToTree(ProofIsolationTest.source("test")));
        String source=(String)p.createSource(mapper.valueToTree(ProofIsolationTest.source("test"))).get("id");
        var limit=new LinkedHashMap<String,Object>(Map.of("sourceKey","limit","name","limit","type","integer","required",false,"nullable",false,"hasDefault",true,"defaultValue",0,"description","max items","exampleValue",7));
        var enabled=new LinkedHashMap<String,Object>(Map.of("sourceKey","enabled","name","enabled","type","boolean","required",false,"nullable",false,"hasDefault",true,"defaultValue",false,"exampleValue",true));
        var created=p.createEndpoint(app,mapper.valueToTree(config(List.of(limit,enabled),source)));
        String id=(String)created.get("id");
        JsonNode saved=mapper.valueToTree(created);
        assertTrue(saved.path("params").get(0).path("hasDefault").asBoolean());
        assertEquals("max items",saved.path("params").get(0).path("description").asString());
        assertEquals("passed",p.testEndpoint(app,id,mapper.createObjectNode()).get("outcome"));
        assertEquals(List.of(java.math.BigInteger.ZERO,false),bound);
        assertEquals(true,p.publish(app,id).get("ok"));
        Platform restarted=platform(dir);
        JsonNode loaded=mapper.valueToTree(restarted.getEndpoint(app,id));
        assertEquals(saved.path("params"),loaded.path("params"));
        restarted.openInvoke("POST","p/params",mapper.createObjectNode());
        assertEquals(List.of(java.math.BigInteger.ZERO,false),bound);
        var nullPayload=new LinkedHashMap<String,Object>();nullPayload.put("limit",null);
        assertEquals("failed",restarted.testEndpoint(app,id,mapper.valueToTree(Map.of("payload",nullPayload))).get("outcome"));
        assertEquals("failed",restarted.testEndpoint(app,id,mapper.valueToTree(Map.of("payload",Map.of("limit","bad")))).get("outcome"));
        String revision=(String)created.get("revisionId");
        limit.put("defaultValue",9);
        restarted.updateEndpoint(app,id,((tools.jackson.databind.node.ObjectNode)mapper.valueToTree(config(List.of(limit,enabled),source))).put("rowVersion",loaded.path("rowVersion").asLong()));
        restarted.rollback(app,id,mapper.valueToTree(Map.of("revisionId",revision,"rowVersion",restarted.getEndpoint(app,id).get("rowVersion"))));
        assertEquals(0,mapper.valueToTree(restarted.getEndpoint(app,id)).path("params").get(0).path("defaultValue").asInt());
    }
    @Test void invalidDefaultAndContradictoryDefinitionsFailBeforeSave(@TempDir Path dir){
        Platform p=platform(dir);
        String app=(String)p.createApp(mapper.valueToTree(Map.of("name","p","code","p"))).get("id");
        for(var param:List.of(
                Map.of("sourceKey","n","name","n","type","integer","required",true,"hasDefault",true,"defaultValue",1),
                Map.of("sourceKey","n","name","n","type","integer","required",false,"nullable",false),
                Map.of("sourceKey","n","name","n","type","integer","required",false,"hasDefault",true,"defaultValue","wrong"))){
            var config=new LinkedHashMap<String,Object>(Map.of("name","p","path","/p","sql","SELECT :n AS n","params",List.of(param)));
            assertThrows(RuleException.class,()->p.createEndpoint(app,mapper.valueToTree(config)));
        }
    }
    @Test void saveValidatesAsciiNamesAndMissingSqlDeclarations(@TempDir Path dir) {
        Platform p=platform(dir);
        String app=(String)p.createApp(mapper.valueToTree(Map.of("name","p","code","p"))).get("id");
        String longName="a".repeat(63);
        var param=Map.of("sourceKey",longName,"name",longName,"type","integer","required",false);
        assertDoesNotThrow(()->p.createEndpoint(app,mapper.valueToTree(Map.of("name","long","path","/long","sql","SELECT :"+longName+" AS n","params",List.of(param)))));
        for(String bad:List.of("bad-name","1bad","参数","a".repeat(64))) {
            assertThrows(RuleException.class,()->p.createEndpoint(app,mapper.valueToTree(Map.of("name","bad","path","/bad","sql","SELECT 1 AS n","params",List.of(Map.of("sourceKey",bad,"name",bad,"type","integer"))))));
        }
        assertThrows(RuleException.class,()->p.createEndpoint(app,mapper.valueToTree(Map.of("name","missing","path","/missing","sql","SELECT :missing AS n","params",List.of()))));
    }

}
