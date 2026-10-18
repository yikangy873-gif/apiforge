package com.lingye.server.contract;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.*;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
class GroovyResponsePostgresTest {
 final ObjectMapper json=new ObjectMapper();
 @Test void syntheticOrdersRemainSeparatedAcrossTestPublishAndInvoke(@TempDir Path dir) throws Exception {
  try(var pg=new IsolatedPostgres(dir.resolve("pg"));var p=Platform.openPostgres(dir.resolve("catalog"),"jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres","lingye","fixture-password")){
   try(var c=pg.connection();var q=c.createStatement()){
    q.execute("CREATE TABLE orders(id bigint primary key, code text, address_id numeric);CREATE TABLE taches(id bigint primary key, order_id bigint, name text)");
    q.execute("INSERT INTO orders VALUES (1,'ORD-001',371000000000010042196257),(2,'ORD-002',2),(3,'ORD-003',3);INSERT INTO taches VALUES(11,1,'受理'),(12,1,'完成'),(21,2,'受理')");
   }
   var source=new LinkedHashMap<String,Object>(ProofIsolationTest.source("127.0.0.1"));source.put("port",pg.port);source.put("username","lingye");source.put("password","fixture-password");
   p.testConnection(json.valueToTree(source));String ds=(String)p.createSource(json.valueToTree(source)).get("id");
   String app=(String)p.createApp(json.valueToTree(Map.of("name","groovy","code","groovy"))).get("id");
   String script="def orders=rows.groupBy { it.order_id }.collect { id, group -> def first=group[0]; [orderCode:first.order_code,addressInfo:[addressId:first.address_id],taches:group.findAll { it.tache_id != null }.collect { [id:it.tache_id,name:it.tache_name] }] }; return [code:200,success:true,data:[orders:orders]]";
   var body=json.createObjectNode().put("name","orders").put("path","/orders").put("method","POST").put("datasourceId",ds).put("responseEncoding","structured").put("responseScript",script).put("sql","SELECT o.id AS order_id,o.code AS order_code,o.address_id,t.id AS tache_id,t.name AS tache_name FROM orders o LEFT JOIN taches t ON t.order_id=o.id ORDER BY o.id,t.id");body.putArray("params");
   String id=(String)p.createEndpoint(app,body).get("id");
   var test=json.valueToTree(p.testEndpoint(app,id,json.createObjectNode()));assertEquals("passed",test.path("outcome").asString(),test.toString());
   var expected=test.path("responsePreview").path("body");var orders=expected.path("data").path("orders");
   assertEquals(3,orders.size());assertEquals(2,orders.get(0).path("taches").size());assertEquals(1,orders.get(1).path("taches").size());assertEquals(0,orders.get(2).path("taches").size());assertEquals("371000000000010042196257",orders.get(0).path("addressInfo").path("addressId").asString());
   p.publish(app,id);assertEquals(expected,json.valueToTree(p.openInvoke("POST","groovy/orders",json.createObjectNode())));
   var tooFew=body.deepCopy().put("maxReturnRows",2).put("rowVersion", ((Number)p.getEndpoint(app,id).get("rowVersion")).longValue());p.updateEndpoint(app,id,tooFew);
   assertEquals("failed",p.testEndpoint(app,id,json.createObjectNode()).get("outcome"));
   assertEquals(expected,json.valueToTree(p.openInvoke("POST","groovy/orders",json.createObjectNode())),"失败草稿不影响已发布快照");
  }
 }
}
