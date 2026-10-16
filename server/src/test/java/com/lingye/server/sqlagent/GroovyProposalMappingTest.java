package com.lingye.server.sqlagent;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.node.ObjectNode;
class GroovyProposalMappingTest {
 @Test void preservesMultilineScriptAndPrettyDescriptorWithoutRelaxingControlCharacters() throws Exception {
  try(var f=new SqlAgentServiceTest.Fixture()){
   var body=SqlAgentServiceTest.draft();var task=f.create(body);
   var response=(ObjectNode)f.task.path("result").path("proposal").path("responseContract");response.put("shape","array");
   String script="def info = rows.collect {\r\n\t[id: it.id]\r\n}\nreturn [\n  code: 200,\n  data: [info: info]\n]";
   var descriptor=AgentJson.object().put("version","groovy-response.v1").put("script",script);
   response.putObject("envelope").put("json",descriptor.toPrettyString());
   var validated=f.service.validate(f.auth(),"app","endpoint",task.path("id").asString(),SqlAgentServiceTest.validationBody(body));
   assertEquals(script,validated.path("configPatch").path("responseScript").asString());
   for(char control:new char[]{0,11,12,127}){
    descriptor.put("script","return [data:rows]"+control);
    response.withObject("envelope").put("json",descriptor.toString());
    assertThrows(RuntimeException.class,()->f.service.validate(f.auth(),"app","endpoint",task.path("id").asString(),SqlAgentServiceTest.validationBody(body)));
   }
  }
 }
 @Test void mapsScriptAndEncodingAndRejectsMissingColumns() throws Exception {
  try(var f=new SqlAgentServiceTest.Fixture()){
   var body=SqlAgentServiceTest.draft();var task=f.create(body);
   var response=(ObjectNode)f.task.path("result").path("proposal").path("responseContract");response.put("shape","array");
   var descriptor=AgentJson.object().put("version","groovy-response.v1").put("script","return [code:200,data:rows.collect { [id:it.id] }]");
   response.putObject("envelope").put("json",descriptor.toString());
   var validated=f.service.validate(f.auth(),"app","endpoint",task.path("id").asString(),SqlAgentServiceTest.validationBody(body));
   assertEquals("structured",validated.path("configPatch").path("responseEncoding").asString());assertEquals(descriptor.path("script"),validated.path("configPatch").path("responseScript"));
   assertFalse(validated.path("validation").path("runtimeVerified").asBoolean());
   descriptor.put("script","return rows.collect { [id:it.missing] }");response.withObject("envelope").put("json",descriptor.toString());
   assertThrows(RuntimeException.class,()->f.service.validate(f.auth(),"app","endpoint",task.path("id").asString(),SqlAgentServiceTest.validationBody(body)));
  }
 }
 @Test void flatProposalExplicitlyClearsAnExistingScript() throws Exception {
  try(var f=new SqlAgentServiceTest.Fixture()){
   var body=SqlAgentServiceTest.draft();((ObjectNode)body.path("draft")).put("responseScript","return [data:rows]");var task=f.create(body);
   var validated=f.service.validate(f.auth(),"app","endpoint",task.path("id").asString(),SqlAgentServiceTest.validationBody(body));
   assertTrue(validated.path("configPatch").has("responseScript"));assertEquals("",validated.path("configPatch").path("responseScript").asString());
  }
 }
}
