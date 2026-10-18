package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ProofConcurrencyTest {
    @Test void sourceSnapshotRemainsStableWhileAnotherThreadSaves(@TempDir Path dir) throws Exception {
        var mapper=new ObjectMapper();var opened=new CountDownLatch(1);var resume=new CountDownLatch(1);
        var captured=new AtomicReference<String>();
        try(var p=new Platform(dir,req->ConnectionTester.Probe.ok("16",16,true),new VersionRegistry(dir.resolve("versions.json")),(source,secrets,timeout)->new SqlSession(){
            public void begin(int timeout){}
            public QueryResult execute(String sql,List<Object> params,int timeout,int maxRows){
                opened.countDown();try {assertTrue(resume.await(5,TimeUnit.SECONDS));} catch(InterruptedException e){throw new RuntimeException(e);}
                captured.set(source.host);return new QueryResult(List.of("n"),List.of(List.of(1)),-1,true);
            }
            public void commit(){} public boolean rollback(){return true;} public void close(){}
        })) {
            String app=(String)p.createApp(mapper.valueToTree(Map.of("name","race","code","race"))).get("id");
            p.testConnection(mapper.valueToTree(ProofIsolationTest.source("first")));
            String source=(String)p.createSource(mapper.valueToTree(ProofIsolationTest.source("first"))).get("id");
            String id=(String)p.createEndpoint(app,mapper.valueToTree(Map.of("name","race","path","/race","datasourceId",source,"sql","SELECT 1 AS n"))).get("id");
            try(var executor=Executors.newSingleThreadExecutor()) {
                var pending=executor.submit(()->p.testEndpoint(app,id,mapper.createObjectNode()));
                try {
                    assertTrue(opened.await(5,TimeUnit.SECONDS));
                    p.testConnection(mapper.valueToTree(ProofIsolationTest.source("second")));
                    p.updateSource(source,((tools.jackson.databind.node.ObjectNode)mapper.valueToTree(ProofIsolationTest.source("second"))).put("rowVersion", ((Number)p.getSource(source).get("rowVersion")).longValue()));
                } finally {resume.countDown();}
                assertEquals(true,pending.get(5,TimeUnit.SECONDS).get("draft"));
                assertEquals("first",captured.get());
                assertEquals(false,p.publish(app,id).get("ok"));
            }
        }
    }
}
