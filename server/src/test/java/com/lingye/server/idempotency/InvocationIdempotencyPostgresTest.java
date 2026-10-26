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

    private static PGSimpleDataSource migrated(IsolatedPostgres pg) {
        var ds = new PGSimpleDataSource(); ds.setUrl("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"); ds.setUser("lingye");
        ds.setConnectTimeout(2); ds.setSocketTimeout(5);
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        return ds;
    }

    private static void assertBudgetMatchesRows(IsolatedPostgres pg) throws Exception {
        try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery(
                "SELECT b.record_count, b.reserved_bytes, (SELECT count(*) FROM ly_invocation_idempotency), (SELECT coalesce(sum(reserved_bytes),0) FROM ly_invocation_idempotency) FROM ly_invocation_idempotency_budget b")) {
            assertTrue(rows.next());
            assertEquals(rows.getLong(3), rows.getLong(1), "record_count");
            assertEquals(rows.getLong(4), rows.getLong(2), "reserved_bytes");
        }
    }

    @Test void expiredCompletedRowsArePurgedInBoundedBatchesWhileUnknownAndNewerRowsStay() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            assertNotEquals(16332, pg.port);
            var ds = migrated(pg);
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery(
                    "SELECT indexname, obj_description(format('%I', indexname)::regclass, 'pg_class') FROM pg_indexes WHERE tablename='ly_invocation_idempotency' AND indexname LIKE '%_idx' ORDER BY 1")) {
                assertTrue(rows.next()); assertEquals("ly_invocation_idempotency_completed_at_idx", rows.getString(1)); assertFalse(rows.getString(2).isBlank());
                assertTrue(rows.next()); assertEquals("ly_invocation_idempotency_unknown_created_at_idx", rows.getString(1)); assertFalse(rows.getString(2).isBlank());
                assertFalse(rows.next());
            }
            assertFalse(PostgresInvocationIdempotencyStore.initialized(ds));
            var settings = new IdempotencyLimits(20, 1024 * 1024, 4096, 250);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            // About 1.1 KB per small completed record: a 3000-byte batch cap deletes two rows per transaction.
            var store = new PostgresInvocationIdempotencyStore(ds, settings, 3000);
            assertTrue(PostgresInvocationIdempotencyStore.initialized(ds));
            var service = new InvocationIdempotency(store, secrets, settings);
            for (int i = 0; i < 5; i++) service.execute("POST /order caller", "pg-old-key-" + i, "payload", () -> new InvocationIdempotency.StoredResponse(200, "old"));
            assertThrows(RuleException.class, () -> service.execute("POST /order caller", "pg-unknown-key", "payload", () -> { throw new IllegalStateException("after effects"); }));
            Thread.sleep(3);
            service.execute("POST /order caller", "pg-new-key", "payload", () -> new InvocationIdempotency.StoredResponse(201, "new"));
            long cutoff = service.lookup("POST /order caller", "pg-new-key").completedAt();
            long unknownAt = service.lookup("POST /order caller", "pg-unknown-key").createdAt();

            assertEquals(2, store.purgeCompleted(cutoff, 200));
            assertEquals(2, store.purgeCompleted(cutoff, 200));
            assertEquals(1, store.purgeCompleted(cutoff, 200));
            assertEquals(0, store.purgeCompleted(cutoff, 200));
            assertBudgetMatchesRows(pg);
            for (int i = 0; i < 5; i++) assertNull(service.lookup("POST /order caller", "pg-old-key-" + i));
            assertEquals("unknown", service.lookup("POST /order caller", "pg-unknown-key").state());
            var kept = service.execute("POST /order caller", "pg-new-key", "payload", () -> { fail("newer row must replay"); return null; });
            assertTrue(kept.replayed()); assertEquals("new", kept.body());
            var usage = service.usage();
            assertEquals(2, usage.records()); assertEquals(1, usage.unknownRecords());
            assertEquals(unknownAt, usage.oldestUnknownAt()); assertEquals(cutoff, usage.oldestCompletedAt());

            // Far in the future every completed row has expired, but the unknown claim still stays.
            assertEquals(1, service.purgeExpired(System.currentTimeMillis() + 1000L * 3_600_000, System.nanoTime() + 10_000_000_000L));
            assertBudgetMatchesRows(pg);
            assertEquals("unknown", service.lookup("POST /order caller", "pg-unknown-key").state());
            var again = service.execute("POST /order caller", "pg-new-key", "payload", () -> new InvocationIdempotency.StoredResponse(200, "second"));
            assertFalse(again.replayed()); assertEquals("second", again.body());
        }
    }

    @Test void purgeRacingWithNewClaimsKeepsTheSharedQuotaExact() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var ds = migrated(pg);
            var settings = new IdempotencyLimits(1000, 64L * 1024 * 1024, 4096, 1000);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var writer = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var purger = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings, 4000), secrets, settings);
            for (int i = 0; i < 100; i++) writer.execute("scope", "seed-key-" + i, "p", () -> new InvocationIdempotency.StoredResponse(200, "seed"));
            var effects = new AtomicInteger(); var purged = new AtomicInteger();
            var done = new java.util.concurrent.atomic.AtomicBoolean();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var claims = executor.submit(() -> {
                    try {
                        for (int i = 0; i < 60; i++) writer.execute("scope", "race-key-" + i, "p", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(200, "race"); });
                    } finally { done.set(true); }
                    return null;
                });
                var purge = executor.submit(() -> {
                    // Everything completed before "now + 25 h" counts as expired, including rows completed during the race.
                    while (!done.get()) {
                        purged.addAndGet(purger.purgeExpired(System.currentTimeMillis() + 25L * 3_600_000, System.nanoTime() + 10_000_000_000L));
                        Thread.sleep(1);
                    }
                    return null;
                });
                claims.get(60, TimeUnit.SECONDS); purge.get(60, TimeUnit.SECONDS);
            }
            assertEquals(60, effects.get());
            purged.addAndGet(purger.purgeExpired(System.currentTimeMillis() + 25L * 3_600_000, System.nanoTime() + 10_000_000_000L));
            assertEquals(160, purged.get());
            assertBudgetMatchesRows(pg);
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery("SELECT record_count, reserved_bytes FROM ly_invocation_idempotency_budget")) {
                assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); assertEquals(0L, rows.getLong(2));
            }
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

    @Test void operatorResolvesUnknownClaimsFromAnotherStoreAndKeepsTheQuotaExact() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var ds = migrated(pg);
            var settings = new IdempotencyLimits(2, 1024 * 1024, 4096, 250);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var caller = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            var operator = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, settings), secrets, settings);
            for (String key : new String[]{"pg-lost-0001", "pg-done-0001"})
                assertThrows(RuleException.class, () -> caller.execute("POST /order caller", key, "payload", () -> { throw new IllegalStateException("crash"); }));
            assertEquals("IDEMPOTENCY_CAPACITY", assertThrows(RuleException.class, () -> caller.execute("POST /order caller", "pg-new-0001", "payload", () -> { fail(); return null; })).resolvedCode());
            long lostAt = operator.lookup("POST /order caller", "pg-lost-0001").createdAt();
            long doneAt = operator.lookup("POST /order caller", "pg-done-0001").createdAt();
            long later = Math.max(lostAt, doneAt) + 65 * 60_000L;

            assertEquals("IDEMPOTENCY_RESOLVE_TOO_EARLY", assertThrows(RuleException.class, () -> operator.resolveUnknown("POST /order caller", "pg-lost-0001", lostAt, null, lostAt + 1000)).resolvedCode());
            assertEquals("IDEMPOTENCY_RECORD_CHANGED", assertThrows(RuleException.class, () -> operator.resolveUnknown("POST /order caller", "pg-lost-0001", lostAt + 1, null, later)).resolvedCode());
            assertNull(operator.resolveUnknown("POST /order caller", "pg-lost-0001", lostAt, null, later));
            var marker = new InvocationIdempotency.StoredResponse(409, "{\"code\":\"IDEMPOTENCY_RESOLVED_EXECUTED\"}");
            assertEquals("completed", operator.resolveUnknown("POST /order caller", "pg-done-0001", doneAt, marker, later).state());
            assertEquals("IDEMPOTENCY_NOT_UNKNOWN", assertThrows(RuleException.class, () -> operator.resolveUnknown("POST /order caller", "pg-done-0001", doneAt, null, later)).resolvedCode());
            assertBudgetMatchesRows(pg);

            var effects = new AtomicInteger();
            var replay = caller.execute("POST /order caller", "pg-done-0001", "payload", () -> { effects.incrementAndGet(); return null; });
            assertTrue(replay.replayed()); assertEquals(409, replay.status()); assertEquals(marker.body(), replay.body());
            var rerun = caller.execute("POST /order caller", "pg-lost-0001", "payload", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(201, "ran"); });
            assertFalse(rerun.replayed()); assertEquals(1, effects.get());
            assertEquals(0, caller.usage().unknownRecords());
            assertBudgetMatchesRows(pg);
        }
    }

    @Test void capacityChangesOnlineForEveryStoreAndKeepsOlderClaimsValid() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var ds = migrated(pg);
            var old = new IdempotencyLimits(2, 1024 * 1024, 4096, 250);
            var secrets = SecretBox.load(dir.resolve("secrets"));
            var a = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, old), secrets, old);
            var b = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, old), secrets, old);
            a.execute("scope", "pg-cap-0001", "p", () -> new InvocationIdempotency.StoredResponse(200, "one"));
            assertThrows(RuleException.class, () -> a.execute("scope", "pg-cap-lost", "p", () -> { throw new IllegalStateException("crash"); }));
            long lostAt = a.lookup("scope", "pg-cap-lost").createdAt();
            assertEquals("IDEMPOTENCY_CAPACITY", assertThrows(RuleException.class, () -> b.execute("scope", "pg-cap-0002", "p", () -> { fail(); return null; })).resolvedCode());
            assertEquals("IDEMPOTENCY_CAPACITY_CONFLICT", assertThrows(RuleException.class, () -> a.reconfigure(new InvocationIdempotencyStore.CapacityLimits(1, 1024 * 1024, 4096))).resolvedCode());

            var raised = new InvocationIdempotencyStore.CapacityLimits(10, 4L * 1024 * 1024, 8192);
            assertEquals(new InvocationIdempotencyStore.CapacityLimits(2, 1024 * 1024, 4096), a.reconfigure(raised));
            try (var c = pg.connection(); var statement = c.createStatement(); var rows = statement.executeQuery("SELECT max_records, max_stored_bytes, max_response_bytes FROM ly_invocation_idempotency_budget")) {
                assertTrue(rows.next()); assertEquals(10, rows.getInt(1)); assertEquals(4L * 1024 * 1024, rows.getLong(2)); assertEquals(8192, rows.getInt(3));
            }
            // b keeps its old configuration and process: the next claim already uses the stored capacity.
            assertFalse(b.execute("scope", "pg-cap-0002", "p", () -> new InvocationIdempotency.StoredResponse(200, "two")).replayed());
            assertEquals(10, b.usage().maxRecords());
            var large = new IdempotencyLimits(2, 1024 * 1024, 8192, 250);
            var upgraded = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, large), secrets, large);
            String big = "z".repeat(6000);
            upgraded.execute("scope", "pg-cap-big", "p", () -> new InvocationIdempotency.StoredResponse(200, big));
            assertEquals(big, b.execute("scope", "pg-cap-big", "p", () -> null).body());
            assertEquals("unknown", upgraded.lookup("scope", "pg-cap-lost").state());
            assertBudgetMatchesRows(pg);
            assertNull(upgraded.resolveUnknown("scope", "pg-cap-lost", lostAt, null, lostAt + 65 * 60_000L));
            assertBudgetMatchesRows(pg);
            var tooLarge = new IdempotencyLimits(2, 1024 * 1024, 16384, 250);
            var refused = new InvocationIdempotency(new PostgresInvocationIdempotencyStore(ds, tooLarge), secrets, tooLarge);
            assertEquals("IDEMPOTENCY_UNAVAILABLE", assertThrows(RuleException.class, () -> refused.execute("scope", "pg-cap-0003", "p", () -> { fail(); return null; })).resolvedCode());
            assertNull(refused.lookup("scope", "pg-cap-0003"));
        }
    }
}
