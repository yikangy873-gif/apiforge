package com.lingye.server.contract;

import static org.junit.jupiter.api.Assertions.*;

import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class BusinessGroovyPostgresTest {
  final ObjectMapper json = new ObjectMapper();
  static final String SCRIPT =
      """
import com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
class Handler {
  def invoke(Map params, String currentEnv) {
    def source = OrchestrationContextUtil.getContext().getDataSource('default')
    def jdbc = new NamedParameterJdbcTemplate(source)
    def tx = new TransactionTemplate(new DataSourceTransactionManager(source))
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED)
    try {
      return tx.execute {
        def ids = jdbc.queryForList("SELECT nextval('demo_ids') AS id FROM generate_series(1, :count)", [count: 2])
        def rows = [[id: ids[0].id, name: params.name], [id: ids[1].id, name: params.name]]
        int[] counts = jdbc.batchUpdate('INSERT INTO demo (id, name) VALUES (:id, :name)', rows.toArray(new Map[rows.size()]))
        if (params.fail == true) { throw new IllegalArgumentException('fixture rejection') }
        return [ok: true, count: counts.size()]
      }
    } catch (Exception failure) {
      tx.execute {
        jdbc.update('INSERT INTO audit (message) VALUES (:message)', [message: failure.getMessage()])
        return null
      }
      return [ok: false]
    }
  }
}
""";

  long count(IsolatedPostgres pg, String table) throws Exception {
    try (var c = pg.connection();
        var q = c.createStatement();
        var r = q.executeQuery("SELECT count(*) FROM " + table)) {
      r.next();
      return r.getLong(1);
    }
  }

  @Test
  void testRollsBackAllTransactionsWhilePublishedHonorsIndependentFailureLog(@TempDir Path dir)
      throws Exception {
    try (var pg = new IsolatedPostgres(dir.resolve("pg"));
        var p =
            Platform.openPostgres(
                dir.resolve("catalog"),
                "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                "lingye",
                "fixture-password")) {
      try (var c = pg.connection();
          var q = c.createStatement()) {
        q.execute(
            "CREATE SEQUENCE demo_ids; CREATE TABLE demo(id bigint primary key, name text); CREATE"
                + " TABLE audit(message text)");
      }
      var source = new LinkedHashMap<String, Object>(ProofIsolationTest.source("127.0.0.1"));
      source.put("port", pg.port);
      source.put("username", "lingye");
      source.put("password", "fixture-password");
      p.testConnection(json.valueToTree(source));
      String ds = (String) p.createSource(json.valueToTree(source)).get("id");
      String app =
          (String)
              p.createApp(json.valueToTree(Map.of("name", "business", "code", "business")))
                  .get("id");
      var config =
          json.createObjectNode()
              .put("name", "business")
              .put("path", "/run")
              .put("method", "POST")
              .put("datasourceId", ds)
              .put("sql", "")
              .put("responseScript", SCRIPT)
              .put("maxAffectedRows", 10);
      String id = (String) p.createEndpoint(app, config).get("id");
      var successfulTest =
          p.testEndpoint(app, id, json.readTree("{\"payload\":{\"name\":\"trial\"}}"));
      assertEquals("passed", successfulTest.get("outcome"), successfulTest.toString());
      assertEquals(true, successfulTest.get("rolledBack"));
      assertEquals(true, successfulTest.get("sequenceEffectsPossible"));
      assertEquals(0, count(pg, "demo"));
      assertEquals(0, count(pg, "audit"));
      var handledFailure =
          p.testEndpoint(
              app, id, json.readTree("{\"payload\":{\"name\":\"trial\",\"fail\":true}}"));
      assertEquals("passed", handledFailure.get("outcome"), handledFailure.toString());
      assertFalse(
          json.valueToTree(handledFailure)
              .path("responsePreview")
              .path("body")
              .path("ok")
              .asBoolean());
      assertEquals(0, count(pg, "demo"));
      assertEquals(0, count(pg, "audit"));
      assertEquals(true, p.publish(app, id).get("ok"));
      p.openInvoke("POST", "business/run", json.readTree("{\"name\":\"live\"}"));
      assertEquals(2, count(pg, "demo"));
      assertEquals(0, count(pg, "audit"));
      p.openInvoke("POST", "business/run", json.readTree("{\"name\":\"failed\",\"fail\":true}"));
      assertEquals(2, count(pg, "demo"));
      assertEquals(1, count(pg, "audit"));
      var revision = (String) p.getEndpoint(app, id).get("revisionId");
      assertEquals(
          "passed",
          p.testRevision(
                  app,
                  id,
                  revision,
                  json.readTree("{\"payload\":{\"name\":\"history\",\"fail\":true}}"))
              .get("outcome"));
      assertEquals(2, count(pg, "demo"));
      assertEquals(1, count(pg, "audit"));
    }
  }

  @Test
  void caughtConstraintFailureCannotTurnAbortedTransactionIntoSuccess(@TempDir Path dir)
      throws Exception {
    try (var pg = new IsolatedPostgres(dir.resolve("pg"))) {
      try (var c = pg.connection();
          var q = c.createStatement()) {
        q.execute("CREATE TABLE demo(id bigint primary key)");
      }
      var db =
          new com.lingye.server.transform.BusinessScriptDatabase(
              () -> {
                try {
                  return new com.lingye.server.sql.JdbcSqlSession(pg.connection(), "public");
                } catch (Exception error) {
                  throw new IllegalStateException(error);
                }
              },
              true,
              "POST",
              10,
              20,
              20,
              System.nanoTime() + 10_000_000_000L);
      assertThrows(
          IllegalStateException.class,
          () ->
              db.transaction(
                  0,
                  2,
                  () -> {
                    db.update("INSERT INTO demo(id) VALUES (:id)", Map.of("id", 1));
                    try {
                      db.update("INSERT INTO demo(id) VALUES (:id)", Map.of("id", 1));
                    } catch (IllegalStateException expected) {
                    }
                    return Map.of("ok", true);
                  }));
      assertEquals(0, db.committedCount());
      assertEquals("rolled_back", db.transactionStatus());
      assertEquals(0, count(pg, "demo"));
    }
  }
}
