package com.lingye.server.contract;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
class GroovyResponsePersistenceTest {
 final ObjectMapper json=new ObjectMapper();final PublishOnlySnapshotTest fixture=new PublishOnlySnapshotTest();
 @TempDir Path dir;
 @Test void scriptPersistsPublishesAndDraftChangesInvalidateProof() throws Exception {
  String app,id;
  String script="return [code:200,success:true,data:rows.collect { [value:it.n] }]";
  try(var p=fixture.filePlatform(dir)){
   app=fixture.app(p,"groovy");String source=fixture.source(p);
   var body=fixture.endpoint("query","/query",source,"SELECT 1 AS n");body.put("responseScript",script).put("responseEncoding","structured");
   id=(String)p.createEndpoint(app,body).get("id");
   var test=json.valueToTree(p.testEndpoint(app,id,json.createObjectNode()));
   assertEquals(200,test.path("responsePreview").path("body").path("code").asInt());
   assertEquals(1,test.path("responsePreview").path("body").path("data").get(0).path("value").asInt());
   p.publish(app,id);
   var before=json.valueToTree(p.getEndpoint(app,id));assertEquals(script,before.path("publishedContract").path("responseScript").asString());
   var edit=(ObjectNode)before.deepCopy();edit.put("responseScript","return [data:rows]");
   var after=json.valueToTree(p.updateEndpoint(app,id,edit));assertFalse(after.path("testCurrent").asBoolean());assertEquals(script,after.path("publishedContract").path("responseScript").asString());
  }
  try(var p=fixture.filePlatform(dir)){var result=json.valueToTree(p.getEndpoint(app,id));assertEquals("return [data:rows]",result.path("responseScript").asString());assertEquals(script,result.path("publishedContract").path("responseScript").asString());}
 }
 @Test void transformFailureDoesNotGrantTestProof() throws Exception {
  try(var p=fixture.filePlatform(dir)){String app=fixture.app(p,"bad_transform"),source=fixture.source(p);var body=fixture.endpoint("query","/query",source,"SELECT 1 AS n").put("responseScript","return rows[20]");String id=(String)p.createEndpoint(app,body).get("id");var test=json.valueToTree(p.testEndpoint(app,id,json.createObjectNode()));assertNotEquals(200,test.path("responsePreview").path("status").asInt());assertFalse(json.valueToTree(p.getEndpoint(app,id)).path("testCurrent").asBoolean());}
 }
}
