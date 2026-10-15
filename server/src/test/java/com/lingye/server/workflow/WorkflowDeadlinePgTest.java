package com.lingye.server.workflow;

import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowDeadlinePgTest {
    @Test void workflowUsesSubsecondBudgetRemainingAfterAcquisition(@TempDir Path dir) throws Exception {
        var json=new ObjectMapper();
        var plan=WorkflowEngine.prepare(json.readTree("""
                {"steps":[{"name":"slow","sql":"SELECT pg_sleep(0.65) AS waited"}]}
                """),json.readTree("{}"),"POST","ds",(c,r)->null);
        try(var pg=new IsolatedPostgres(dir)) {
            long deadline=System.nanoTime()+300_000_000L;
            var session=new JdbcSqlSession(pg.connection(),"public");
            Thread.sleep(100);
            long started=System.nanoTime();
            var result=WorkflowEngine.execute(plan,new WorkflowEngine.Request(Map.of(),Map.of(),Map.of(),Map.of()),
                    new ScriptExecutor.Limits(1,10,10),session,true,"structured",deadline);
            assertFalse(result.ok());assertEquals("TIMEOUT",result.code());assertTrue(result.rolledBack());
            assertEquals("rolled_back",result.transactionStatus());
            assertTrue((System.nanoTime()-started)/1_000_000<500,"Workflow must share the original deadline with JDBC");
        }
    }
}
