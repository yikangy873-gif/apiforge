package com.lingye.server.store;
import com.lingye.server.contract.Platform;
import com.lingye.server.migrate.CatalogMigrator;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StageAMigrationTest {
 @TempDir Path dir;
 private final ObjectMapper json=new ObjectMapper();
 @Test void migrationActuallyValidatesDryRunAndPreservesPublishedDraftAndHistory()throws Exception {
  try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
   String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres";
   var repository=new PostgresCatalogRepository(url,"lingye","fixture-password");
   Path data=dir.resolve("catalog");
   try(Platform file=Platform.open(data)) {
    String app=(String)file.createApp(json.readTree("{\"name\":\"demo\",\"code\":\"demo\"}")).get("id");
    ObjectNode source=json.valueToTree(Map.of("name","pg","dbType","postgresql","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password"));
    assertEquals(true,file.testConnection(source).get("ok"));
    String ds=(String)file.createSource(source).get("id");
    ObjectNode body=json.valueToTree(Map.of("name","query","path","/query","method","GET","datasourceId",ds,"sql","SELECT 1 AS value","params",List.of(),"responseEncoding","structured"));
    String ep=(String)file.createEndpoint(app,body).get("id");
    assertEquals("passed",file.testEndpoint(app,ep,json.createObjectNode()).get("outcome"));
    assertEquals(true,file.publish(app,ep).get("ok"));
    body.put("sql","SELECT 2 AS value");file.updateEndpoint(app,ep,body.put("rowVersion", ((Number)file.getEndpoint(app,ep).get("rowVersion")).longValue()));
    try(var c=pg.connection();var stmt=c.createStatement()){stmt.execute("CREATE TABLE migration_probe(id int PRIMARY KEY, value int)");stmt.execute("INSERT INTO migration_probe VALUES(1,0)");}
    record Case(String name,String method,String sql,String params,String payload){}
    var cases=List.of(
      new Case("defaults","GET","SELECT :n::int AS n","[{\"sourceKey\":\"n\",\"name\":\"n\",\"type\":\"integer\",\"required\":false,\"hasDefault\":true,\"defaultValue\":3}]","{}"),
      new Case("empty","GET","SELECT 1 AS n WHERE false","[]","{}"),
      new Case("returning","POST","UPDATE migration_probe SET value=7 WHERE id=1 RETURNING value","[]","{}"),
      new Case("structured","POST","SELECT :doc::jsonb AS document, :ids::bigint[] AS ids","[{\"sourceKey\":\"doc\",\"name\":\"doc\",\"type\":\"jsonb\",\"required\":true},{\"sourceKey\":\"ids\",\"name\":\"ids\",\"type\":\"array\",\"itemType\":\"integer\",\"required\":true}]","{\"doc\":{\"nested\":[1,true]},\"ids\":[1,2]}"));
    Map<String,Object> expected=new LinkedHashMap<>();
    for(Case contract:cases) {
      ObjectNode config=json.createObjectNode().put("name",contract.name()).put("path","/"+contract.name()).put("method",contract.method()).put("sql",contract.sql()).put("datasourceId",ds).put("responseEncoding","structured");config.set("params",json.readTree(contract.params()));
      String endpoint=(String)file.createEndpoint(app,config).get("id");
      ObjectNode test=json.createObjectNode();test.set("payload",json.readTree(contract.payload()));
      assertEquals("passed",file.testEndpoint(app,endpoint,test).get("outcome"));assertEquals(true,file.publish(app,endpoint).get("ok"));
      expected.put(contract.name(),file.openInvoke(contract.method(),"demo/"+contract.name(),json.readTree(contract.payload())));
    }
    Object before=file.openInvoke("GET","demo/query",json.createObjectNode());
    file.createApp(json.readTree("{\"name\":\"zeta\",\"code\":\"zeta\"}"));
    file.createApp(json.readTree("{\"name\":\"alpha\",\"code\":\"alpha\"}"));
    var migrator=new CatalogMigrator();
    assertTrue(migrator.run(data,url,"lingye","fixture-password",true).ok);
    try(var tx=repository.begin()){assertEquals(0,tx.read().path("apps").size());}
    assertTrue(migrator.run(data,url,"lingye","fixture-password",false).ok);
    try(Platform meta=Platform.openPostgres(data,url,"lingye","fixture-password")) {
     assertEquals("SELECT 2 AS value",meta.getEndpoint(app,ep).get("sql"));
     for(Case contract:cases)assertEquals(json.valueToTree(expected.get(contract.name())),json.valueToTree(meta.openInvoke(contract.method(),"demo/"+contract.name(),json.readTree(contract.payload()))),contract.name());
     assertEquals(json.valueToTree(before),json.valueToTree(meta.openInvoke("GET","demo/query",json.createObjectNode())));
     assertTrue(meta.listRevisions(app,ep).size()>=2);
     assertFalse(json.writeValueAsString(meta.listRevisions(app,ep)).contains("passwordCipher"));
     assertFalse(json.writeValueAsString(meta.getEndpoint(app,ep)).contains("passwordCipher"));
     try(var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var calls=new java.util.ArrayList<java.util.concurrent.Future<Object>>();
      for(int i=0;i<8;i++)calls.add(executor.submit(()->meta.openInvoke("GET","demo/query",json.createObjectNode())));
      for(var call:calls)call.get();
     }
     assertEquals(10,meta.listCalls(app,ep,100,0).get("total"),"owner sees original file call plus nine metadata calls without lost updates");
     assertTrue(migrator.run(data,url,"lingye","fixture-password",false).ok,"same import idempotent");
     meta.createApp(json.readTree("{\"name\":\"other\",\"code\":\"other\"}"));
     assertThrows(Exception.class,()->migrator.run(data,url,"lingye","fixture-password",false));
     assertEquals(4,meta.listApps().size());
     assertEquals("passed",meta.testEndpoint(app,ep,json.createObjectNode()).get("outcome"));
     try(var c=pg.connection();var stmt=c.createStatement()) {
      stmt.execute("CREATE FUNCTION reject_route() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''fixture route failure''; END'");
      stmt.execute("CREATE TRIGGER reject_route BEFORE INSERT ON ly_active_route FOR EACH ROW EXECUTE FUNCTION reject_route()");
     }
     assertThrows(IllegalStateException.class,()->meta.publish(app,ep));
     assertEquals(json.valueToTree(before),json.valueToTree(meta.openInvoke("GET","demo/query",json.createObjectNode())),"failed publication retains prior route");
     try(var c=pg.connection();var stmt=c.createStatement()){stmt.execute("DROP TRIGGER reject_route ON ly_active_route");}
     source.put("host","127.0.0.2");
     meta.updateSource(ds,source.put("rowVersion", ((Number)meta.getSource(ds).get("rowVersion")).longValue()));
     assertEquals(json.valueToTree(before),json.valueToTree(meta.openInvoke("GET","demo/query",json.createObjectNode())), "published source revision remains frozen");
     source.put("host","127.0.0.1").put("schema","tenant");
     try(var c=pg.connection();var stmt=c.createStatement()){stmt.execute("CREATE SCHEMA tenant");}
     assertEquals(true,meta.testConnection(source).get("ok"));
     meta.updateSource(ds,source.put("rowVersion", ((Number)meta.getSource(ds).get("rowVersion")).longValue()));
     long version;try(var tx=repository.begin()){version=tx.read().path("sources").get(0).path("configVersion").asLong();}
     assertEquals("passed",meta.testEndpoint(app,ep,json.createObjectNode()).get("outcome"));
     assertEquals(true,meta.publish(app,ep).get("ok"));
     try(var c=pg.connection();var stmt=c.createStatement();var rows=stmt.executeQuery("SELECT d.revision_no FROM ly_active_route a JOIN ly_endpoint_revision e ON e.id=a.revision_id JOIN ly_datasource_revision d ON d.id=e.datasource_rev_id WHERE a.path_normalized='/query'")){assertTrue(rows.next());assertEquals(version,rows.getLong(1));}
     try(var c=pg.connection();var stmt=c.createStatement()){stmt.execute("DELETE FROM ly_active_route");}
     assertThrows(com.lingye.server.RuleException.class,()->meta.openInvoke("GET","demo/query",json.createObjectNode()),"route table controls live routing");
    }
   }
  }
 }
 @Test void legacyEffectiveResponseCodesStaySeparateFromHistoricalCodes()throws Exception {
  try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
   Path data=dir.resolve("legacy-codes");String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres";
   String app,ep;
   try(Platform file=Platform.open(data)) {
    app=(String)file.createApp(json.readTree("{\"name\":\"codes\",\"code\":\"codes\"}")).get("id");
    ObjectNode source=json.valueToTree(Map.of("name","pg","dbType","postgresql","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password"));
    file.testConnection(source);String ds=(String)file.createSource(source).get("id");
    ObjectNode body=json.createObjectNode().put("name","query").put("path","/query").put("method","GET").put("datasourceId",ds).put("sql","SELECT 1 AS value").put("successCode","OLD");
    ep=(String)file.createEndpoint(app,body).get("id");
    file.testEndpoint(app,ep,json.createObjectNode());file.publish(app,ep);
    body.put("successCode","EFFECTIVE");file.updateEndpoint(app,ep,body.put("rowVersion", ((Number)file.getEndpoint(app,ep).get("rowVersion")).longValue()));
   }
   Path catalog=data.resolve("contract-catalog.json");
   ObjectNode legacy=(ObjectNode)json.readTree(Files.readString(catalog));legacy.remove("schemaVersion");Files.writeString(catalog,legacy.toString());
   assertTrue(new CatalogMigrator().run(data,url,"lingye","fixture-password",false).ok);
   try(Platform meta=Platform.openPostgres(data,url,"lingye","fixture-password")) {
    assertEquals("EFFECTIVE",json.valueToTree(meta.getEndpoint(app,ep).get("publishedContract")).path("successCode").asString());
    ObjectNode retained;
    try(var tx=new PostgresCatalogRepository(url,"lingye","fixture-password").begin()) {
     retained=(ObjectNode)tx.read().path("endpoints").get(0);
     assertEquals("OLD",retained.path("revisionHistory").get(0).path("successCode").asString());
    }
    meta.createApp(json.readTree("{\"name\":\"persist\",\"code\":\"persist\"}"));
    try(var c=pg.connection();var stmt=c.createStatement();var rows=stmt.executeQuery("SELECT count(*) FROM ly_endpoint_revision")) {
     assertTrue(rows.next());assertEquals(2,rows.getInt(1),"旧历史与不同的旧线上配置各一份，重复保存不新增");
    }
   }
  }
 }
 @Test void legacyMissingDefaultsMigrateAcrossDraftPublishedAndHistory()throws Exception {
  try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
   Path data=dir.resolve("legacy");String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres";
   try(Platform file=Platform.open(data)) {
    String app=(String)file.createApp(json.readTree("{\"name\":\"legacy\",\"code\":\"legacy\"}")).get("id");
    ObjectNode source=json.valueToTree(Map.of("name","pg","dbType","postgresql","host","127.0.0.1","port",pg.port,"database","postgres","schema","public","username","lingye","password","fixture-password"));
    file.testConnection(source);String ds=(String)file.createSource(source).get("id");
    ObjectNode body=json.createObjectNode().put("name","query").put("path","/query").put("method","GET").put("datasourceId",ds).put("sql","SELECT 1 AS value");
    String ep=(String)file.createEndpoint(app,body).get("id");
    assertEquals("passed",file.testEndpoint(app,ep,json.createObjectNode()).get("outcome"));assertEquals(true,file.publish(app,ep).get("ok"));
    file.updateEndpoint(app,ep,body.deepCopy().put("sql","SELECT 2 AS value").put("rowVersion", ((Number)file.getEndpoint(app,ep).get("rowVersion")).longValue()));
   }
   ObjectNode catalog=(ObjectNode)json.readTree(Files.readString(data.resolve("contract-catalog.json")));
   for(var ep:catalog.path("endpoints")) {
    ((ObjectNode)ep).remove("responseEncoding");
    ((ObjectNode)ep).putNull("publishedRevisionId");
    ((ObjectNode)ep.path("publishedSnapshot")).remove("responseEncoding");
    for(var revision:ep.path("revisionHistory")) ((ObjectNode)revision).remove("responseEncoding");
   }
   Files.writeString(data.resolve("contract-catalog.json"),json.writeValueAsString(catalog));
   assertTrue(new CatalogMigrator().run(data,url,"lingye","fixture-password",false).ok);
   try(Platform meta=Platform.openPostgres(data,url,"lingye","fixture-password")) {
    assertEquals(1,json.valueToTree(meta.openInvoke("GET","legacy/query",json.createObjectNode())).path("rows").get(0).path("value").asInt());
   }
  }
 }
 @Test void jdbcSessionDoesNotLeakSearchPathAfterTransaction()throws Exception {
  try(IsolatedPostgres pg=new IsolatedPostgres(dir);var c=pg.connection()) {
   try(var s=c.createStatement()){s.execute("CREATE SCHEMA tenant");}
   String original;try(var s=c.createStatement();var r=s.executeQuery("SHOW search_path")){r.next();original=r.getString(1);}
   try(JdbcSqlSession session=new JdbcSqlSession(c,"tenant")) {
    session.begin(5);session.commit();
    try(var s=c.createStatement();var r=s.executeQuery("SHOW search_path")){assertTrue(r.next());assertEquals(original,r.getString(1));}
   }
  }
 }
}
