package com.lingye.server.sql;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PreCommitResponseTest {
    @Test void responseFailureRollsBackBeforeFormalCommit() {
        Session s=new Session();
        var report=ScriptExecutor.execute(ScriptPolicy.prepare("UPDATE employee SET name='x' WHERE id=1","POST",null),Map.of(),new ScriptExecutor.Limits(5,10,1),s,true,r->{throw new IllegalArgumentException("映射错误");});
        assertFalse(report.ok());assertTrue(report.rolledBack());assertEquals(0,s.commits);assertEquals(1,s.rollbacks);
    }
    static class Session implements SqlSession {
        int commits,rollbacks;
        public void begin(int t){}public void commit(){commits++;}public boolean rollback(){rollbacks++;return true;}public void close(){}
        public QueryResult execute(String sql,List<Object> p,int t,int m){return new QueryResult(List.of(),List.of(),1,false);}
    }
}
