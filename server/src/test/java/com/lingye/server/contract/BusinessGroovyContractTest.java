package com.lingye.server.contract;

import static org.junit.jupiter.api.Assertions.*;

import com.lingye.server.datasource.*;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class BusinessGroovyContractTest {
  final ObjectMapper json = new ObjectMapper();
  final AtomicInteger commits = new AtomicInteger(), rollbacks = new AtomicInteger();
  boolean rollbackOk = true;
  final List<String> openedHosts = new ArrayList<>();

  Platform platform(Path dir) {
    return new Platform(
        dir,
        req -> ConnectionTester.Probe.ok("16", 16, true),
        new VersionRegistry(dir.resolve("versions.json")),
        (s, k, t) ->
            new SqlSession() {
              public void begin(int t) {
                openedHosts.add(s.host);
              }

              public QueryResult execute(String sql, List<Object> values, int t, int max) {
                return new QueryResult(List.of(), List.of(), 1, false);
              }

              public void commit() {
                commits.incrementAndGet();
              }

              public boolean rollback() {
                rollbacks.incrementAndGet();
                return rollbackOk;
              }

              public void close() {}
            });
  }

  ObjectNode config(String script) {
    return json.createObjectNode()
        .put("name", "business")
        .put("path", "/business")
        .put("method", "POST")
        .put("sql", "")
        .put("responseScript", script);
  }

  static final String JDBC_SCRIPT =
      """
import com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
class Handler {
  def invoke(Map params, String currentEnv) {
    def source = OrchestrationContextUtil.getContext().getDataSource('default')
    def jdbc = new NamedParameterJdbcTemplate(source)
    def tx = new TransactionTemplate(new DataSourceTransactionManager(source))
    return tx.execute {
      def count = jdbc.update('INSERT INTO demo (name) VALUES (:name)', [name: params.data.name])
      return [count: count, env: currentEnv]
    }
  }
}
""";

  @Test
  void classEntryReceivesWholeBodyAndSurvivesPublish(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app =
          (String) p.createApp(json.valueToTree(Map.of("name", "biz", "code", "biz"))).get("id");
      String id =
          (String)
              p.createEndpoint(
                      app,
                      config(
                          """
import groovy.json.JsonGenerator
class Handler {
  private String name(Map p) { return p.data.name }
  def invoke(Map params, String currentEnv) { return [name: name(params), env: currentEnv] }
}
"""))
                  .get("id");
      var test =
          p.testEndpoint(app, id, json.readTree("{\"payload\":{\"data\":{\"name\":\"hello\"}}}"));
      assertEquals("passed", test.get("outcome"), test.toString());
      assertEquals(
          "hello",
          json.valueToTree(test).path("responsePreview").path("body").path("name").asString());
      assertEquals(true, p.publish(app, id).get("ok"));
      var call =
          p.openHttp(
              "POST",
              "/api/open/biz/business",
              "{\"data\":{\"name\":\"live\"}}",
              null,
              Map.of(),
              "fixture",
              "class");
      assertEquals("live", json.valueToTree(call.body()).path("name").asString());
      assertEquals(0, commits.get());
    }
  }

  @Test
  void boundDatasourceIsUsedForTestPublishedAndHistoricalTransactions(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app =
          (String) p.createApp(json.valueToTree(Map.of("name", "biz", "code", "biz"))).get("id");
      var source = json.valueToTree(ProofIsolationTest.source("biz"));
      p.testConnection(source);
      String ds = (String) p.createSource(source).get("id");
      String id =
          (String) p.createEndpoint(app, config(JDBC_SCRIPT).put("datasourceId", ds)).get("id");
      var input = json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"}}}");
      var test = p.testEndpoint(app, id, input);
      assertEquals("passed", test.get("outcome"), test.toString());
      assertEquals(true, test.get("rolledBack"));
      assertEquals(0, commits.get());
      assertEquals(1, rollbacks.get());
      assertEquals(true, p.publish(app, id).get("ok"));
      p.openHttp(
          "POST",
          "/api/open/biz/business",
          "{\"data\":{\"name\":\"live\"}}",
          null,
          Map.of(),
          "fixture",
          "jdbc");
      assertEquals(1, commits.get());
      var revision = (String) p.getEndpoint(app, id).get("revisionId");
      assertEquals("passed", p.testRevision(app, id, revision, input).get("outcome"));
      assertEquals(2, rollbacks.get());
    }
  }

  String createSource(Platform p, String host) {
    var source = json.valueToTree(ProofIsolationTest.source(host));
    p.testConnection(source);
    return (String) p.createSource(source).get("id");
  }

  String createApp(Platform p) {
    return (String) p.createApp(json.valueToTree(Map.of("name", "biz", "code", "biz"))).get("id");
  }

  @Test
  void unsavedSqlCannotBeCombinedWithBusinessScript(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app = createApp(p), ds = createSource(p, "first");
      String id =
          (String) p.createEndpoint(app, config(JDBC_SCRIPT).put("datasourceId", ds)).get("id");
      var result = p.testEndpoint(app, id, json.createObjectNode().put("sql", "SELECT 1"));
      assertEquals("failed", result.get("outcome"));
      assertTrue(result.get("message").toString().contains("SQL 编辑框保持为空"));
      assertEquals(0, commits.get());
      assertEquals(0, rollbacks.get());
    }
  }

  @Test
  void rollbackUnknownIsUnknownForNormalAndHistoricalTrials(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app = createApp(p), ds = createSource(p, "first");
      String id =
          (String) p.createEndpoint(app, config(JDBC_SCRIPT).put("datasourceId", ds)).get("id");
      var input = json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"}}}");
      assertEquals("passed", p.testEndpoint(app, id, input).get("outcome"));
      assertEquals(true, p.publish(app, id).get("ok"));
      String rev = (String) p.getEndpoint(app, id).get("revisionId");
      rollbackOk = false;
      for (var result :
          List.of(p.testEndpoint(app, id, input), p.testRevision(app, id, rev, input))) {
        assertEquals("unknown", result.get("outcome"), result.toString());
        assertEquals("unknown", result.get("transactionStatus"));
        assertEquals(false, result.get("rolledBack"));
        assertEquals(false, result.get("committed"));
        assertEquals("TRANSACTION_UNKNOWN", result.get("code"));
      }
      assertEquals(false, p.publish(app, id).get("ok"));
    }
  }

  @Test
  void businessFailureReportsConfirmedRollback(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app = createApp(p), ds = createSource(p, "first");
      String script =
          JDBC_SCRIPT.replace(
              "return [count: count, env: currentEnv]",
              "throw new IllegalArgumentException('synthetic rejection')");
      String id = (String) p.createEndpoint(app, config(script).put("datasourceId", ds)).get("id");
      var result =
          p.testEndpoint(app, id, json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"}}}"));
      assertEquals("failed", result.get("outcome"), result.toString());
      assertEquals("rolled_back", result.get("transactionStatus"));
      assertEquals(true, result.get("rolledBack"));
    }
  }

  @Test
  void getClassEntryReceivesUnmappedQueryFields(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app = createApp(p);
      String id =
          (String)
              p.createEndpoint(
                      app,
                      config(
                              "class Handler { def invoke(Map p,String env) { return"
                                  + " [extra:p.extra] } }")
                          .put("method", "GET"))
                  .get("id");
      assertEquals(
          "passed",
          p.testEndpoint(app, id, json.readTree("{\"payload\":{\"extra\":\"trial\"}}"))
              .get("outcome"));
      assertEquals(true, p.publish(app, id).get("ok"));
      var result =
          p.openHttp(
              "GET",
              "/api/open/biz/business",
              null,
              "extra=full-query",
              Map.of(),
              "fixture",
              "get");
      assertEquals("full-query", json.valueToTree(result.body()).path("extra").asString());
      String rev = (String) p.getEndpoint(app, id).get("revisionId");
      var trial =
          p.testRevision(app, id, rev, json.readTree("{\"query\":{\"extra\":\"history\"}}"));
      assertEquals(
          "history",
          json.valueToTree(trial).path("responsePreview").path("body").path("extra").asString());
    }
  }

  @Test
  void sourceChangeInvalidatesProofButPublishedAndHistoryUseFrozenSource(@TempDir Path dir) {
    try (var p = platform(dir)) {
      String app = createApp(p), ds = createSource(p, "first");
      String id =
          (String) p.createEndpoint(app, config(JDBC_SCRIPT).put("datasourceId", ds)).get("id");
      var input = json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"}}}");
      assertEquals("passed", p.testEndpoint(app, id, input).get("outcome"));
      assertEquals(true, p.publish(app, id).get("ok"));
      String rev = (String) p.getEndpoint(app, id).get("revisionId");
      var changed = (ObjectNode) json.valueToTree(ProofIsolationTest.source("second"));
      p.testConnection(changed);
      changed.put("rowVersion", ((Number) p.getSource(ds).get("rowVersion")).longValue());
      p.updateSource(ds, changed);
      assertEquals(false, p.getEndpoint(app, id).get("testCurrent"));
      assertEquals(false, p.publish(app, id).get("ok"));
      openedHosts.clear();
      p.openHttp(
          "POST",
          "/api/open/biz/business",
          "{\"data\":{\"name\":\"live\"}}",
          null,
          Map.of(),
          "fixture",
          "frozen");
      assertEquals("passed", p.testRevision(app, id, rev, input).get("outcome"));
      assertEquals(List.of("first", "first"), openedHosts);
      assertEquals("passed", p.testEndpoint(app, id, input).get("outcome"));
      assertEquals("second", openedHosts.getLast());
    }
  }

  @Test
  void legacyMixedSnapshotsAreRejectedBeforeExecuting(@TempDir Path dir) throws Exception {
    String app, id, rev;
    try (var p = platform(dir)) {
      app = createApp(p);
      String ds = createSource(p, "first");
      id = (String) p.createEndpoint(app, config(JDBC_SCRIPT).put("datasourceId", ds)).get("id");
      p.testEndpoint(app, id, json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"}}}"));
      p.publish(app, id);
      rev = (String) p.getEndpoint(app, id).get("revisionId");
    }
    var file = dir.resolve("contract-catalog.json");
    var catalog = (ObjectNode) json.readTree(java.nio.file.Files.readString(file));
    var endpoint = (ObjectNode) catalog.path("endpoints").get(0);
    ((ObjectNode) endpoint.path("publishedSnapshot")).put("sql", "SELECT 1");
    for (var snapshot : endpoint.path("revisionHistory"))
      ((ObjectNode) snapshot).put("sql", "SELECT 1");
    java.nio.file.Files.writeString(file, json.writeValueAsString(catalog));
    openedHosts.clear();
    try (var p = platform(dir)) {
      var result =
          p.openHttp("POST", "/api/open/biz/business", "{}", null, Map.of(), "fixture", "legacy");
      assertEquals(400, result.status());
      assertEquals("failed", p.testRevision(app, id, rev, json.createObjectNode()).get("outcome"));
      assertTrue(openedHosts.isEmpty());
    }
  }
}
