package com.lingye.server.transform;

import static org.junit.jupiter.api.Assertions.*;

import com.lingye.server.RuleException;
import com.lingye.server.sql.SqlSession;
import java.util.*;
import org.junit.jupiter.api.Test;

class BusinessScriptDatabaseTest {
  static final class Session implements SqlSession {
    int commits, rollbacks, closes;
    final List<List<Object>> bound = new ArrayList<>();
    boolean rollbackOk = true;
    int affected = 1;
    com.lingye.server.sql.SqlFault beginFault, statementFault, commitFault;

    public void begin(int seconds) {
      if (beginFault != null) throw beginFault;
    }

    public QueryResult execute(String sql, List<Object> params, int seconds, int rows) {
      if (statementFault != null) throw statementFault;
      bound.add(params);
      return sql.startsWith("SELECT")
          ? new QueryResult(List.of("id"), List.of(List.of(7L)), -1, true)
          : new QueryResult(List.of(), List.of(), affected, false);
    }

    public void commit() {
      if (commitFault != null) throw commitFault;
      commits++;
    }

    public boolean rollback() {
      rollbacks++;
      return rollbackOk;
    }

    public void close() {
      closes++;
    }
  }

  BusinessScriptDatabase db(
      boolean published, String method, int maxAffected, List<Session> sessions) {
    return new BusinessScriptDatabase(
        () -> {
          var s = new Session();
          sessions.add(s);
          return s;
        },
        published,
        method,
        5,
        20,
        maxAffected,
        System.nanoTime() + 5_000_000_000L);
  }

  @Test
  void testRollsBackEverySequentialTransactionIncludingFailureLog() {
    var sessions = new ArrayList<Session>();
    var db = db(false, "POST", 10, sessions);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            db.transaction(
                3,
                2,
                () -> {
                  db.update("INSERT INTO demo (id) VALUES (:id)", Map.of("id", 1));
                  throw new IllegalArgumentException("business rejection");
                }));
    db.transaction(3, 2, () -> db.update("INSERT INTO audit (id) VALUES (:id)", Map.of("id", 2)));
    assertEquals(2, sessions.size());
    assertTrue(
        sessions.stream().allMatch(s -> s.commits == 0 && s.rollbacks == 1 && s.closes == 1));
  }

  @Test
  void publishedCommitsAndBindsValuesWithoutInterpolation() {
    var sessions = new ArrayList<Session>();
    var db = db(true, "POST", 10, sessions);
    Object result =
        db.transaction(
            3,
            2,
            () -> {
              var rows =
                  db.query("SELECT id FROM demo WHERE name = :name", Map.of("name", "x' OR 1=1"));
              assertEquals(7L, rows.getFirst().get("id"));
              return db.batch(
                  "INSERT INTO audit (id) VALUES (:id)", List.of(Map.of("id", 1), Map.of("id", 2)));
            });
    assertEquals(List.of(1, 1), result);
    assertEquals("x' OR 1=1", sessions.getFirst().bound.getFirst().getFirst());
    assertEquals(1, sessions.getFirst().commits);
    assertEquals(0, sessions.getFirst().rollbacks);
  }

  @Test
  void cumulativeWriteLimitRollsBackBatch() {
    var sessions = new ArrayList<Session>();
    var db = db(true, "POST", 2, sessions);
    assertThrows(
        RuleException.class,
        () ->
            db.transaction(
                3,
                2,
                () ->
                    db.batch(
                        "INSERT INTO audit (id) VALUES (:id)",
                        List.of(Map.of("id", 1), Map.of("id", 2), Map.of("id", 3)))));
    assertEquals(0, sessions.getFirst().commits);
    assertEquals(1, sessions.getFirst().rollbacks);
  }

  @Test
  void getWritesAndNestedNewTransactionsAreRejected() {
    var sessions = new ArrayList<Session>();
    var db = db(true, "GET", 2, sessions);
    assertThrows(
        RuleException.class,
        () ->
            db.transaction(
                3, 2, () -> db.update("INSERT INTO audit (id) VALUES (:id)", Map.of("id", 1))));
    assertThrows(
        RuleException.class, () -> db.transaction(3, 2, () -> db.transaction(3, 2, () -> null)));
  }

  @Test
  void rollbackFailureCannotBeReportedAsSuccessfulTest() {
    var s = new Session();
    s.rollbackOk = false;
    var db =
        new BusinessScriptDatabase(
            () -> s, false, "POST", 5, 20, 2, System.nanoTime() + 5_000_000_000L);
    var failure =
        assertThrows(RuleException.class, () -> db.transaction(3, 2, () -> Map.of("ok", true)));
    assertEquals("unknown", failure.outcome);
  }

  @Test
  void caughtStatementFailureMarksTransactionRollbackOnly() {
    var session = new Session();
    session.statementFault =
        new com.lingye.server.sql.SqlFault(
            com.lingye.server.sql.SqlFault.Kind.STATEMENT, "fixture failure");
    var db =
        new BusinessScriptDatabase(
            () -> session, true, "POST", 5, 20, 5, System.nanoTime() + 5_000_000_000L);
    assertThrows(
        IllegalStateException.class,
        () ->
            db.transaction(
                0,
                2,
                () -> {
                  try {
                    db.update("INSERT INTO demo (id) VALUES (:id)", Map.of("id", 1));
                  } catch (IllegalStateException expected) {
                  }
                  return Map.of("ok", true);
                }));
    assertEquals(0, session.commits);
    assertEquals(1, session.rollbacks);
  }

  @Test
  void beginAndCommitFaultsUseFatalRules() {
    var begin = new Session();
    begin.beginFault =
        new com.lingye.server.sql.SqlFault(
            com.lingye.server.sql.SqlFault.Kind.TIMEOUT, "fixture timeout");
    var before =
        new BusinessScriptDatabase(
            () -> begin, true, "POST", 5, 20, 5, System.nanoTime() + 5_000_000_000L);
    var failure = assertThrows(RuleException.class, () -> before.transaction(0, 2, () -> null));
    assertEquals("TIMEOUT", failure.code);
    assertEquals(1, begin.rollbacks);
    var commit = new Session();
    commit.commitFault =
        new com.lingye.server.sql.SqlFault(
            com.lingye.server.sql.SqlFault.Kind.DISCONNECT, "fixture disconnect");
    var after =
        new BusinessScriptDatabase(
            () -> commit, true, "POST", 5, 20, 5, System.nanoTime() + 5_000_000_000L);
    var uncertain = assertThrows(RuleException.class, () -> after.transaction(0, 2, () -> null));
    assertEquals("unknown", uncertain.outcome);
  }

  @Test
  void cumulativeAffectedCountCannotOverflow() {
    var session = new Session();
    session.affected = Integer.MAX_VALUE;
    var db =
        new BusinessScriptDatabase(
            () -> session,
            true,
            "POST",
            5,
            20,
            Integer.MAX_VALUE,
            System.nanoTime() + 5_000_000_000L);
    assertThrows(
        RuleException.class,
        () ->
            db.transaction(
                0,
                2,
                () -> {
                  db.update("INSERT INTO demo(id) VALUES (:id)", Map.of("id", 1));
                  return db.update("INSERT INTO demo(id) VALUES (:id)", Map.of("id", 2));
                }));
    assertEquals(0, session.commits);
    assertEquals(1, session.rollbacks);
  }
}
