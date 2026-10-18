package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class StructuredParamPgTest {
    final ObjectMapper mapper=new ObjectMapper();
    private Platform platform;
    private String app,id;
    private Map<String,Object> config;
    private static Map<String,Object> param(String name,String type,String itemType) {
        var result=new LinkedHashMap<String,Object>(Map.of("sourceKey",name,"name",name,"type",type,"required",true));
        if(itemType!=null)result.put("itemType",itemType);return result;
    }
    private JsonNode run(String sql,List<Map<String,Object>> params,Map<String,Object> payload,String encoding) {
        return mapper.valueToTree(platform.testEndpoint(app,id,mapper.valueToTree(Map.of("sql",sql,"params",params,"payload",payload,"responseEncoding",encoding))));
    }
    @Test void arraysJsonAndEncodingRemainTypedAndVersioned(@TempDir Path dir) throws Exception {
        try(var pg=new IsolatedPostgres(dir)) {
            try(var connection=pg.connection();var statement=connection.createStatement()) {
                statement.execute("CREATE TABLE items(id bigint PRIMARY KEY, label text)");
                statement.execute("INSERT INTO items VALUES(1,'one'),(2,'two'),(3,'three')");
            }
            platform=Platform.open(dir.resolve("app"));
            app=(String)platform.createApp(mapper.valueToTree(Map.of("name","typed","code","typed"))).get("id");
            var source=new LinkedHashMap<String,Object>(ProofIsolationTest.source("127.0.0.1"));
            source.put("port",pg.port);source.put("username","lingye");source.put("password","fixture-password");
            platform.testConnection(mapper.valueToTree(source));
            String sourceId=(String)platform.createSource(mapper.valueToTree(source)).get("id");
            config=new LinkedHashMap<>(Map.of("name","typed","path","/typed","method","POST","datasourceId",sourceId,"sql","SELECT 1 AS baseline","maxReturnRows",100,"maxAffectedRows",10));
            id=(String)platform.createEndpoint(app,mapper.valueToTree(config)).get("id");
            var scalarConfig=new LinkedHashMap<String,Object>(config);
            scalarConfig.put("name","scalar");scalarConfig.put("path","/scalar");
            scalarConfig.put("sql","SELECT :id::numeric AS id");scalarConfig.put("params",List.of(param("id","string",null)));
            String scalarId=(String)platform.createEndpoint(app,mapper.valueToTree(scalarConfig)).get("id");
            assertEquals("passed",platform.testEndpoint(app,scalarId,mapper.valueToTree(Map.of("payload",Map.of("id","7")))).get("outcome"));
            assertEquals(true,platform.publish(app,scalarId).get("ok"));
            assertEquals(7,mapper.valueToTree(Platform.open(dir.resolve("app")).openInvoke("POST","typed/scalar",mapper.valueToTree(Map.of("id","7")))).path("rows").get(0).path("id").asInt());
            var ids=param("ids","array","integer");
            String filter="SELECT id FROM items WHERE id = ANY(:ids::bigint[]) ORDER BY id";
            JsonNode filtered=run(filter,List.of(ids),Map.of("ids",List.of(1,2)),"structured");
            assertEquals("passed",filtered.path("outcome").asString(),filtered.toString());
            assertEquals(2,filtered.path("result").path("rowCount").asInt());
            for(var integral:List.of(new java.math.BigDecimal("1.0"),new java.math.BigDecimal("1e0")))
                assertEquals("passed",run(filter,List.of(ids),Map.of("ids",List.of(integral)),"structured").path("outcome").asString());
            JsonNode overflow=run(filter,List.of(ids),Map.of("ids",List.of(new java.math.BigInteger("9223372036854775808"))),"structured");
            assertEquals("failed",overflow.path("outcome").asString());
            assertEquals("ids",overflow.path("field").asString());
            assertEquals(0,run(filter,List.of(ids),Map.of("ids",List.of()),"structured").path("result").path("rowCount").asInt());
            for(Object bad:List.of(List.of(1,"2"),List.of(List.of(1)),java.util.Arrays.asList(1,null))) {
                assertEquals("failed",run(filter,List.of(ids),Map.of("ids",bad),"structured").path("outcome").asString());
            }
            assertEquals("failed",run(filter,List.of(ids),Map.of("ids",java.util.Collections.nCopies(10001,1)),"structured").path("outcome").asString());
            for (var row:List.of(
                    List.of("number","numeric[]",List.of(1.5,2.5)),
                    List.of("string","text[]",List.of("one","'); DROP TABLE items; --")),
                    List.of("boolean","boolean[]",List.of(true,false)))) {
                JsonNode typed=run("SELECT :values::"+row.get(1)+" AS values",List.of(param("values","array",(String)row.get(0))),Map.of("values",row.get(2)),"structured");
                assertEquals("passed",typed.path("outcome").asString(),typed.toString());
                assertEquals(2,typed.path("result").path("rows").get(0).path("values").size());
            }
            JsonNode json=run("SELECT :doc::json AS document",List.of(param("doc","json",null)),Map.of("doc",List.of(Map.of("nested",List.of(1,2)))),"structured");
            assertTrue(json.path("result").path("rows").get(0).path("document").isArray());
            JsonNode huge=run("SELECT :doc::json AS document",List.of(param("doc","json",null)),Map.of("doc",Map.of("data","x".repeat(270000))),"structured");
            assertEquals("failed",huge.path("outcome").asString());
            assertEquals("doc",huge.path("field").asString());
            String sql="SELECT :doc::jsonb AS document, :ids::bigint[] AS ids";
            var doc=param("doc","jsonb",null);
            var document=Map.of("nested",Map.of("x",List.of(1,true,"'); DROP TABLE items; --")));
            var payload=Map.<String,Object>of("doc",document,"ids",List.of(1,2));
            JsonNode structured=run(sql,List.of(doc,ids),payload,"structured");
            assertEquals("passed",structured.path("outcome").asString(),structured.toString());
            assertTrue(structured.path("result").path("rows").get(0).path("document").isObject());
            assertTrue(structured.path("result").path("rows").get(0).path("ids").isArray());
            assertEquals("object",structured.path("result").path("columns").get(0).path("jsonType").asString());
            assertEquals("array",structured.path("result").path("columns").get(1).path("jsonType").asString());
            JsonNode legacy=run(sql,List.of(doc,ids),payload,"legacy");
            assertTrue(legacy.path("result").path("rows").get(0).path("document").isString());
            assertTrue(legacy.path("result").path("rows").get(0).path("ids").isString());
            config.put("sql",sql);config.put("params",List.of(doc,ids));config.put("responseEncoding","structured");
            platform.updateEndpoint(app,id,((tools.jackson.databind.node.ObjectNode)mapper.valueToTree(config)).put("rowVersion", ((Number)platform.getEndpoint(app,id).get("rowVersion")).longValue()));
            assertEquals("passed",platform.testEndpoint(app,id,mapper.valueToTree(Map.of("payload",payload))).get("outcome"));
            assertEquals(true,platform.publish(app,id).get("ok"));
            config.put("responseEncoding","legacy");
            platform.updateEndpoint(app,id,((tools.jackson.databind.node.ObjectNode)mapper.valueToTree(config)).put("rowVersion", ((Number)platform.getEndpoint(app,id).get("rowVersion")).longValue()));
            assertEquals(false,platform.publish(app,id).get("ok"));
            Platform restarted=Platform.open(dir.resolve("app"));
            JsonNode online=mapper.valueToTree(restarted.openInvoke("POST","typed/typed",mapper.valueToTree(payload)));
            assertTrue(online.path("rows").get(0).path("document").isObject());
            var mismatch=mapper.valueToTree(platform.analyzeSql(mapper.valueToTree(Map.of("sql",filter.replace("bigint[]","text[]"),"params",List.of(ids)))));
            assertEquals("invalid",mismatch.path("status").asString());
            var parentheses=mapper.valueToTree(platform.analyzeSql(mapper.valueToTree(Map.of("sql","SELECT (:ids)::text[] AS ids","params",List.of(ids)))));
            assertEquals("invalid",parentheses.path("status").asString());
            assertTrue(mismatch.path("diagnostics").get(0).path("message").asString().contains("ids"));
            assertEquals("failed",run(filter.replace("bigint[]","text[]"),List.of(ids),Map.of("ids",List.of(1)),"structured").path("outcome").asString());
            config.put("method","GET");
            assertThrows(RuleException.class,()->platform.updateEndpoint(app,id,((tools.jackson.databind.node.ObjectNode)mapper.valueToTree(config)).put("rowVersion", ((Number)platform.getEndpoint(app,id).get("rowVersion")).longValue())));
            try(var connection=pg.connection();var statement=connection.createStatement();var rows=statement.executeQuery("SELECT count(*) FROM items")) {rows.next();assertEquals(3,rows.getInt(1));}
        }
    }
}
