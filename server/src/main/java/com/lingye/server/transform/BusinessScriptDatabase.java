package com.lingye.server.transform;

import com.lingye.server.RuleException;
import com.lingye.server.contract.ResponseBudget;
import com.lingye.server.sql.*;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.ObjectMapper;

/** One bounded invocation; scripts receive handles, never a JDBC connection or its credentials. */
public final class BusinessScriptDatabase implements BusinessGroovy.Database {
  private final Supplier<SqlSession> sessions;
  private final boolean published;
  private final String method;
  private final int timeout, maxReturn, maxAffected;
  private final long deadline;
  private final ResponseBudget.Counter returnedBytes = ResponseBudget.configured().counter();
  private final ObjectMapper json = new ObjectMapper();
  private SqlSession active;
  private int statements, affected, returned, transactions, committed, begun, rolledBack;
  private boolean uncertain;
  private RuntimeException rollbackOnly;
  private boolean sequenceEffects;
  private RuleException fatal;

  public BusinessScriptDatabase(
      Supplier<SqlSession> sessions,
      boolean published,
      String method,
      int timeout,
      int maxReturn,
      int maxAffected,
      long deadline) {
    this.sessions = sessions;
    this.published = published;
    this.method = method;
    this.timeout = timeout;
    this.maxReturn = maxReturn;
    this.maxAffected = maxAffected;
    this.deadline = deadline;
  }

  public int transactionCount() {
    return transactions;
  }

  public int committedCount() {
    return committed;
  }

  public int rolledBackCount() {
    return rolledBack;
  }

  public String transactionStatus() {
    if (uncertain) return "unknown";
    if (committed > 0) return "committed";
    if (begun > 0 && rolledBack == begun) return "rolled_back";
    return transactions == 0 ? "not_applicable" : "not_started";
  }

  public int affectedRows() {
    return affected;
  }

  public boolean sequenceEffectsPossible() {
    return sequenceEffects;
  }

  private void check() {
    if (fatal != null) throw fatal;
    if (System.nanoTime() >= deadline)
      throw abort(new RuleException(504, "超过总执行超时", null, "超时", null, null, "TIMEOUT"));
  }

  private RuleException abort(RuleException error) {
    fatal = error;
    return error;
  }

  private RuleException unknown(String message) {
    uncertain = true;
    return abort(
        new RuleException(500, message, null, null, "unknown", null, "TRANSACTION_UNKNOWN"));
  }

  @Override
  public List<Map<String, Object>> query(String sql, Map<String, Object> params) {
    if (active == null) {
      @SuppressWarnings("unchecked")
      var rows = (List<Map<String, Object>>) transaction(0, 2, () -> query(sql, params));
      return rows;
    }
    var result = statement(sql, params, true);
    var rows = new ArrayList<Map<String, Object>>();
    for (var values : result.rows()) {
      var row = new LinkedHashMap<String, Object>();
      for (int i = 0; i < result.columns().size(); i++)
        row.put(result.columns().get(i), values.get(i));
      rows.add(row);
    }
    returned += rows.size();
    if (returned > maxReturn)
      throw abort(RuleException.limit("maxReturnRows", "Groovy 累计查询行数超过上限"));
    try {
      returnedBytes.check(json, rows);
    } catch (RuleException error) {
      throw abort(error);
    }
    return rows;
  }

  @Override
  public int update(String sql, Map<String, Object> params) {
    if (active == null) return (Integer) transaction(0, 2, () -> update(sql, params));
    var result = statement(sql, params, false);
    if (result.affected() < 0) throw abort(RuleException.bad("Groovy 写入无法确认影响行数"));
    if (result.affected() > maxAffected - affected)
      throw abort(RuleException.limit("maxAffectedRows", "Groovy 累计写入行数超过上限"));
    affected += result.affected();
    return result.affected();
  }

  @Override
  public List<Integer> batch(String sql, List<Map<String, Object>> rows) {
    check();
    if (rows == null || rows.size() > 10_000)
      throw abort(RuleException.limit("batchRows", "批量参数最多 10000 行"));
    if (active == null) {
      @SuppressWarnings("unchecked")
      var counts = (List<Integer>) transaction(0, 2, () -> batch(sql, rows));
      return counts;
    }
    var counts = new ArrayList<Integer>();
    for (var row : rows) counts.add(update(sql, row));
    return counts;
  }

