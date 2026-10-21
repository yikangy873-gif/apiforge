package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import static org.junit.jupiter.api.Assertions.*;

/** All writers have independent catalog repositories connected to an owned temporary PostgreSQL. */
class StrongRowVersionPostgresTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir static Path dir;
    static IsolatedPostgres pg;
    static int sequence;
    @BeforeAll static void start() throws Exception { pg = new IsolatedPostgres(dir); }
    @AfterAll static void stop() throws Exception { if (pg != null) pg.close(); }

    static final class Fixture implements AutoCloseable {
        final Platform first, second;
        final String app, source, endpoint;
        final Path catalog;
        Fixture() throws Exception {
            catalog = dir.resolve("catalog-" + (++sequence));
            first = open(catalog); second = open(catalog);
            app = (String) first.createApp(JSON.createObjectNode().put("name", "app" + sequence).put("code", "app" + sequence)).get("id");
            ObjectNode sourceBody = JSON.createObjectNode().put("name", "source" + sequence).put("dbType", "postgresql")
                    .put("host", "127.0.0.1").put("port", pg.port).put("database", "postgres")
                    .put("schema", "public").put("username", "lingye").put("password", "fixture-password");
            assertEquals(true, first.testConnection(sourceBody).get("ok"));
            source = (String) first.createSource(sourceBody).get("id");
            endpoint = (String) first.createEndpoint(app, JSON.createObjectNode().put("name", "query")
                    .put("path", "/n").put("method", "GET").put("datasourceId", source).put("sql", "SELECT 1 AS n")).get("id");
        }
        static Platform open(Path path) { return Platform.openPostgres(path, "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password"); }
        Map<String,Object> get(Platform p, String kind) { return switch(kind) { case "app" -> p.getApp(app); case "source" -> p.getSource(source); default -> p.getEndpoint(app,endpoint); }; }
        Map<String,Object> put(Platform p, String kind, ObjectNode body) { return switch(kind) { case "app" -> p.updateApp(app,body); case "source" -> p.updateSource(source,body); default -> p.updateEndpoint(app,endpoint,body); }; }
        ObjectNode body(String kind) { return JSON.valueToTree(get(first,kind)); }
        public void close() { second.close(); first.close(); }
    }
    static long version(Map<String,Object> view) { assertInstanceOf(Number.class, view.get("rowVersion")); return ((Number)view.get("rowVersion")).longValue(); }
    static void conflict(RuleException error,long current) { assertEquals(409,error.status); assertEquals("VERSION_CONFLICT",error.resolvedCode()); assertEquals(current,error.details.get("rowVersion")); }

    void required(String kind) throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode original=f.body(kind);
            for(String value:List.of("missing","null","0","-1","1.0","1.5","\"1\"","true","9007199254740992","18446744073709551617")) {
                ObjectNode body=original.deepCopy(); body.remove("rowVersion");
                if(!value.equals("missing")) body.set("rowVersion",JSON.readTree(value));
                RuleException error=assertThrows(RuleException.class,()->f.put(f.first,kind,body),kind+" "+value);
                assertEquals(400,error.status,kind+" "+value); assertEquals("rowVersion",error.field);
                assertEquals(original,JSON.valueToTree(f.get(f.second,kind)),"failed validation must not mutate");
            }
            ObjectNode alias=original.deepCopy(); alias.remove("rowVersion");alias.put("row_version",version(f.get(f.first,kind)));
            assertEquals(2,version(f.put(f.first,kind,alias)));
            ObjectNode ambiguous=original.deepCopy().put("rowVersion",2).put("row_version",1);
            assertEquals(400,assertThrows(RuleException.class,()->f.put(f.first,kind,ambiguous)).status);
        }
    }
    @Test void appRequiresSafeIntegralVersion() throws Exception { required("app"); }
    @Test void sourceRequiresSafeIntegralVersion() throws Exception { required("source"); }
    @Test void endpointRequiresSafeIntegralVersion() throws Exception { required("endpoint"); }

    void race(String kind) throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode a=f.body(kind), b=a.deepCopy();a.put("name","winnerA");b.put("name","winnerB");
            CountDownLatch go=new CountDownLatch(1);
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
                Callable<Object> left=()->{go.await();try{return f.put(f.first,kind,a);}catch(RuleException e){return e;}};
                Callable<Object> right=()->{go.await();try{return f.put(f.second,kind,b);}catch(RuleException e){return e;}};
                var x=executor.submit(left);var y=executor.submit(right);go.countDown();
                Object one=x.get(10,TimeUnit.SECONDS),two=y.get(10,TimeUnit.SECONDS);
                assertEquals(1,List.of(one,two).stream().filter(Map.class::isInstance).count());
                conflict((RuleException)(one instanceof RuleException?one:two),2);
                assertEquals(2,version(f.get(f.first,kind)));
            }
            try(Platform reopened=Fixture.open(f.catalog)) {
                assertEquals(f.get(f.first,kind),f.get(reopened,kind));
                ObjectNode next=JSON.valueToTree(f.get(reopened,kind));
                assertEquals(3,version(f.put(reopened,kind,next)),"even identical successful PUT advances version");
                conflict(assertThrows(RuleException.class,()->f.put(f.second,kind,b)),3);
            }
        }
    }
    @Test void appConcurrentSameVersionHasOneWinnerAndPersists() throws Exception { race("app"); }
    @Test void sourceConcurrentSameVersionHasOneWinnerAndPersists() throws Exception { race("source"); }
    @Test void endpointConcurrentSameVersionHasOneWinnerAndPersists() throws Exception { race("endpoint"); }

    @Test void relationalVersionsOverrideStaleRuntimeJsonForAllEntities() throws Exception {
        try(Fixture f=new Fixture()) {
            for(String kind:List.of("app","source","endpoint")) {
                ObjectNode stale=f.body(kind);String table=switch(kind){case "app"->"ly_app";case "source"->"ly_datasource";default->"ly_endpoint";};
                String id=switch(kind){case "app"->f.app;case "source"->f.source;default->f.endpoint;};
                try(var c=pg.connection();var q=c.prepareStatement("UPDATE "+table+" SET row_version=7 WHERE id=?")){q.setObject(1,UUID.fromString(id));q.executeUpdate();}
                assertEquals(7,version(f.get(f.second,kind)));
                conflict(assertThrows(RuleException.class,()->f.put(f.first,kind,stale)),7);
                ObjectNode current=JSON.valueToTree(f.get(f.second,kind));assertEquals(8,version(f.put(f.first,kind,current)));
            }
        }
    }
    @Test void sourceRenameDoesNotReviseConnectionButInvalidateExpiresEditingVersion() throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode original=f.body("source");long config;
            try(var c=pg.connection();var q=c.prepareStatement("SELECT max(revision_no) FROM ly_datasource_revision WHERE datasource_id=?")){q.setObject(1,UUID.fromString(f.source));try(var rows=q.executeQuery()){rows.next();config=rows.getLong(1);}}
            ObjectNode rename=original.deepCopy().put("name","renamed");assertEquals(2,version(f.first.updateSource(f.source,rename)));
            try(var c=pg.connection();var q=c.prepareStatement("SELECT max(revision_no) FROM ly_datasource_revision WHERE datasource_id=?")){q.setObject(1,UUID.fromString(f.source));try(var rows=q.executeQuery()){rows.next();assertEquals(config,rows.getLong(1));}}
            ObjectNode before=JSON.valueToTree(f.second.getSource(f.source));assertEquals(3,version(f.first.invalidateActive(f.source)));
            conflict(assertThrows(RuleException.class,()->f.second.updateSource(f.source,before)),3);
        }
    }
    @Test void rollbackRequiresCurrentVersionAndDoesNotChangePublishedSnapshot() throws Exception {
        try(Fixture f=new Fixture()) {
            Map<String,Object> original=f.first.getEndpoint(f.app,f.endpoint);String revision=(String)original.get("revisionId");
            f.first.testEndpoint(f.app,f.endpoint,JSON.createObjectNode());assertEquals(true,f.first.publish(f.app,f.endpoint,JSON.createObjectNode().put("expectedRevisionId",revision)).get("ok"));
            ObjectNode changed=f.body("endpoint").put("sql","SELECT 2 AS n");Map<String,Object> saved=f.second.updateEndpoint(f.app,f.endpoint,changed);
            ObjectNode request=JSON.createObjectNode().put("revisionId",revision);
            assertEquals(400,assertThrows(RuleException.class,()->f.first.rollback(f.app,f.endpoint,request)).status);
            conflict(assertThrows(RuleException.class,()->f.first.rollback(f.app,f.endpoint,request.deepCopy().put("rowVersion",1))),2);
            var restored=f.first.rollback(f.app,f.endpoint,request.deepCopy().put("rowVersion",version(saved)));
            assertEquals(3,version(restored));assertEquals(revision,restored.get("publishedRevisionId"));assertEquals("SELECT 1 AS n",restored.get("sql"));assertEquals("untested",restored.get("testStatus"));
        }
    }
    @Test void concurrentSaveAndPublishKeepOneCompleteTestedSnapshot() throws Exception {
        try(Fixture f=new Fixture()) {
            f.first.testEndpoint(f.app,f.endpoint,JSON.createObjectNode());Map<String,Object> before=f.first.getEndpoint(f.app,f.endpoint);String rev=(String)before.get("revisionId");
            ObjectNode changed=JSON.valueToTree(before);changed.put("sql","SELECT 2 AS other").put("path","/changed");
            CountDownLatch go=new CountDownLatch(1);
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
                var save=executor.submit(()->{go.await();return f.first.updateEndpoint(f.app,f.endpoint,changed);});
                var publish=executor.submit(()->{go.await();try{return f.second.publish(f.app,f.endpoint,JSON.createObjectNode().put("expectedRevisionId",rev));}catch(RuleException error){assertEquals("PUBLISH_REVISION_CONFLICT",error.resolvedCode());return Map.<String,Object>of("ok",false);}});
                go.countDown();save.get(10,TimeUnit.SECONDS);Map<String,Object> receipt=publish.get(10,TimeUnit.SECONDS);
                var current=f.second.getEndpoint(f.app,f.endpoint);assertEquals("SELECT 2 AS other",current.get("sql"));assertEquals("/changed",current.get("path"));assertEquals("untested",current.get("testStatus"));
                if(Boolean.TRUE.equals(receipt.get("ok"))) {
                    JsonNode snapshot=JSON.valueToTree(current.get("publishedContract"));assertEquals(rev,snapshot.path("revisionId").asString());assertEquals("/n",snapshot.path("path").asString());
                    var response=f.second.openInvoke("GET",f.second.getApp(f.app).get("code")+"/n",JSON.createObjectNode());JsonNode body=JSON.valueToTree(response);assertEquals(1,body.path("rows").get(0).path("n").asInt());assertFalse(body.path("rows").get(0).has("other"));
                    try(var connection=pg.connection();var query=connection.prepareStatement("SELECT r.sql_text,ar.path_normalized FROM ly_active_route ar JOIN ly_endpoint_revision r ON r.id=ar.revision_id WHERE ar.endpoint_id=?")){query.setObject(1,UUID.fromString(f.endpoint));try(var rows=query.executeQuery()){assertTrue(rows.next());assertEquals("SELECT 1 AS n",rows.getString(1));assertEquals("/n",rows.getString(2));}}
                } else assertEquals(false,current.get("published"));
                assertEquals(false,f.second.publish(f.app,f.endpoint,JSON.createObjectNode().put("expectedRevisionId",(String)current.get("revisionId"))).get("ok"));
            }
        }
    }
    @Test void httpPutErrorsExposeCurrentVersionAcrossAllEntities() throws Exception {
        try(Fixture f=new Fixture()) {
            TestServer server=new TestServer(f.first);int port=server.start(0);
            try(HttpClient client=HttpClient.newHttpClient()) {
                for(String kind:List.of("app","source","endpoint")) {
                    String path=switch(kind){case "app"->"/api/apps/"+f.app;case "source"->"/api/datasources/"+f.source;default->"/api/apps/"+f.app+"/endpoints/"+f.endpoint;};
                    ObjectNode body=f.body(kind);body.remove("rowVersion");
                    var missing=put(client,port,path,body);assertEquals(400,missing.statusCode(),missing.body());
                    body.put("rowVersion",1);assertEquals(200,put(client,port,path,body).statusCode());
                    var stale=put(client,port,path,body);assertEquals(409,stale.statusCode(),stale.body());
                    JsonNode error=JSON.readTree(stale.body());assertEquals("VERSION_CONFLICT",error.path("code").asString());assertEquals(2,error.path("rowVersion").asLong());
                }
            } finally {server.stop();}
        }
    }
    @Test void metadataSaveFailureDoesNotAdvanceAnyEditingVersion() throws Exception {
        try(Fixture f=new Fixture()) {
            for(String kind:List.of("app","source","endpoint")) {
                ObjectNode before=f.body(kind), edit=before.deepCopy().put("name","rejected");
                String table=switch(kind){case "app"->"ly_app";case "source"->"ly_datasource";default->"ly_endpoint";};
                String id=before.path("id").asString(), function="reject_version_"+kind+sequence;
                try(var c=pg.connection();var q=c.createStatement()) {
                    q.execute("CREATE FUNCTION "+function+"() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.id='"+id+"' AND NEW.row_version>1 THEN RAISE EXCEPTION 'fixture save rejection'; END IF; RETURN NEW; END $$");
                    q.execute("CREATE TRIGGER "+function+" BEFORE UPDATE ON "+table+" FOR EACH ROW EXECUTE FUNCTION "+function+"()");
                }
                try {
                    assertThrows(RuntimeException.class,()->f.put(f.first,kind,edit));
                    assertEquals(before,JSON.valueToTree(f.get(f.first,kind)));
                    assertEquals(before,JSON.valueToTree(f.get(f.second,kind)));
                } finally {
                    try(var c=pg.connection();var q=c.createStatement()){q.execute("DROP TRIGGER "+function+" ON "+table);q.execute("DROP FUNCTION "+function+"()");}
                }
                assertEquals(2,version(f.put(f.first,kind,edit)));
            }
        }
    }
    @Test void legacyInvalidateExpiresEditingVersionWithoutInvalidatingActiveConnection() throws Exception {
        try(Fixture f=new Fixture()) {
            ObjectNode before=f.body("source");Map<String,Object> invalidated=f.first.invalidate(f.source);
            assertEquals(2,version(invalidated));assertEquals("connected",invalidated.get("status"));assertEquals(false,invalidated.get("invalidateApplied"));
            conflict(assertThrows(RuleException.class,()->f.second.updateSource(f.source,before)),2);
        }
    }
    @Test void concurrentSourceEditAndPublishKeepProofAndFrozenConnectionAtomic() throws Exception {
        try(Fixture f=new Fixture()) {
            f.first.testEndpoint(f.app,f.endpoint,JSON.createObjectNode());String revision=(String)f.first.getEndpoint(f.app,f.endpoint).get("revisionId");
            ObjectNode source=f.body("source").put("schema","another_schema");CountDownLatch go=new CountDownLatch(1);
            try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
                var save=executor.submit(()->{go.await();return f.first.updateSource(f.source,source);});
                var publish=executor.submit(()->{go.await();return f.second.publish(f.app,f.endpoint,JSON.createObjectNode().put("expectedRevisionId",revision));});
                go.countDown();save.get(10,TimeUnit.SECONDS);var receipt=publish.get(10,TimeUnit.SECONDS);
                var endpoint=f.second.getEndpoint(f.app,f.endpoint);assertEquals(false,endpoint.get("testCurrent"));
                if(Boolean.TRUE.equals(receipt.get("ok"))) {
                    assertEquals(revision,endpoint.get("publishedRevisionId"));
                    var response=JSON.valueToTree(f.second.openInvoke("GET",f.second.getApp(f.app).get("code")+"/n",JSON.createObjectNode()));
                    assertEquals(1,response.path("rows").get(0).path("n").asInt());
                    try(var connection=pg.connection();var query=connection.prepareStatement("SELECT snapshot_json->'frozenSource'->>'schema' FROM ly_active_route WHERE endpoint_id=?")){query.setObject(1,UUID.fromString(f.endpoint));try(var rows=query.executeQuery()){assertTrue(rows.next());assertEquals("public",rows.getString(1));}}
                } else assertEquals(false,endpoint.get("published"));
            }
        }
    }
    static HttpResponse<String> put(HttpClient client,int port,String path,ObjectNode body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Content-Type","application/json").PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
}
