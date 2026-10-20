package com.lingye.server.transform;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class BusinessGroovyTest {
  private Object run(String source) {
    return BusinessGroovy.evaluate(
        source,
        new BusinessGroovy.Context(
            Map.of("body", Map.of("items", List.of(2, 3))),
            Map.of(),
            List.of(),
            "local",
            Long.MAX_VALUE,
            null,
            null));
  }

  @Test
  void classHelpersFieldsLoopsAndClosure() {
    String s =
        """
class Synthetic {
 static final String PREFIX = 'n'
 int counter = 0
 def invoke(Map params, String currentEnv) {
  List result = []
  for (int i = 0; i < params.items.size(); i++) { result.add(doubleIt(params.items.get(i))) }
  result.each { counter++ }
  return [items:result, count:counter, env:currentEnv, prefix:PREFIX]
 }
 private int doubleIt(int n) { return n * 2 }
}
""";
    assertDoesNotThrow(() -> BusinessGroovy.validate(s));
    assertEquals(Map.of("items", List.of(4, 6), "count", 2, "env", "local", "prefix", "n"), run(s));
    assertEquals(run(s), run(s));
  }

  @Test
  void catchesBusinessErrorsAndSupportsDatesJson() {
    assertEquals(
        Map.of("json", "{\"v\":1}", "year", "2026", "error", "bad"),
        run(
            """
import groovy.json.JsonGenerator
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
def json = new JsonGenerator.Options().disableUnicodeEscaping().build()
def error = ''
try { throw new IllegalArgumentException('bad') } catch (Exception e) { error = e.getMessage() }
return [json:json.toJson([v:1]),year:LocalDateTime.parse('2026-01-01T00:00:00').format(DateTimeFormatter.ofPattern('uuuu')),error:error]
"""));
  }

  @Test
  void rejectsCapabilitiesAndFatalBudgets() {
    for (String s :
        List.of(
            "import java.io.File\nreturn [:]",
            "class A { def invoke(Map p,String e){ return [x:System.exit(0)] } }",
            "import java.time.LocalDateTime\nreturn [x:params.getClass()]"))
      assertThrows(RuntimeException.class, () -> BusinessGroovy.validate(s));
    assertThrows(
        RuntimeException.class,
        () ->
            run(
                "class A { def invoke(Map p,String e){ try { while(true) {} } catch(Exception x) {"
                    + " return [:] } } }"));
  }

  @Test
  void controlledDatabaseTransactionsArraysAndImports() {
    List<String> calls = new ArrayList<>();
    BusinessGroovy.Database db =
        new BusinessGroovy.Database() {
          public List<Map<String, Object>> query(String sql, Map<String, Object> p) {
            calls.add("query");
            return List.of(Map.of("id", 5L));
          }

          public int update(String sql, Map<String, Object> p) {
            calls.add("update");
            assertInstanceOf(java.sql.Timestamp.class, p.get("time"));
            return 1;
          }

          public List<Integer> batch(String sql, List<Map<String, Object>> rows) {
            calls.add("batch");
            return List.of(-2, 1);
          }

          public Object transaction(int p, int i, java.util.function.Supplier<Object> body) {
            assertEquals(3, p);
            assertEquals(2, i);
            calls.add("tx");
            return body.get();
          }
        };
    String script =
        """
import com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil
import groovy.json.JsonGenerator
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
class Demo {
 static final JsonGenerator JSON = new JsonGenerator.Options().disableUnicodeEscaping().build()
 static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern('uuuu-MM-dd HH:mm:ss').withResolverStyle(ResolverStyle.STRICT)
 def invoke(Map params,String currentEnv) {
  DataSource source=OrchestrationContextUtil.getContext().getDataSource('default')
  NamedParameterJdbcTemplate jdbc=new NamedParameterJdbcTemplate(source)
  TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(source))
  tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
  tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED)
  return tx.execute {
   List<Map<String,Object>> rows=jdbc.queryForList('select id from synthetic',[:])
   Long id=((Number)rows.get(0).get('id')).longValue()
   Map[] values=[[id:id],[id:id+1]].toArray(new Map[2])
   int[] effects=jdbc.batchUpdate('insert into synthetic values (:id)',values)
   int count=0
   for(int effect:effects) { if(effect>0 || effect==java.sql.Statement.SUCCESS_NO_INFO) { count++ } }
   jdbc.update('update synthetic set created_at=:time',[time:Timestamp.valueOf(LocalDateTime.parse('2026-01-01 00:00:00',FMT))])
   String result='count'; result += count
   return [result:result,json:JSON.toJson([id:id]),kind:className()]
  }
 }
 String className() { try { throw new IllegalArgumentException('x') } catch(Exception e) { return e.getClass().getSimpleName() } }
}
""";
    assertTrue(BusinessGroovy.usesDatabase(script));
    assertFalse(BusinessGroovy.usesHttp(script));
    assertEquals(
        Map.of("result", "count2", "json", "{\"id\":5}", "kind", "IllegalArgumentException"),
        BusinessGroovy.evaluate(
            script,
            new BusinessGroovy.Context(
                Map.of(), Map.of(), List.of(), "local", Long.MAX_VALUE, db, null)));
    assertEquals(List.of("tx", "query", "batch", "update"), calls);
  }

  @Test
  void fullGetQueryAndTopLevelBindingsRemainDistinct() {
    String script =
        "class Demo { def invoke(Map p,String env) { return [value:p.value,env:env] } }";
    assertEquals(
        Map.of("value", 7, "env", "dev"),
        BusinessGroovy.evaluate(
            script,
            new BusinessGroovy.Context(
                Map.of("method", "GET", "body", Map.of("value", 1), "query", Map.of("value", 7)),
                Map.of("value", 8),
                List.of(),
                "dev",
                Long.MAX_VALUE,
                null,
                null)));
    assertEquals(
        Map.of("value", 8),
        BusinessGroovy.evaluate(
            "import java.sql.Timestamp\nreturn params",
            new BusinessGroovy.Context(
                Map.of("body", Map.of("value", 1)),
                Map.of("value", 8),
                List.of(),
                "dev",
                Long.MAX_VALUE,
                null,
                null)));
  }

  @Test
  void fatalPolicyAndTimeoutCannotBeCaught() {
    String script =
        "import java.sql.Timestamp\n"
            + "try { return http.request([url:'https://example.invalid']) } catch(Exception e) {"
            + " return [swallowed:true] }";
    var c =
        new BusinessGroovy.Context(
            Map.of(),
            Map.of(),
            List.of(),
            "local",
            Long.MAX_VALUE,
            null,
            opts -> {
              throw com.lingye.server.RuleException.bad("denied", "responseScript");
            });
    assertTrue(BusinessGroovy.usesHttp(script));
    assertThrows(com.lingye.server.RuleException.class, () -> BusinessGroovy.evaluate(script, c));
    assertThrows(
        com.lingye.server.RuleException.class,
        () ->
            BusinessGroovy.evaluate(
                script,
                new BusinessGroovy.Context(Map.of(), Map.of(), List.of(), "local", 0, null, null)));
  }

  @Test
  void rejectsReflectionAnnotationsRegexAndOversizedCollections() {
    for (String s :
        List.of(
            "import java.sql.Timestamp\nreturn [x:new System()]",
            "@groovy.transform.CompileStatic class Demo { def invoke(Map p,String e) { return [:] }"
                + " }",
            "import java.sql.Timestamp\nreturn [x:params.class]",
            "import java.sql.Timestamp\nreturn [x:params.metaClass]"))
      assertThrows(RuntimeException.class, () -> BusinessGroovy.validate(s));
    assertThrows(
        com.lingye.server.RuleException.class,
        () -> run("import java.sql.Timestamp\nreturn [v:'abc'.replaceAll('(a+)+', '')]"));
    assertThrows(
        com.lingye.server.RuleException.class,
        () -> run("import java.sql.Timestamp\ndef a=[:]; a.self=a; return a"));
    assertThrows(
        com.lingye.server.RuleException.class,
        () ->
            run(
                "class Demo { def invoke(Map p,String e) { try { return invoke(p,e) }"
                    + " catch(Exception x) { return [:] } } }"));
  }

  @Test
  void fatalLimitsCannotBeHiddenByFinallyAndArrayAllocationIsBounded() {
    assertThrows(
        com.lingye.server.RuleException.class,
        () ->
            run(
                "import java.sql.Timestamp\n"
                    + "try { def data = new int[1000000000]; return [:] } catch(Exception e) {"
                    + " return [:] } finally { return [hidden:true] }"));
    assertThrows(
        com.lingye.server.RuleException.class,
        () ->
            run(
                "class A { static final List DATA = new int[1000000000]; def invoke(Map p,String"
                    + " e){ return [:] } }"));
    assertEquals(
        Map.of("v", 2),
        run("import java.sql.Timestamp\ntry { return [v:1] } finally { return [v:2] }"));
    assertEquals(
        Map.of("v", List.of(0, 0)), run("import java.sql.Timestamp\nreturn [v:new int[2]]"));
  }

  @Test
  void finallyRunsForUncaughtBusinessFailureButNotFatal() {
    assertEquals(
        Map.of("v", 2),
        run(
            "import java.sql.Timestamp\n"
                + "try { throw new IllegalArgumentException('bad') } finally { return [v:2] }"));
    assertEquals(
        Map.of("v", 3),
        run(
            "import java.sql.Timestamp\n"
                + "def v=0; try { try { throw new IllegalArgumentException('bad') } finally { v=3 }"
                + " } catch(Exception e) {} ; return [v:v]"));
  }

  @Test
  void compoundConcatenationAndExtremeNumericExponentsAreRejected() {
    assertThrows(
        com.lingye.server.RuleException.class,
        () ->
            run(
                "class Demo { def invoke(Map p,String e) { String s='x'; for(int i=0;i<19;i++) { s"
                    + " += s }; return [:] } }"));
    for (String value : List.of("1e100000000", "1e-100000000")) {
      assertThrows(
          com.lingye.server.RuleException.class,
          () ->
              BusinessGroovy.validate(
                  "class Demo { def invoke(Map p,String e) { return [v:" + value + "] } }"));
      assertThrows(
          com.lingye.server.RuleException.class,
          () ->
              BusinessGroovy.evaluate(
                  "import java.sql.Timestamp\nreturn params",
                  new BusinessGroovy.Context(
                      Map.of(),
                      Map.of("v", new java.math.BigDecimal(value)),
                      List.of(),
                      "local",
                      Long.MAX_VALUE,
                      null,
                      null)));
    }
  }
}
