package com.lingye.server.contract;

import com.lingye.server.support.TestServer;import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.*;
import java.nio.file.Path;
import java.net.*;
import java.net.http.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class WorkflowIntegrationTest {
 final ObjectMapper json=new ObjectMapper(); int port;
 JsonNode call(String method,String path,Object body,int status)throws Exception{
  if ("POST".equals(method) && path.endsWith("/publish") && body instanceof Map<?, ?> map && map.isEmpty()) {
      body = Map.of("expectedRevisionId", call("GET", path.substring(0, path.length() - 8), null, 200).path("revisionId").asString());
  }
  var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Content-Type","application/json").header("X-Tenant","tenant-a").header("X-Secret","hidden");
  b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
  var r=HttpClient.newHttpClient().send(b.build(),HttpResponse.BodyHandlers.ofString()); assertEquals(status,r.statusCode(),r.body());return r.body().isBlank()?json.createObjectNode():json.readTree(r.body());
 }
 @Test void frozenAssetsSurviveChangesAndRestart(@TempDir Path dir)throws Exception{
 try(var pg=new IsolatedPostgres(dir)){
  Path data=dir.resolve("app");String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres";var platform=Platform.openPostgres(data,url,"lingye","fixture-password");var server=new TestServer(platform);port=server.start(0);
  try{
   var source=Map.of("name","wf","dbType","postgresql","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password");
   call("POST","/api/datasources/test-connection",source,200);String ds=call("POST","/api/datasources",source,200).path("id").asString();
   String app=call("POST","/api/apps",Map.of("name","wf","code","wf"),200).path("id").asString();String base="/api/apps/"+app;
   var asset=call("POST",base+"/sql-assets",Map.of("name","lookup","code","lookup","datasourceId",ds,"sql","SELECT 1 AS value","params",List.of()),200);
   assertTrue(call("GET","/api/datasources/"+ds+"/references",null,200).toString().contains(asset.path("id").asString()));
   var workflow=Map.of("schemaVersion",1,"steps",List.of(Map.of("name","lookup","type","sql","sqlAssetCode","lookup","sqlRevision",1,"output","one")));
   var config=new LinkedHashMap<String,Object>(Map.of("name","flow","path","/flow","method","POST","datasourceId",ds,"mode","workflow","workflow",workflow,"responseMapping",Map.of("value",Map.of("ref","/steps/lookup/data/value"))));
   String id=call("POST",base+"/endpoints",config,200).path("id").asString();String endpoint=base+"/endpoints/"+id;
   var fullTest=new LinkedHashMap<String,Object>(config);fullTest.put("payload",Map.of());
   fullTest.put("workflow",json.readTree("{\"schemaVersion\":1,\"steps\":[{\"type\":\"sql\",\"name\":\"lookup\",\"sqlAssetCode\":\"lookup\",\"sqlRevision\":1,\"output\":\"one\"}]}"));
   var tested=call("POST",endpoint+"/test",fullTest,200);
   assertEquals("passed",tested.path("outcome").asString());assertFalse(tested.path("draft").asBoolean(),"JSON object key order cannot invalidate a saved workflow test");
   assertTrue(call("POST",endpoint+"/publish",Map.of(),200).path("ok").asBoolean());
   call("PUT",base+"/sql-assets/"+asset.path("id").asString(),Map.of("name","lookup","rowVersion",1,"datasourceId",ds,"sql","SELECT 2 AS value","params",List.of()),200);
   assertEquals(1,call("POST","/api/open/wf/flow",Map.of(),200).path("value").asInt());
   call("DELETE",base+"/sql-assets/"+asset.path("id").asString(),null,409);
   var getConfig=json.readTree("""
    {"name":"getflow","path":"/getflow","method":"GET","mode":"workflow","responseEncoding":"structured","workflow":{"schemaVersion":1,"allowedHeaders":["x-tenant"],"steps":[{"name":"q","sql":"SELECT :id AS id","params":[{"name":"id","type":"integer","required":true}],"bindings":{"id":{"ref":"/request/query/customer"}},"output":"one"}]},"responseMapping":{"id":{"ref":"/steps/q/data/id"},"tenant":{"ref":"/request/headers/x-tenant"},"secret":{"ref":"/request/headers/x-secret","default":"absent"}}}
    """);((tools.jackson.databind.node.ObjectNode)getConfig).put("datasourceId",ds);
   String getId=call("POST",base+"/endpoints",getConfig,200).path("id").asString();String getPath=base+"/endpoints/"+getId;
   assertEquals("passed",call("POST",getPath+"/test",Map.of("query",Map.of("customer","42"),"headers",Map.of("x-tenant","tenant-a")),200).path("outcome").asString());
   assertTrue(call("POST",getPath+"/publish",Map.of(),200).path("ok").asBoolean());
   var getResult=call("GET","/api/open/wf/getflow?customer=42",null,200);assertEquals(42,getResult.path("id").asInt());assertEquals("tenant-a",getResult.path("tenant").asString());assertEquals("absent",getResult.path("secret").asString());
   try(var c=pg.connection();var st=c.createStatement()){st.execute("CREATE TABLE workflow_writes(id integer)");}
   var writeConfig=json.readTree("""
    {"name":"writeflow","path":"/writeflow","mode":"workflow","workflow":{"schemaVersion":1,"steps":[{"name":"write","sql":"INSERT INTO workflow_writes(id) VALUES (1)","output":"none"}]},"responseMapping":{"ref":"/request/body/result"}}
    """);((tools.jackson.databind.node.ObjectNode)writeConfig).put("datasourceId",ds);
   String writeId=call("POST",base+"/endpoints",writeConfig,200).path("id").asString();String writePath=base+"/endpoints/"+writeId;
   assertEquals("passed",call("POST",writePath+"/test",Map.of("payload",Map.of("result","ok")),200).path("outcome").asString());
   assertTrue(call("POST",writePath+"/publish",Map.of(),200).path("ok").asBoolean());
   call("POST","/api/open/wf/writeflow",Map.of(),400);
   try(var c=pg.connection();var st=c.createStatement();var rs=st.executeQuery("SELECT count(*) FROM workflow_writes")){rs.next();assertEquals(0,rs.getInt(1));}
   var timeoutConfig=json.readTree("""
    {"name":"timeoutflow","path":"/timeoutflow","mode":"workflow","timeoutSec":1,"workflow":{"steps":[{"name":"write","sql":"INSERT INTO workflow_writes(id) VALUES (2)","output":"none"},{"name":"wait","sql":"SELECT pg_sleep(CAST(:seconds AS double precision)) AS waited","params":[{"name":"seconds","type":"number","required":true}],"output":"none"}]},"responseMapping":{"literal":"ok"}}
    """);((tools.jackson.databind.node.ObjectNode)timeoutConfig).put("datasourceId",ds);
   String timeoutId=call("POST",base+"/endpoints",timeoutConfig,200).path("id").asString();String timeoutPath=base+"/endpoints/"+timeoutId;
   assertEquals("passed",call("POST",timeoutPath+"/test",Map.of("payload",Map.of("seconds",0)),200).path("outcome").asString());
   assertTrue(call("POST",timeoutPath+"/publish",Map.of(),200).path("ok").asBoolean());
   var timedOut=call("POST","/api/open/wf/timeoutflow",Map.of("seconds",2),504);assertEquals("TIMEOUT",timedOut.path("code").asString());
   var timeoutTest=call("POST",timeoutPath+"/test",Map.of("payload",Map.of("seconds",2)),200);assertEquals("TIMEOUT",timeoutTest.path("code").asString());assertTrue(timeoutTest.path("rolledBack").asBoolean());assertEquals(504,timeoutTest.path("responsePreview").path("status").asInt());
   try(var c=pg.connection();var st=c.createStatement();var rs=st.executeQuery("SELECT count(*) FROM workflow_writes")){rs.next();assertEquals(0,rs.getInt(1));}
   config.put("responseMapping",Map.of("changed",Map.of("literal",true)));config.put("rowVersion",call("GET",endpoint,null,200).path("rowVersion").asLong());call("PUT",endpoint,config,200);
   assertFalse(call("POST",endpoint+"/publish",Map.of(),200).path("ok").asBoolean());
   server.stop();platform.close();platform=Platform.openPostgres(data,url,"lingye","fixture-password");server=new TestServer(platform);port=server.start(0);
   assertEquals(1,call("POST","/api/open/wf/flow",Map.of(),200).path("value").asInt());
   try(var c=pg.connection();var st=c.createStatement();var rs=st.executeQuery("SELECT count(*) FROM ly_sql_asset_revision")){rs.next();assertEquals(2,rs.getInt(1));}
   assertFalse(java.nio.file.Files.exists(data.resolve("contract-catalog.json")));
  }finally{server.stop();platform.close();}
 }
 }
}
