package com.sharedagent.sql;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.node.ObjectNode;
class GroovyResponseContractTest {
 static final String SCRIPT="def info = rows.collect { [staffName: it.staff_name, staffId: it.staff_id] }; return [code:200, success:true, data:[resultCode:'0', resultMessage:'处理成功', info:info], msg:'操作成功']";
 static ObjectNode scripted(String script){
  var p=SqlProposalValidatorTest.proposal("SELECT id AS staff_id, order_code AS staff_name FROM public.orders","staff_id","staff_name");
  ((ObjectNode)p.path("proposal").path("responseContract")).putObject("envelope").put("json",SqlProposalValidator.JSON.createObjectNode().put("version","groovy-response.v1").put("script",script).toString());
  return p;
 }
 @Test void rejectsIncompleteOrMismatchedGroovyBeforeReady(){
  var c=(ObjectNode)SqlProposalValidatorTest.context();c.put("supportsGroovyResponse",true);
  for(String script:new String[]{SCRIPT.substring(0,SCRIPT.length()-1),"return [data:rows}","return [msg:'未闭合]"}){
   var errors=new SqlProposalValidator().validate(c,scripted(script));
   assertFalse(errors.isEmpty(),"incomplete scripts must enter the bounded repair loop");
   assertEquals("GROOVY_SYNTAX",errors.getFirst().code());
  }
 }
 @Test void acceptsCompleteNestedCollectAndKeepsScriptUntouched(){
  var c=(ObjectNode)SqlProposalValidatorTest.context();c.put("supportsGroovyResponse",true);
  var p=scripted(SCRIPT);String original=p.toString();
  assertEquals(java.util.List.of(),new SqlProposalValidator().validate(c,p));
  assertEquals(original,p.toString(),"validation must not repair by silently rewriting model output");
 }
 @Test void syntaxParsingNeverRunsScriptAndRejectsDependencyAnnotations(){
  String property="lingye.groovy.syntax.must.not.execute";
  assertNull(System.getProperty(property));
  GroovySyntaxValidator.validate("System.setProperty('"+property+"','executed'); return rows");
  assertNull(System.getProperty(property),"the syntax stage must never evaluate code");
  var failure=assertThrows(SqlProposalValidator.ValidationFailure.class,
   ()->GroovySyntaxValidator.validate("@Grab('not.a.real:dependency:0')\nreturn rows"));
  assertEquals("GROOVY_UNSUPPORTED",failure.code);
 }
 @Test void acceptsNestedResponseWithTypedTransformDescriptorOnlyForCapableCaller(){
  var c=(ObjectNode)SqlProposalValidatorTest.context();c.put("supportsGroovyResponse",true);c.putObject("examples").put("responseJson","{\"code\":200,\"data\":{\"orders\":[{\"id\":1}]}}");
  var p=SqlProposalValidatorTest.proposal("SELECT id FROM public.orders","id");
  var response=(ObjectNode)p.path("proposal").path("responseContract");
  response.putObject("envelope").put("json","{\"version\":\"groovy-response.v1\",\"script\":\"return [code:200,data:[orders:rows]]\"}");
  var errors=new SqlProposalValidator().validate(c,p);assertTrue(errors.isEmpty(),errors.toString());
  c.remove("supportsGroovyResponse");assertFalse(new SqlProposalValidator().validate(c,p).isEmpty());
 }
 @Test void rejectsUnknownDescriptorFieldsAndVersion(){
  var c=(ObjectNode)SqlProposalValidatorTest.context();c.put("supportsGroovyResponse",true);
  for(String descriptor:new String[]{"{\"version\":\"script-json.v1\",\"rootColumn\":\"response\"}","{\"version\":\"groovy-response.v1\",\"script\":\"return rows\",\"run\":true}"}){
   var p=SqlProposalValidatorTest.proposal("SELECT id FROM public.orders","id");((ObjectNode)p.path("proposal").path("responseContract")).putObject("envelope").put("json",descriptor);assertFalse(new SqlProposalValidator().validate(c,p).isEmpty());
  }
 }
}
