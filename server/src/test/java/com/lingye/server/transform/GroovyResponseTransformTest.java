package com.lingye.server.transform;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.math.BigInteger;
class GroovyResponseTransformTest {
 @Test void permitsBoundedRequestProcessingAndDetectsOnlyActualHttpCalls(){
  String script="def payload=[value:request.body.value]; def reply=http.request([method:'POST',url:params.target,body:payload]); return [data:reply.body,sql:rows]";
  assertDoesNotThrow(()->GroovyResponseTransform.validate(script));
 }

 @Test void singleOrNullPreservesZeroAndOneRowWithoutSelectingFromMany(){
  String script="def row=rows.singleOrNull(); return row == null ? null : [id:row.id]";
  GroovyResponseTransform.validate(script,Set.of("id"));
  assertNull(GroovyResponseTransform.evaluate(script,List.of()));
  assertEquals(Map.of("id",1),GroovyResponseTransform.evaluate(script,List.of(Map.of("id",1))));
  var error=assertThrows(com.lingye.server.RuleException.class,()->GroovyResponseTransform.evaluate(script,List.of(Map.of("id","private-first"),Map.of("id","private-second"))));
  assertEquals("Groovy 转换：单对象响应查询返回多行，请收紧查询条件或改用数组响应",error.getMessage());
 }
 @Test void singleOrNullKeepsSqlRowLineageForEveryFieldAccess(){
  for(String access:List.of("row.missing","row['missing']","row.get('missing')"))
   assertThrows(com.lingye.server.RuleException.class,()->GroovyResponseTransform.validate("def row=rows.singleOrNull(); return [id:"+access+"]",Set.of("id")));
  assertDoesNotThrow(()->GroovyResponseTransform.validate("def row=rows.findAll { it.id != null }.singleOrNull(); return row == null ? null : [id:row.id]",Set.of("id")));
 }
 @Test void singleOrNullRejectsArgumentsAndNonRowCollections(){
  for(String script:List.of("return rows.singleOrNull(0)","return rows.singleOrNull { it }","return [id:1].singleOrNull()","return 'x'.singleOrNull()","return [1].singleOrNull()"))
   assertThrows(com.lingye.server.RuleException.class,()->GroovyResponseTransform.validate(script),script);
 }
 static final String SCRIPT="""
 def orders = rows.groupBy { it.order_id }.collect { orderId, group ->
   def first = group[0]
   [orderCode: first.order_code, addressInfo: [addressId: first.address_id],
    taches: group.findAll { it.tache_id != null }.unique { it.tache_id }.collect { [id: it.tache_id, name: it.tache_name] }]
 }
 return [code: 200, success: true, data: [orders: orders], msg: '操作成功']
 """;
 @Test void groupsNestedObjectsAndDeduplicatesWithoutLosingLargeNumbers(){
  var row=Map.<String,Object>of("order_id",1,"order_code","ORD-001","address_id",new BigInteger("371000000000010042196257"),"tache_id","t1","tache_name","受理");
  var result=(Map<?,?>)GroovyResponseTransform.evaluate(SCRIPT,List.of(row,row));
  assertEquals(200,result.get("code"));assertEquals(true,result.get("success"));
  var orders=(List<?>)((Map<?,?>)result.get("data")).get("orders");assertEquals(1,orders.size());
  var order=(Map<?,?>)orders.getFirst();assertEquals(1,((List<?>)order.get("taches")).size());assertEquals(row.get("address_id"),((Map<?,?>)order.get("addressInfo")).get("addressId"));
 }
 @Test void emptyRowsProduceEmptyOrders(){var result=(Map<?,?>)GroovyResponseTransform.evaluate(SCRIPT,List.of());assertEquals(List.of(),((Map<?,?>)result.get("data")).get("orders"));}
 @Test void rejectsRuntimeAccessAndUnsupportedSyntaxBeforeAnyExecution(){for(String s:List.of("return System.getenv()","new File('/tmp/x').text='bad'","return rows.class","return rows.getClass()","@Grab('x:y:1')\nreturn []","while(true) {}","def f(){return 1};return f()","return this.binding","return rows.collect { it['class'] }"))assertThrows(RuntimeException.class,()->GroovyResponseTransform.validate(s),s);}
 @Test void supportsSingleObjectAndNull(){assertEquals(Map.of("code","200"),GroovyResponseTransform.evaluate("def item = rows ? rows[0] : null; return [code: '200']",List.of()));assertNull(GroovyResponseTransform.evaluate("return null",List.of()));}
 @Test void nullableRowGuardSupportsFoundAndMissingRows(){
  String script="def row = rows.isEmpty() ? null : rows[0]; return [code:'200', data: row == null ? null : [staff_id:row.staff_id, staff_name:row.staff_name]]";
  var row=Map.<String,Object>of("staff_id",1,"staff_name","example");
  GroovyResponseTransform.validate(script,Set.of("staff_id","staff_name"));
  assertEquals(Map.of("code","200","data",row),GroovyResponseTransform.evaluate(script,List.of(row)));
  var empty=(Map<?,?>)GroovyResponseTransform.evaluate(script,List.of());
  assertTrue(empty.containsKey("data"));assertNull(empty.get("data"));assertEquals("200",empty.get("code"));
 }
 @Test void nullEqualityIsSymmetricForContainersWithoutTraversingThem(){
  for(String value:List.of("rows","[:]","[]","[id:1]","[1]")){
   String script="def value="+value+"; return [left:value==null, right:null==value, notLeft:value!=null, notRight:null!=value]";
   assertEquals(Map.of("left",false,"right",false,"notLeft",true,"notRight",true),GroovyResponseTransform.evaluate(script,List.of()));
  }
  assertEquals(Map.of("same",true,"different",false),GroovyResponseTransform.evaluate("return [same:null==null,different:null!=null]",List.of()));
 }
 @Test void rejectsScalarResultAndUnknownInputVariables(){assertThrows(RuntimeException.class,()->GroovyResponseTransform.evaluate("return 'json'",List.of()));assertThrows(RuntimeException.class,()->GroovyResponseTransform.validate("return [data: unknownInput]"));}
 @Test void refusesContainerEqualityWithoutRecursiveTraversal(){
  StringBuilder script=new StringBuilder("def a0=[1]; def b0=[1];");
  for(int i=1;i<=30;i++)script.append("def a"+i+"=[a"+(i-1)+",a"+(i-1)+"];def b"+i+"=[b"+(i-1)+",b"+(i-1)+"];");
  script.append("return [ok:a30==b30]");
  assertThrows(RuntimeException.class,()->GroovyResponseTransform.evaluate(script.toString(),List.of()));
 }
 @Test void rejectsFractionalOverflowingIndexesAndLargeOutputKeys(){
  for(String index:List.of("0.9","4294967296")) assertThrows(RuntimeException.class,()->GroovyResponseTransform.evaluate("return rows["+index+"]",List.of(Map.of("id",1))));
  assertThrows(RuntimeException.class,()->GroovyResponseTransform.validate("return ['"+"k".repeat(129)+"':1]"));
 }
 @Test void preservesRowLineageThroughIdentityCollectAndGroupValues(){
  for(String script:List.of("return rows.collect { it }.collect { [id:it.missing] }", "return rows.groupBy { it.id }.values().collect { group -> group.collect { [id:it.missing] } }"))
   assertThrows(RuntimeException.class,()->GroovyResponseTransform.validate(script,Set.of("id")));
 }
 @Test void rejectsUnsupportedOrMissingSqlColumns(){assertThrows(RuntimeException.class,()->GroovyResponseTransform.validate("return rows.collect { [id:it.missing] }",Set.of("id")));}
}
