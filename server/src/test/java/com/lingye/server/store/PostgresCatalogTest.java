package com.lingye.server.store;

import com.lingye.server.contract.Platform;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class PostgresCatalogTest {
    @TempDir Path dir;
    @Test void twoPlatformsShareCommittedCatalogWithoutFileCopies() throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            var factory = Platform.class.getMethod("openPostgres", Path.class, String.class, String.class, String.class);
            Platform first = (Platform)factory.invoke(null, dir.resolve("a"), url, "lingye", "fixture-password");
            Platform second = (Platform)factory.invoke(null, dir.resolve("a"), url, "lingye", "fixture-password");
            first.createApp(new ObjectMapper().readTree("{\"name\":\"应用\",\"code\":\"test\"}"));
            assertEquals(1, second.listApps().size());
            assertFalse(java.nio.file.Files.exists(dir.resolve("a/contract-catalog.json")));
            try(var c=pg.connection(); var s=c.createStatement(); var rows=s.executeQuery("select count(*) from ly_app")) {
                rows.next(); assertEquals(1, rows.getInt(1));
            }
        }
    }
    @Test void simultaneousSameVersionUpdatesHaveOneWinnerAndRelationalDraftIsAuthoritative() throws Exception {
        try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
            String url="jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres";
            ObjectMapper json=new ObjectMapper();
            try(Platform a=Platform.openPostgres(dir.resolve("catalog"),url,"lingye","fixture-password");Platform b=Platform.openPostgres(dir.resolve("catalog"),url,"lingye","fixture-password")) {
                String app=(String)a.createApp(json.readTree("{\"name\":\"demo\",\"code\":\"demo\"}")).get("id");
                var body=json.readTree("{\"name\":\"query\",\"path\":\"/query\",\"method\":\"GET\",\"sql\":\"SELECT 1 AS n\",\"params\":[]}");
                String ep=(String)a.createEndpoint(app,body).get("id");
                var latch=new java.util.concurrent.CountDownLatch(1);
                try(var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var tasks=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                    for(Platform platform:java.util.List.of(a,b))tasks.add(executor.submit(()->{latch.await();try{platform.updateEndpoint(app,ep,json.readTree("{\"name\":\"query\",\"path\":\"/query\",\"method\":\"GET\",\"sql\":\"SELECT 2 AS n\",\"params\":[],\"rowVersion\":1}"));return true;}catch(com.lingye.server.RuleException e){assertEquals(409,e.status);return false;}}));
                    latch.countDown();int winners=0;for(var task:tasks)if(task.get())winners++;assertEquals(1,winners);
                }
                assertEquals(2L,((Number)b.getEndpoint(app,ep).get("rowVersion")).longValue());
                try(var c=pg.connection();var q=c.prepareStatement("UPDATE ly_endpoint_revision SET sql_text='SELECT 3 AS n' WHERE id=(SELECT revision_id FROM ly_endpoint_draft WHERE endpoint_id=?)")){q.setObject(1,java.util.UUID.fromString(ep));q.executeUpdate();}
                assertEquals("SELECT 3 AS n",a.getEndpoint(app,ep).get("sql"));
            }
        }
    }
    @Test void businessTestReleasesMetadataLockAndRejectsProofForConcurrentEdit()throws Exception {
        try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
            var repo=new PostgresCatalogRepository("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres","lingye","fixture-password");
            var entered=new java.util.concurrent.CountDownLatch(1);var finish=new java.util.concurrent.CountDownLatch(1);
            var versions=new com.lingye.server.datasource.VersionRegistry(dir.resolve("versions.json"));
            Platform.SessionOpener opener=(source,secrets,timeout)->new com.lingye.server.sql.SqlSession(){
                public void begin(int timeout){}
                public QueryResult execute(String sql,java.util.List<Object> params,int timeout,int maxRows){entered.countDown();try{assertTrue(finish.await(10,java.util.concurrent.TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}return new QueryResult(java.util.List.of("n"),java.util.List.of(java.util.List.of(1)),-1,true);}
                public void commit(){}public boolean rollback(){return true;}public void close(){}
            };
            com.lingye.server.datasource.ConnectionTester tester=request->com.lingye.server.datasource.ConnectionTester.Probe.ok("16.14",16,true);
            try(Platform a=new Platform(dir.resolve("catalog"),tester,versions,opener,repo);Platform b=new Platform(dir.resolve("catalog"),tester,versions,opener,repo)) {
                ObjectMapper json=new ObjectMapper();
                String app=(String)a.createApp(json.readTree("{\"name\":\"demo\",\"code\":\"demo\"}")).get("id");
                var source=json.readTree("{\"name\":\"pg\",\"host\":\"127.0.0.1\",\"database\":\"postgres\",\"schema\":\"public\",\"username\":\"lingye\",\"password\":\"fixture-password\"}");
                a.testConnection(source);String ds=(String)a.createSource(source).get("id");
                var body=json.createObjectNode().put("name","query").put("path","/query").put("method","GET").put("datasourceId",ds).put("sql","SELECT 1 AS n");body.putArray("params");
                String ep=(String)a.createEndpoint(app,body).get("id");
                try(var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var testing=executor.submit(()->a.testEndpoint(app,ep,json.createObjectNode()));
                    assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    try {var editing=executor.submit(()->b.updateEndpoint(app,ep,body.deepCopy().put("sql","SELECT 2 AS n").put("rowVersion",1)));editing.get(2,java.util.concurrent.TimeUnit.SECONDS);}
                    finally{finish.countDown();}
                    assertEquals(true,testing.get().get("draft"));
                    assertEquals("untested",b.getEndpoint(app,ep).get("testStatus"));
                }
            }
        }
    }
}
