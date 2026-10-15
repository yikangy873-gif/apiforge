package com.lingye.server.workflow;

import com.lingye.server.RuleException;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.SqlSession;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowEngineTest {
    final ObjectMapper json = new ObjectMapper();
    JsonNode node(String s) { return json.readTree(s); }
    JsonNode prepare(String steps, String mapping) {
        return WorkflowEngine.prepare(node("{\"steps\":"+steps+"}"),node(mapping),"POST","ds",(code,rev)->{throw RuleException.notFound("asset");});
    }
    WorkflowEngine.Result run(JsonNode plan, Session session, boolean formal) {
        return WorkflowEngine.execute(plan,new WorkflowEngine.Request(Map.of("customer",Map.of("id",7)),Map.of(),Map.of(),Map.of("requestId","req-1")),new ScriptExecutor.Limits(5,10,5),session,formal,"structured");
    }
    @Test void nestedBindingAndStepResultsAreTypedAndCommittedOnce() {
        var plan=prepare("""
          [{"name":"customer","type":"sql","sql":"SELECT :id AS id","params":[{"name":"id","type":"integer","required":true}],"bindings":{"id":{"ref":"/request/body/customer/id"}},"output":"one"},
           {"name":"order","type":"sql","sql":"SELECT :owner AS id","params":[{"name":"owner","type":"integer","required":true}],"bindings":{"owner":{"ref":"/steps/customer/data/id"}},"output":"many"}]
          ""","{\"customer\":{\"ref\":\"/steps/customer/data\"},\"orders\":{\"ref\":\"/steps/order/data\"}}");
        Session s=new Session(); var result=run(plan,s,true);
        assertTrue(result.ok(),result.error()); assertTrue(result.committed());
        assertEquals(1,s.begins); assertEquals(1,s.commits); assertEquals(0,s.rollbacks);
        assertEquals(List.of(List.of(7),List.of(7)),s.values);
        assertEquals(7,json.valueToTree(result.body()).path("customer").path("id").asInt());
        assertTrue(json.valueToTree(result.body()).path("orders").isArray());
    }
    @Test void assertionAfterWriteRollsBackWholeCall() {
        var plan=prepare("""
          [{"name":"write","type":"sql","sql":"UPDATE employee SET name='x' WHERE id=1","output":"many"},
           {"name":"check","type":"assert","condition":{"op":"eq","left":{"literal":1},"right":{"literal":2}},"errorMessage":"不允许"}]
          ""","{}");
        Session s=new Session();var result=run(plan,s,true);
        assertFalse(result.ok());assertTrue(result.rolledBack());assertEquals(0,s.commits);assertEquals(1,s.rollbacks);assertEquals("check",result.failedStep());
    }
    @Test void responseMappingFailureBeforeCommitRollsBack() {
        var plan=prepare("[{\"name\":\"write\",\"type\":\"sql\",\"sql\":\"UPDATE employee SET name='x' WHERE id=1\"}]","{\"missing\":{\"ref\":\"/request/body/missing\"}}");
        Session s=new Session();var result=run(plan,s,true);
        assertFalse(result.ok());assertTrue(result.rolledBack());assertEquals(0,s.commits);
    }
    @Test void testsNeverCommitAndSkippedStepsAreVisible() {
        var plan=prepare("""
          [{"name":"skip","type":"sql","sql":"SELECT 1 AS id","condition":{"op":"eq","left":{"literal":1},"right":{"literal":2}}},
           {"name":"last","type":"sql","sql":"SELECT 1 AS id"}]
          ""","{\"ref\":\"/steps/last/data\"}");
        Session s=new Session();var result=run(plan,s,false);
        assertTrue(result.ok());assertTrue(result.rolledBack());assertEquals(0,s.commits);assertEquals(1,s.values.size());assertEquals("skipped",result.steps().getFirst().get("status"));
    }
    @Test void rejectsForwardReferenceDuplicateNamesAndDifferentDatasourceBeforeExecution() {
        assertThrows(RuleException.class,()->prepare("[{\"name\":\"a\",\"type\":\"sql\",\"sql\":\"SELECT :id AS id\",\"bindings\":{\"id\":{\"ref\":\"/steps/b/data/id\"}}}]","{}"));
        assertThrows(RuleException.class,()->prepare("[{\"name\":\"a\",\"type\":\"assert\",\"condition\":{\"op\":\"exists\",\"value\":{\"literal\":1}}},{\"name\":\"a\",\"type\":\"sql\",\"sql\":\"SELECT 1 AS id\"}]","{}"));
        assertThrows(RuleException.class,()->prepare("[{\"name\":\"a\",\"type\":\"sql\",\"datasourceId\":\"other\",\"sql\":\"SELECT 1 AS id\"}]","{}"));
    }
    @Test void freezesReferencedSqlAndEnforcesGetReadOnly() {
        var plan=WorkflowEngine.prepare(node("{\"steps\":[{\"name\":\"a\",\"type\":\"sql\",\"sqlAssetCode\":\"asset\",\"sqlRevision\":2}]}"),node("{}"),"POST","ds",(code,rev)->node("{\"sql\":\"SELECT 1 AS id\",\"datasourceId\":\"ds\",\"params\":[]}"));
        assertEquals("SELECT 1 AS id",plan.path("steps").get(0).path("sql").asString());
        assertThrows(RuleException.class,()->WorkflowEngine.prepare(node("{\"steps\":[{\"name\":\"a\",\"type\":\"sql\",\"sql\":\"DELETE FROM employee WHERE id=1\"}]}"),node("{}"),"GET","ds",(c,r)->null));
    }
    @Test void cumulativeWritesExceedingLimitAreRolledBack() {
        var plan=prepare("[{\"name\":\"a\",\"type\":\"sql\",\"sql\":\"UPDATE employee SET name='x' WHERE id=1\"},{\"name\":\"b\",\"type\":\"sql\",\"sql\":\"UPDATE employee SET name='y' WHERE id=2\"}]","{}");
        Session s=new Session();s.affected=3;var result=run(plan,s,true);
        assertFalse(result.ok());assertTrue(result.rolledBack());assertEquals(0,s.commits);
    }
    @Test void oneOutputRejectsMultipleRows() {
        var plan=prepare("[{\"name\":\"a\",\"type\":\"sql\",\"sql\":\"SELECT 1 AS id\",\"output\":\"one\"}]","{}");
        Session s=new Session();s.rowCount=2;var result=run(plan,s,true);assertFalse(result.ok());assertEquals(0,s.commits);
    }
    @Test void missingAndExplicitNullRemainDifferent() {
        var context=node("{\"request\":{\"body\":{\"x\":null}}}");
        assertNull(WorkflowValues.map(node("{\"ref\":\"/request/body/x\",\"default\":8}"),context));
        assertEquals(8,WorkflowValues.map(node("{\"ref\":\"/request/body/y\",\"default\":8}"),context));
        assertThrows(RuleException.class,()->WorkflowValues.map(node("{\"ref\":\"/request/body/y\"}"),context));
    }
    @Test void getQueryCoercesDeclaredTypeAndHeadersStayAllowlisted() {
        var plan=WorkflowEngine.prepare(node("""
          {"allowedHeaders":["x-tenant"],"steps":[{"name":"lookup","sql":"SELECT :id AS id","params":[{"name":"id","type":"integer","required":true}],"bindings":{"id":{"ref":"/request/query/customer"}},"output":"one"}]}
          """),node("""
          {"id":{"ref":"/steps/lookup/data/id"},"tenant":{"ref":"/request/headers/x-tenant"},"secret":{"ref":"/request/headers/x-secret","default":"hidden"}}
          """),"GET","ds",(c,r)->null);
        Session s=new Session();var result=WorkflowEngine.execute(plan,new WorkflowEngine.Request(Map.of(),Map.of("customer","42"),Map.of("X-Tenant","demo","x-secret","secret"),Map.of()),new ScriptExecutor.Limits(5,10,5),s,true,"structured");
        assertTrue(result.ok(),result.error());assertEquals(42,((Number)s.values.getFirst().getFirst()).intValue());assertEquals("hidden",json.valueToTree(result.body()).path("secret").asString());
    }
    @Test void skippedOutputRequiresExplicitDefault() {
        var plan=prepare("""
          [{"name":"skip","sql":"SELECT 1 AS id","condition":{"op":"eq","left":{"literal":1},"right":{"literal":2}}}]
          ""","{\"ref\":\"/steps/skip/data\"}");
        Session session=new Session();var result=run(plan,session,true);
        assertFalse(result.ok());assertEquals("response",result.failedStep());assertEquals(0,session.commits);assertTrue(result.rolledBack());
    }
    @Test void skippedOutputUsesExplicitDefault() {
        var plan=prepare("""
          [{"name":"skip","sql":"SELECT 1 AS id","condition":{"op":"eq","left":{"literal":1},"right":{"literal":2}}}]
          ""","{\"ref\":\"/steps/skip/data\",\"default\":[]} ");
        Session session=new Session();var result=run(plan,session,true);
        assertTrue(result.ok(),result.error());assertEquals(List.of(),result.body());assertEquals("skipped",result.steps().getFirst().get("status"));assertTrue(result.steps().getFirst().containsKey("data"));
    }
    @Test void optionalSqlBindingCannotSilentlyConsumeSkippedOutputWithoutDefault() {
        var plan=prepare("""
          [{"name":"skip","type":"sql","sql":"SELECT 1 AS id","condition":{"op":"eq","left":{"literal":1},"right":{"literal":2}}},
           {"name":"last","type":"sql","sql":"SELECT :x AS id","params":[{"name":"x","type":"integer","required":false,"nullable":true}],"bindings":{"x":{"ref":"/steps/skip/data"}}}]
          ""","{\"ref\":\"/steps/last/data\"}");
        Session session=new Session();var result=run(plan,session,true);
        assertFalse(result.ok());assertTrue(result.rolledBack());assertEquals(0,session.commits);assertEquals(0,session.values.size());
    }
    @Test void readOnlyFailureDoesNotClaimRollbackWhenRollbackFails() {
        var plan=prepare("[{\"name\":\"read\",\"sql\":\"SELECT 1 AS id\"}]","{}");
        Session session=new Session() {
            @Override public QueryResult execute(String sql,List<Object> values,int timeout,int max) { throw new com.lingye.server.sql.SqlFault(com.lingye.server.sql.SqlFault.Kind.DISCONNECT,"连接中断"); }
            @Override public boolean rollback() { rollbacks++; return false; }
        };
        var result=run(plan,session,false);
        assertFalse(result.ok());assertFalse(result.rolledBack());assertEquals("unknown",result.transactionStatus());
    }
    static class Session implements SqlSession {
        int begins,commits,rollbacks,closes,affected=1,rowCount=1;
        List<List<Object>> values=new ArrayList<>();
        public void begin(int t){begins++;} public void commit(){commits++;} public boolean rollback(){rollbacks++;return true;}public void close(){closes++;}
        public QueryResult execute(String sql,List<Object> p,int timeout,int max){values.add(new ArrayList<>(p)); if(sql.startsWith("UPDATE"))return new QueryResult(List.of(),List.of(),affected,false);List<List<Object>> rows=new ArrayList<>();for(int i=0;i<rowCount;i++)rows.add(List.of(p.isEmpty()?1:p.getFirst()));return new QueryResult(List.of("id"),rows,-1,true);}
    }
}
