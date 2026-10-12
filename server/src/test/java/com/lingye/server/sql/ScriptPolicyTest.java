package com.lingye.server.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.RuleException;
import org.junit.jupiter.api.Test;

public class ScriptPolicyTest {
    @Test
    void withSampleIsReadOnlyWithOneOutputColumn() throws Exception {
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(SqlTextTest.sample(), "POST", null);
        assertEquals(1, prepared.statements().size());
        assertEquals(java.util.List.of("staffId", "orderId"), prepared.parameters());
        ScriptPolicy.Stmt stmt = prepared.statements().get(0);
        assertFalse(stmt.write());
        assertEquals(java.util.List.of("manualrecovery"), stmt.outputNames());
        assertTrue(stmt.boundSql().contains("?::numeric"));
        assertTrue(stmt.boundSql().contains("ANY") || stmt.boundSql().toLowerCase().contains("any"));
        assertEquals(ScriptPolicy.WITH_NOTE, prepared.withNote());
        assertFalse(stmt.boundSql().contains("424242"));
    }

    @Test
    void rejectsDdlTransactionGroovyMissingWhereStarAndBareInsert() {
        assertTrue(message("CREATE TABLE t (a int)").contains("DDL"));
        assertTrue(message("BEGIN").contains("事务"));
        assertTrue(message("COMMIT").contains("事务"));
        assertTrue(message("ROLLBACK").contains("事务"));
        assertTrue(message("def x = 1").contains("Groovy") || message("def x = 1").contains("脚本"));
        assertTrue(message("-- groovy\nSELECT 1 AS a").contains("Groovy"));
        assertTrue(message("UPDATE t SET a = 1").contains("WHERE"));
        assertTrue(message("DELETE FROM t").contains("WHERE"));
        assertTrue(message("SELECT * FROM t").contains("星号"));
        assertTrue(message("INSERT INTO t (a) VALUES (1) RETURNING *").contains("星号"));
        assertTrue(message("INSERT INTO t VALUES (1)").contains("写入列"));
        assertTrue(message("SELECT a, a FROM t").contains("重复"));
        assertTrue(message("SELECT a AS x, b AS x FROM t").contains("重复"));
        assertTrue(message("SELECT password = 'secret' AS bad").contains("密码") || message("SELECT 'x' AS a WHERE password = 'secret'").contains("密码"));
        RuleException getWrite = assertThrows(RuleException.class, () -> ScriptPolicy.prepare("INSERT INTO t (a) VALUES (1)", "GET", null));
        assertTrue(getWrite.getMessage().contains("GET"));
        ScriptPolicy.Prepared mixed = ScriptPolicy.prepare("INSERT INTO t (a) VALUES (1); SELECT a FROM t", "POST", null);
        assertEquals(2, mixed.statements().size());
        assertNull(mixed.statements().get(0).where().equals("没有") ? "x" : null);
        assertTrue(message("SELECT 'db-pass-fixture-99' AS a", "db-pass-fixture-99").contains("密码"));
        RuleException secret = assertThrows(RuleException.class, () -> ScriptPolicy.prepare("SELECT 'db-pass-fixture-99' AS a", "POST", "db-pass-fixture-99"));
        assertFalse(secret.getMessage().contains("db-pass-fixture-99"));
    }

    @Test
    void setOperationsKeepFirstColumnNames() {
        for (String op : java.util.List.of("UNION", "UNION ALL", "EXCEPT", "INTERSECT", "EXCEPT ALL", "INTERSECT ALL")) {
            ScriptPolicy.Prepared prepared = ScriptPolicy.prepare("SELECT a, b FROM t " + op + " SELECT c, d FROM u", "POST", null);
            assertEquals(java.util.List.of("a", "b"), prepared.statements().get(0).outputNames(), op);
            assertFalse(prepared.statements().get(0).write());
        }
        ScriptPolicy.Prepared wrapped = ScriptPolicy.prepare("(SELECT a FROM t) UNION ALL (SELECT b FROM u)", "POST", null);
        assertEquals(java.util.List.of("a"), wrapped.statements().get(0).outputNames());
        ScriptPolicy.Prepared withUnion = ScriptPolicy.prepare("WITH x AS (SELECT a FROM t UNION SELECT a FROM u) SELECT a FROM x", "GET", null);
        assertEquals(java.util.List.of("a"), withUnion.statements().get(0).outputNames());
        assertTrue(message("SELECT * FROM t UNION SELECT a FROM u").contains("星号"));
        assertTrue(message("SELECT a FROM t UNION SELECT * FROM u").contains("星号"));
        assertTrue(message("SELECT a, b FROM t UNION ALL SELECT a FROM u").contains("列数"));
    }

    @Test
    void stringGroovyWordIsDataNotAScript() {
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare("SELECT 'groovy' AS label FROM t", "GET", null);
        assertEquals(1, prepared.statements().size());
    }

    private static String message(String sql) {
        return assertThrows(RuleException.class, () -> ScriptPolicy.prepare(sql, "POST", null)).getMessage();
    }

    private static String message(String sql, String secret) {
        return assertThrows(RuleException.class, () -> ScriptPolicy.prepare(sql, "POST", secret)).getMessage();
    }
}
