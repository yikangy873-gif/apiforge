package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.support.IsolatedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class InvocationIdempotencyPostgresTest {
    @TempDir Path dir;

    @Test void independentStoresShareClaimsReplayAndDurableCapacity() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            assertNotEquals(16332, pg.port);
            var ds = new PGSimpleDataSource(); ds.setUrl("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"); ds.setUser("lingye");
            ds.setConnectTimeout(2); ds.setSocketTimeout(3);
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            var settings = new IdempotencyLimits(2, 1024 * 1024, 4096, 250);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var a = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var b = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var started = new CountDownLatch(1); var finish = new CountDownLatch(1); var effects = new AtomicInteger();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = executor.submit(() -> a.execute("POST /order caller", "pg-order-key", "payload", () -> {
                    effects.incrementAndGet(); started.countDown();
                    try { assertTrue(finish.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
                    return new InvocationIdempotency.StoredResponse(201, "private response");
                }));
                assertTrue(started.await(3, TimeUnit.SECONDS));
                try {
                    assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> b.execute("POST /order caller", "pg-order-key", "payload", () -> { effects.incrementAndGet(); return null; })).resolvedCode());
                    assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(RuleException.class, () -> b.execute("POST /order caller", "pg-order-key", "changed", () -> null)).resolvedCode());
                } finally { finish.countDown(); }
                assertEquals(201, first.get(3, TimeUnit.SECONDS).status());
            }
            var reopened = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var replay = reopened.execute("POST /order caller", "pg-order-key", "payload", () -> { fail(); return null; });
            assertTrue(replay.replayed()); assertEquals("private response", replay.body()); assertEquals(1, effects.get());
            assertThrows(RuleException.class, () -> a.execute("POST /order caller", "pg-unknown-key", "payload", () -> { throw new RuntimeException("interrupted after effects"); }));
            assertEquals("unknown", reopened.lookup("POST /order caller", "pg-unknown-key").state());
            assertEquals("IDEMPOTENCY_CAPACITY", assertThrows(RuleException.class, () -> reopened.execute("POST /order caller", "pg-third-key", "payload", () -> { fail(); return null; })).resolvedCode());
            try (var c = pg.connection(); var s = c.createStatement(); var rows = s.executeQuery("SELECT scope_hash, key_hash, fingerprint_hash, response_cipher FROM ly_invocation_idempotency WHERE state='completed'")) {
                assertTrue(rows.next());
                assertEquals(64, rows.getString(1).length()); assertEquals(64, rows.getString(2).length()); assertEquals(64, rows.getString(3).length());
                assertFalse(rows.getString(4).contains("private response"));
            }
        }
    }

    @Test void databaseCapacityLockHasFiniteWaitAndRejectsBeforeEffects() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var ds = new PGSimpleDataSource(); ds.setUrl("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"); ds.setUser("lingye"); ds.setSocketTimeout(3);
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            var settings = new IdempotencyLimits(10, 1024 * 1024, 4096, 100);
            var service = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), SecretBox.load(dir.resolve("secrets")), settings);
            try (var lock = pg.connection()) {
                lock.setAutoCommit(false);
                try (var statement = lock.createStatement()) { statement.execute("SELECT * FROM ly_invocation_idempotency_budget WHERE id=1 FOR UPDATE"); }
                long started = System.nanoTime();
                var error = assertThrows(RuleException.class, () -> service.execute("scope", "lock-key-1234", "p", () -> { fail(); return null; }));
                assertEquals(503, error.status);
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000);
                lock.rollback();
            }
            assertNull(service.lookup("scope", "lock-key-1234"));
        }
    }

    @Test void racingDistinctKeysShareOneDurableQuotaAndFailedCompletionRemainsUnknown() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var ds = new PGSimpleDataSource(); ds.setUrl("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"); ds.setUser("lingye"); ds.setSocketTimeout(3);
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            var settings = new IdempotencyLimits(1, 8192, 4096, 1000);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var a = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var b = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            try (var c = pg.connection(); var statement = c.createStatement()) {
                statement.execute("CREATE FUNCTION reject_idempotency_completion() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.state='completed' THEN RAISE EXCEPTION 'simulated completion storage failure'; END IF; RETURN NEW; END $$");
                statement.execute("CREATE TRIGGER reject_completion BEFORE UPDATE ON ly_invocation_idempotency FOR EACH ROW EXECUTE FUNCTION reject_idempotency_completion()");
            }
            var start = new CountDownLatch(1); var effects = new AtomicInteger();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = executor.submit(() -> { start.await(); return assertThrows(RuleException.class, () -> a.execute("scope", "first-key-1234", "a", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(200, "ok"); })).resolvedCode(); });
                var second = executor.submit(() -> { start.await(); return assertThrows(RuleException.class, () -> b.execute("scope", "second-key-1234", "a", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(200, "ok"); })).resolvedCode(); });
                start.countDown();
                assertEquals(java.util.Set.of("IDEMPOTENCY_UNKNOWN", "IDEMPOTENCY_CAPACITY"), java.util.Set.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)));
            }
            assertEquals(1, effects.get());
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery("SELECT b.record_count,b.reserved_bytes,i.state,i.response_cipher FROM ly_invocation_idempotency_budget b CROSS JOIN ly_invocation_idempotency i")) {
                assertTrue(rows.next()); assertEquals(1, rows.getInt(1)); assertEquals(settings.reservationBytes(), rows.getLong(2));
                assertEquals("unknown", rows.getString(3)); assertNull(rows.getString(4)); assertFalse(rows.next());
            }
        }
    }

    @Test void preExecutionRejectionReturnsBudgetAndStartedErrorReplays() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            assertNotEquals(16332, pg.port);
            var ds = new PGSimpleDataSource(); ds.setUrl("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"); ds.setUser("lingye");
            ds.setConnectTimeout(2); ds.setSocketTimeout(3);
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            var settings = new IdempotencyLimits(1, 1024 * 1024, 4096, 250);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var service = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var calls = new AtomicInteger();
            var rejected = service.execute("POST /order caller", "pg-release-key", "payload", attempt -> {
                calls.incrementAndGet();
                assertFalse(attempt.started());
                return new InvocationIdempotency.StoredResponse(400, "missing");
            });
            assertEquals(400, rejected.status());
            assertNull(service.lookup("POST /order caller", "pg-release-key"));
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery("SELECT record_count, reserved_bytes FROM ly_invocation_idempotency_budget")) {
                assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); assertEquals(0L, rows.getLong(2));
            }
            var again = service.execute("POST /order caller", "pg-release-key", "payload", attempt -> {
                calls.incrementAndGet();
                attempt.markStarted();
                return new InvocationIdempotency.StoredResponse(422, "kept");
            });
            assertEquals(422, again.status());
            assertEquals(2, calls.get());
            var replay = service.execute("POST /order caller", "pg-release-key", "payload", attempt -> { calls.incrementAndGet(); return new InvocationIdempotency.StoredResponse(200, "no"); });
            assertTrue(replay.replayed());
            assertEquals("kept", replay.body());
            assertEquals(2, calls.get());
        }
    }

    @Test void releaseRejectsWrongOwnerAndFailedDeleteKeepsUnknown() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var ds = new PGSimpleDataSource(); ds.setUrl("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"); ds.setUser("lingye"); ds.setSocketTimeout(3);
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            var settings = new IdempotencyLimits(4, 1024 * 1024, 4096, 250);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var store = new PostgresInvocationIdempotencyStore(ds, settings);
            var service = new InvocationIdempotency(store, secrets, settings);
            var claim = store.claim(InvocationIdempotency.hash("scope"), InvocationIdempotency.hash("owner-key-1234"), InvocationIdempotency.hash("fp"));
            var foreign = assertThrows(RuleException.class, () -> store.release(claim.entry().scopeHash(), claim.entry().keyHash(), java.util.UUID.randomUUID().toString()));
            assertEquals("IDEMPOTENCY_UNAVAILABLE", foreign.resolvedCode());
            assertEquals(claim.entry().owner(), store.lookup(claim.entry().scopeHash(), claim.entry().keyHash()).owner());
            service.execute("scope-done", "owner-key-1234", "fp", () -> new InvocationIdempotency.StoredResponse(201, "done"));
            var done = store.lookup(InvocationIdempotency.hash("scope-done"), InvocationIdempotency.hash("owner-key-1234"));
            assertEquals("IDEMPOTENCY_UNAVAILABLE", assertThrows(RuleException.class, () -> store.release(done.scopeHash(), done.keyHash(), done.owner())).resolvedCode());
            assertEquals("completed", store.lookup(done.scopeHash(), done.keyHash()).state());
            try (var c = pg.connection(); var statement = c.createStatement()) {
                statement.execute("CREATE FUNCTION reject_idempotency_release() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'simulated release failure'; END IF; RETURN OLD; END $$");
                statement.execute("CREATE TRIGGER reject_release BEFORE DELETE ON ly_invocation_idempotency FOR EACH ROW EXECUTE FUNCTION reject_idempotency_release()");
            }
            assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> service.execute("scope-fail", "release-fail-1", "fp", attempt -> new InvocationIdempotency.StoredResponse(503, "busy"))).resolvedCode());
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery("SELECT state, response_cipher FROM ly_invocation_idempotency WHERE key_hash='" + InvocationIdempotency.hash("release-fail-1") + "'")) {
                assertTrue(rows.next()); assertEquals("unknown", rows.getString(1)); assertNull(rows.getString(2));
            }
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery("SELECT record_count FROM ly_invocation_idempotency_budget")) {
                assertTrue(rows.next()); assertEquals(3, rows.getInt(1));
            }
        }
    }
}