  private SqlSession.QueryResult statement(String sql, Map<String, Object> params, boolean query) {
    check();
    if (++statements > 1000)
      throw abort(RuleException.limit("statements", "Groovy 每次最多执行 1000 条 SQL"));
    if (sql == null || sql.length() > 65_536) throw abort(RuleException.bad("SQL 文本过长"));
    boolean sequence = sql.matches("(?is).*\\b(nextval|setval)\\s*\\(.*");
    sequenceEffects |= sequence;
    if ("GET".equalsIgnoreCase(method) && sequence)
      throw abort(RuleException.bad("GET 接口不能修改数据库序列"));
    ScriptPolicy.Prepared prepared;
    try {
      prepared = ScriptPolicy.prepare(sql, method, null);
    } catch (RuleException error) {
      throw abort(error);
    }
    if (prepared.statements().size() != 1) throw abort(RuleException.bad("每次 JDBC 调用仅允许一条 SQL"));
    var stmt = prepared.statements().getFirst();
    if (query == stmt.write())
      throw abort(RuleException.bad(query ? "queryForList 仅接受查询语句" : "update 仅接受写入语句"));
    if (stmt.write() && stmt.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE)
      throw abort(RuleException.bad("写入语句必须能可靠返回影响行数"));
    try {
      var result =
          StatementExecutor.query(
              stmt,
              params,
              ExecutionDeadline.remainingSeconds(deadline),
              Math.max(0, maxReturn - returned),
              active);
      check();
      if (query && !result.hasResultSet()) throw new IllegalStateException("查询没有返回结果集");
      return result;
    } catch (SqlFault error) {
      if (error.kind == SqlFault.Kind.STATEMENT) {
        rollbackOnly = new IllegalStateException(error.getMessage());
        throw rollbackOnly;
      }
      throw databaseFault(error);
    }
  }

  private RuleException databaseFault(SqlFault error) {
    if (error.kind == SqlFault.Kind.COMMIT_UNCONFIRMED) return unknown("事务提交结果未知");
    return abort(
        new RuleException(
            error.kind == SqlFault.Kind.TIMEOUT ? 504 : 400,
            error.getMessage(),
            null,
            error.limit,
            null,
            null,
            error.kind == SqlFault.Kind.TIMEOUT ? "TIMEOUT" : "GROOVY_DATABASE_FAILURE"));
  }

  private void rollback(SqlSession session) {
    try {
      if (!session.rollback()) throw unknown("事务回滚结果未知");
      rolledBack++;
    } catch (RuleException error) {
      throw error;
    } catch (RuntimeException error) {
      throw unknown("事务回滚结果未知");
    }
  }

  @Override
  public Object transaction(int propagation, int isolation, Supplier<Object> body) {
    check();
    if (propagation != 0 && propagation != 3)
      throw abort(RuleException.bad("仅支持 REQUIRED 和 REQUIRES_NEW 事务"));
    if (isolation != -1 && isolation != 2)
      throw abort(RuleException.bad("仅支持默认或 READ_COMMITTED 隔离级别"));
    if (active != null) {
      if (propagation == 3) throw abort(RuleException.bad("不支持嵌套 REQUIRES_NEW；请使用顺序独立事务"));
      try {
        return body.get();
      } catch (RuntimeException error) {
        rollbackOnly = error;
        throw error;
      }
    }
    if (++transactions > 64)
      throw abort(RuleException.limit("transactions", "每次 Groovy 最多 64 个事务"));
    boolean finished = false;
    try (SqlSession session = sessions.get()) {
      active = session;
      rollbackOnly = null;
      session.setResponseEncoding("structured");
      session.setDeadlineNanos(deadline);
      try {
        begun++;
        try {
          session.begin(ExecutionDeadline.remainingSeconds(deadline));
        } catch (SqlFault error) {
          throw databaseFault(error);
        }
        Object result = body.get();
        check();
        if (rollbackOnly != null)
          throw new IllegalStateException("事务中的 SQL 已失败，事务必须回滚", rollbackOnly);
        ResponseBudget.configured().check(json, result);
        if (published) {
          try {
            session.commit();
            committed++;
            finished = true;
          } catch (SqlFault error) {
            // A failed commit call cannot prove whether the server committed.
            throw unknown("事务提交结果未知");
          }
        } else {
          finished = true;
          rollback(session);
        }
        return result;
      } finally {
        if (!finished) rollback(session);
      }
    } catch (SqlFault error) {
      throw databaseFault(error);
    } finally {
      active = null;
      rollbackOnly = null;
    }
  }
}
