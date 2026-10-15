package com.lingye.server.sql;

import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionDeadlineTest {
    @Test void acquisitionConsumesBudgetAndExpiryNeverStartsATransaction() throws Exception {
        var session = new ScriptExecutorTest.FakeSession();
        long deadline = System.nanoTime() + 20_000_000L;
        Thread.sleep(40); // A connection acquired after the operation budget has expired.
        var report = ScriptExecutor.execute(ScriptPolicy.prepare("INSERT INTO t(id) VALUES(1)", "POST", null), Map.of(),
                new ScriptExecutor.Limits(1, 10, 10), session, true, ignored -> fail("Response must not be prepared"), deadline);
        assertEquals("超时", report.limit());
        assertFalse(report.rolledBack(), "No transaction was started");
        assertEquals(0, session.beginCount); assertEquals(0, session.commitCount); assertEquals(0, session.rollbackCount);
        assertTrue(session.sqls.isEmpty());
    }

    @Test void multipleStatementsShareOneBudgetAndRollBackEarlierWrites(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir); var observer = pg.connection()) {
            observer.createStatement().execute("CREATE TABLE deadline_probe(id integer)");
            var prepared = ScriptPolicy.prepare("INSERT INTO deadline_probe(id) VALUES(1); SELECT pg_sleep(0.65); SELECT pg_sleep(0.65); SELECT pg_sleep(0.65)", "POST", null);
            long started = System.nanoTime();
            var report = ScriptExecutor.execute(prepared, Map.of(), new ScriptExecutor.Limits(1, 10, 10), new JdbcSqlSession(pg.connection(), "public"), true);
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            assertFalse(report.ok(), "A one second total budget must not commit after " + elapsed + "ms");
            assertEquals("超时", report.limit());
            assertTrue(report.rolledBack(), report.error());
            assertFalse(report.committed());
            assertTrue(elapsed < 1800, "Total execution took " + elapsed + "ms");
            try (var rows = observer.createStatement().executeQuery("SELECT count(*) FROM deadline_probe")) {
                assertTrue(rows.next()); assertEquals(0, rows.getInt(1));
            }
            assertEquals(1, report.attempts()); assertFalse(report.retried());
        }
    }

    @Test void responseMaterializationCannotCommitPastTheDeadline() {
        var session = new ScriptExecutorTest.FakeSession();
        var report = ScriptExecutor.execute(ScriptPolicy.prepare("INSERT INTO t(id) VALUES(1)", "POST", null), Map.of(),
                new ScriptExecutor.Limits(1, 10, 10), session, true, ignored -> {
                    try { Thread.sleep(1100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                });
        assertEquals("超时", report.limit());
        assertTrue(report.rolledBack()); assertEquals(0, session.commitCount); assertEquals(1, session.rollbackCount);
    }

    @Test void acquiredConnectionOnlyReceivesTheRemainingSubsecondBudget(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var prepared = ScriptPolicy.prepare("SELECT pg_sleep(0.6)", "GET", null);
            long deadline = System.nanoTime() + 300_000_000L;
            var connection = pg.connection();
            Thread.sleep(100);
            long started = System.nanoTime();
            var report = ScriptExecutor.execute(prepared, Map.of(), new ScriptExecutor.Limits(1, 10, 10),
                    new JdbcSqlSession(connection, "public"), true, ignored -> fail("Response must not be prepared"), deadline);
            assertEquals("超时", report.limit()); assertTrue(report.rolledBack(), report.error());
            assertTrue((System.nanoTime() - started) / 1_000_000 < 500, "Acquisition must not reset the timeout");
        }
    }

    @Test void lockWaitUsesTheSharedDeadlineAndRollsBackEarlierWrites(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir); var blocker = pg.connection(); var observer = pg.connection()) {
            observer.createStatement().execute("CREATE TABLE lock_probe(id integer primary key, value integer); INSERT INTO lock_probe VALUES (1, 0)");
            blocker.setAutoCommit(false); blocker.createStatement().execute("UPDATE lock_probe SET value=1 WHERE id=1");
            var prepared = ScriptPolicy.prepare("INSERT INTO lock_probe(id, value) VALUES(2, 0); UPDATE lock_probe SET value=2 WHERE id=1", "POST", null);
            long started = System.nanoTime();
            var report = ScriptExecutor.execute(prepared, Map.of(), new ScriptExecutor.Limits(1, 10, 10),
                    new JdbcSqlSession(pg.connection(), "public"), true, ignored -> {}, started + 250_000_000L);
            assertEquals("超时", report.limit()); assertTrue(report.rolledBack(), report.error());
            assertTrue((System.nanoTime() - started) / 1_000_000 < 1000);
            try (var rows = observer.createStatement().executeQuery("SELECT count(*) FROM lock_probe WHERE id=2")) {
                assertTrue(rows.next()); assertEquals(0, rows.getInt(1));
            }
            blocker.rollback();
        }
    }

    @Test void commitWaitIsBoundedAndItsUnconfirmedResultIsNeverRetried(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir); var observer = pg.connection()) {
            observer.createStatement().execute("CREATE TABLE commit_probe(id integer); CREATE FUNCTION slow_commit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(2); RETURN NEW; END $$; CREATE CONSTRAINT TRIGGER defer_commit AFTER INSERT ON commit_probe DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION slow_commit()");
            var prepared = ScriptPolicy.prepare("INSERT INTO commit_probe(id) VALUES(1)", "POST", null);
            long started = System.nanoTime();
            var report = ScriptExecutor.execute(prepared, Map.of(), new ScriptExecutor.Limits(1, 10, 10),
                    new JdbcSqlSession(pg.connection(), "public"), true);
            assertEquals("未知", report.outcome()); assertFalse(report.rolledBack()); assertFalse(report.committed());
            assertEquals(1, report.attempts()); assertFalse(report.retried());
            assertTrue((System.nanoTime() - started) / 1_000_000 < 1800);
        }
    }

    @Test void failedRollbackIsNeverReportedAsSuccessfulEvenForReadOnlyTests() {
        var session = new ScriptExecutorTest.FakeSession(); session.rollbackFails = true;
        var report = ScriptExecutor.execute(ScriptPolicy.prepare("SELECT 1", "GET", null), Map.of(), new ScriptExecutor.Limits(1, 10, 10), session, false);
        assertFalse(report.ok()); assertFalse(report.rolledBack()); assertFalse(report.error().contains("已回滚"));
    }
}
