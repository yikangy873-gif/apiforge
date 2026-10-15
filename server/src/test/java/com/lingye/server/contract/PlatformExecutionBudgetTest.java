package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class PlatformExecutionBudgetTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();
    long acquisitionMillis;
    int begins, queries, closes;
    String app, endpoint;
    Platform setup() {
        var p = new Platform(dir, r -> ConnectionTester.Probe.ok("16",16,true), new VersionRegistry(dir.resolve("versions.json")), (s,k,t) -> {
            try { Thread.sleep(acquisitionMillis); } catch (InterruptedException e) { throw new RuntimeException(e); }
            return new SqlSession() {
                public void begin(int t) { begins++; }
                public QueryResult execute(String sql,List<Object> params,int t,int max) { queries++; return new QueryResult(List.of("n"),List.of(List.of(1)),-1,true); }
                public void commit() {}
                public boolean rollback() { return true; }
                public void close() { closes++; }
            };
        });
        var source=json.valueToTree(Map.of("name","source","host","localhost","database","postgres","schema","public","username","test","password","fixture"));
        p.testConnection(source); String ds=(String)p.createSource(source).get("id");
        app=(String)p.createApp(json.valueToTree(Map.of("name","budget","code","budget"))).get("id");
        endpoint=(String)p.createEndpoint(app,json.valueToTree(Map.of("name","query","path","/query","method","GET","datasourceId",ds,"timeoutSec",1,"sql","SELECT 1 AS n"))).get("id");
        return p;
    }
    @Test void scriptTestCountsAcquisitionAndReportsTransactionNotStarted() {
        try(var p=setup()) {
            acquisitionMillis=1100;
            var result=p.testEndpoint(app,endpoint,json.createObjectNode());
            assertEquals("failed",result.get("outcome"));
            assertEquals("not_started",result.get("transactionStatus"));
            assertEquals("timeout",result.get("limitExceeded"));
            assertEquals(0,begins); assertEquals(0,queries); assertTrue(closes >= 1);
        }
    }
    @Test void publishedScriptCannotRestartItsBudgetAfterAcquisition() {
        try(var p=setup()) {
            assertEquals("passed",p.testEndpoint(app,endpoint,json.createObjectNode()).get("outcome"));
            assertEquals(true,p.publish(app,endpoint).get("ok"));
            begins=queries=closes=0; acquisitionMillis=1100;
            var error=assertThrows(RuleException.class,()->p.openInvoke("GET","budget/query",json.createObjectNode()));
            assertEquals(504,error.status); assertEquals("TIMEOUT",error.resolvedCode());
            assertEquals(0,begins); assertEquals(0,queries); assertTrue(closes >= 1);
        }
    }
}
