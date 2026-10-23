package com.lingye.server.store;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.BusinessDataSourcePool;
import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SourceRevisionPoolBudgetTest {
    @TempDir Path dir;

    @Test void retiredRevisionKeepsItsCapacityUntilTheLastConnectionReturns() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry();
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres?ApplicationName=source-revision-budget", "lingye", "fixture-password", "public", 8, 0, 1000);
            try {
                var old = registry.getOrCreate("source@1", config);
                assertEquals(8, registry.reservedCapacity("source"));
                try (var lease = old.borrow()) {
                    registry.evict("source@1");
                    var second = registry.getOrCreate("source@2", config);
                    assertEquals(16, registry.reservedCapacity("source"));
                    try (var secondLease = second.borrow()) {
                        var busy = assertThrows(RuleException.class, () -> registry.getOrCreate("source@3", config), "Both retired and live borrowers retain their eight-connection reservations");
                        assertEquals(429, busy.status);
                        assertEquals("SOURCE_BUSY", busy.resolvedCode());
                    }
                    assertDoesNotThrow(() -> registry.getOrCreate("other-source@1", config), "Another stable source has an independent capacity budget");
                    try (var rows = lease.createStatement().executeQuery("SELECT 1")) { assertTrue(rows.next()); }
                }
                awaitCapacity(registry, "source", 8);
                assertDoesNotThrow(() -> registry.getOrCreate("source@3", config));
            } finally { registry.closeAll(); }
        }
    }

    @Test void threeLiveRevisionPoolsCanRotateWithinTheSameCapacityBudget() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            try {
                for (int round = 0; round < 3; round++) for (int revision = 1; revision <= 3; revision++) {
                    try (var connection = registry.getOrCreate("source@" + revision, config).borrow();
                         var rows = connection.createStatement().executeQuery("SELECT " + revision)) {
                        assertTrue(rows.next()); assertEquals(revision, rows.getInt(1));
                    }
                    registry.retainKeys(java.util.Set.of("source@1", "source@2", "source@3"));
                    assertTrue(registry.reservedCapacity("source") <= 16);
                }
            } finally { registry.closeAll(); }
        }
    }

    @Test void fetchedIdlePoolRetirementHasADistinctBeforeSqlFailure() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            try {
                var fetched = registry.getOrCreate("source@1", config);
                try (var connection = fetched.borrow()) { assertFalse(connection.isClosed()); }
                registry.getOrCreate("source@2", config);
                registry.getOrCreate("source@3", config);
                var retired = assertThrows(java.sql.SQLException.class, fetched::borrow);
                assertEquals("PoolRetiredException", retired.getClass().getSimpleName(), "Only a before-SQL retirement can be retried as a cache miss");
                try (var replacement = registry.getOrCreate("source@1", config).borrow();
                     var rows = replacement.createStatement().executeQuery("SELECT 1")) { assertTrue(rows.next()); }
            } finally { registry.closeAll(); }
        }
    }

    @Test void activeRevisionIsNeverEvictedToAdmitAnotherRevision() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            try {
                try (var first = registry.getOrCreate("source@1", config).borrow()) {
                    try (var second = registry.getOrCreate("source@2", config).borrow()) {
                        assertEquals("SOURCE_BUSY", assertThrows(RuleException.class, () -> registry.getOrCreate("source@3", config)).resolvedCode());
                        assertEquals(16, registry.reservedCapacity("source"));
                    }
                    try (var third = registry.getOrCreate("source@3", config).borrow();
                         var rows = first.createStatement().executeQuery("SELECT 1")) { assertTrue(rows.next()); assertEquals(1, rows.getInt(1)); }
                    assertEquals(16, registry.reservedCapacity("source"));
                }
            } finally { registry.closeAll(); }
        }
    }

    @Test void pendingConnectionAcquisitionPreventsIdleEvictionUntilCancellationFinishes() throws Exception {
        var registry = new HikariBusinessDataSourcePool.SimpleRegistry(8);
        try (var server = new java.net.ServerSocket(0);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + server.getLocalPort() + "/postgres?sslmode=disable&loginTimeout=2&socketTimeout=2", "lingye", "fixture-password", "public", 8, 0, 1000);
            var pool = registry.getOrCreate("source@1", config);
            var accepted = executor.submit(server::accept);
            var done = new java.util.concurrent.CountDownLatch(1);
            var pending = executor.submit(() -> {
                try (var connection = pool.borrow()) { fail("An unanswered server cannot provide a PostgreSQL connection"); }
                catch (java.sql.SQLException expected) { }
                finally { done.countDown(); }
            });
            try (var socket = accepted.get(2, java.util.concurrent.TimeUnit.SECONDS)) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (pool.stats().waiting() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
                assertEquals(0, pool.stats().active()); assertEquals(1, pool.stats().waiting());
                assertEquals("SOURCE_BUSY", assertThrows(RuleException.class, () -> registry.getOrCreate("source@2", config)).resolvedCode());
                pending.cancel(true);
                assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertDoesNotThrow(() -> registry.getOrCreate("source@2", config));
            assertEquals(8, registry.reservedCapacity("source"));
        } finally { registry.closeAll(); }
    }

    @Test void idleEvictionClosesOutsideTheRegistryLockAndRetainsCapacityUntilCallback() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            var closing = new java.util.concurrent.CountDownLatch(1); var finish = new java.util.concurrent.CountDownLatch(1);
            try {
                var oldest = registry.getOrCreate("source@1", config); registry.getOrCreate("source@2", config);
                var callback = HikariBusinessDataSourcePool.class.getDeclaredField("afterClose"); callback.setAccessible(true);
                Runnable release = (Runnable) callback.get(oldest);
                callback.set(oldest, (Runnable) () -> {
                    closing.countDown();
                    try { assertTrue(finish.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                    release.run();
                });
                var third = executor.submit(() -> registry.getOrCreate("source@3", config));
                assertTrue(closing.await(2, java.util.concurrent.TimeUnit.SECONDS));
                var other = executor.submit(() -> registry.getOrCreate("other@1", config));
                assertNotNull(other.get(500, java.util.concurrent.TimeUnit.MILLISECONDS), "Unrelated sources must not wait for the closing pool");
                assertEquals(16, registry.reservedCapacity("source"), "A pending close callback still owns its reservation");
                finish.countDown(); assertNotNull(third.get(2, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(16, registry.reservedCapacity("source"));
            } finally { finish.countDown(); registry.closeAll(); }
        }
    }

    @Test void closingRegistryDuringRevisionRotationPreservesTheOutstandingBorrower() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            try {
                try (var first = registry.getOrCreate("source@1", config).borrow()) {
                    var start = new java.util.concurrent.CountDownLatch(1);
                    var rotating = executor.submit(() -> {
                        start.await();
                        for (int attempt = 0; attempt < 100; attempt++) {
                            try (var connection = registry.getOrCreate("source@" + (2 + attempt % 2), config).borrow();
                                 var rows = connection.createStatement().executeQuery("SELECT 1")) { assertTrue(rows.next()); }
                            catch (IllegalStateException closed) { return null; }
                            catch (com.lingye.server.datasource.PoolRetiredException retired) { /* Before SQL only. */ }
                        }
                        return null;
                    });
                    var closing = executor.submit(() -> { start.await(); registry.closeAll(); return null; });
                    start.countDown(); rotating.get(3, java.util.concurrent.TimeUnit.SECONDS); closing.get(3, java.util.concurrent.TimeUnit.SECONDS);
                    // 轮换中被淘汰的旧池异步关闭，closeAll 返回时其预留可能尚未释放；最终只剩未归还的 source@1。
                    awaitCapacity(registry, "source", 8);
                    try (var rows = first.createStatement().executeQuery("SELECT 1")) { assertTrue(rows.next()); assertEquals(1, rows.getInt(1)); }
                }
                awaitCapacity(registry, "source", 0);
                assertTrue(registry.get("source@1").isEmpty());
                assertThrows(IllegalStateException.class, () -> registry.getOrCreate("source@4", config));
            } finally { registry.closeAll(); }
        }
    }

    @Test void idleRotationStopsAtTheOriginalConnectionDeadline() throws Exception {
        var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
        var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:1/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
        try {
            var first = registry.getOrCreate("source@1", config); registry.getOrCreate("source@2", config);
            var callback = HikariBusinessDataSourcePool.class.getDeclaredField("afterClose"); callback.setAccessible(true);
            Runnable release = (Runnable) callback.get(first);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100);
            callback.set(first, (Runnable) () -> {
                while (System.nanoTime() - deadline <= 0) java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
                release.run();
            });
            assertThrows(java.sql.SQLTimeoutException.class, () -> registry.getOrCreate("source", "source@3", config, deadline));
            assertTrue(registry.get("source@3").isEmpty(), "A completed close cannot restart a call whose connection deadline expired");
            awaitCapacity(registry, "source", 8);
        } finally { registry.closeAll(); }
    }

    @Test void slowPhysicalCloseCannotHoldTheRequestPastItsConnectionDeadline() throws Exception {
        var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16);
        var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:1/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
        var closing = new java.util.concurrent.CountDownLatch(1); var finish = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = registry.getOrCreate("source@1", config); registry.getOrCreate("source@2", config);
            var callback = HikariBusinessDataSourcePool.class.getDeclaredField("afterClose"); callback.setAccessible(true);
            Runnable release = (Runnable) callback.get(first);
            callback.set(first, (Runnable) () -> {
                closing.countDown();
                try { assertTrue(finish.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError("Request cancellation must not interrupt physical pool shutdown", interrupted); }
                release.run();
            });
            var request = executor.submit(() -> registry.getOrCreate("source", "source@3", config, System.nanoTime() + 100_000_000L));
            try {
                assertTrue(closing.await(2, java.util.concurrent.TimeUnit.SECONDS));
                var timeout = assertThrows(java.util.concurrent.ExecutionException.class, () -> request.get(500, java.util.concurrent.TimeUnit.MILLISECONDS));
                assertInstanceOf(java.sql.SQLTimeoutException.class, timeout.getCause());
                assertEquals(16, registry.reservedCapacity("source"), "An expired request must not reclaim an unfinished close");
            } finally { finish.countDown(); }
        } finally { finish.countDown(); registry.closeAll(); awaitCapacity(registry, "source", 0); }
    }

    private static void awaitCapacity(HikariBusinessDataSourcePool.SimpleRegistry registry, String source, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (registry.reservedCapacity(source) != expected && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(expected, registry.reservedCapacity(source));
    }

    @Test void temporaryAndUnreferencedPoolRetirementDoesNotWaitForPhysicalClose() throws Exception {
        var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:1/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
        for (boolean retain : java.util.List.of(false, true)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(8);
            var closing = new java.util.concurrent.CountDownLatch(1); var finish = new java.util.concurrent.CountDownLatch(1);
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var first = registry.getOrCreate("source@1", config);
                var callback = HikariBusinessDataSourcePool.class.getDeclaredField("afterClose"); callback.setAccessible(true);
                Runnable release = (Runnable) callback.get(first);
                callback.set(first, (Runnable) () -> {
                    closing.countDown();
                    try { assertTrue(finish.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                    release.run();
                });
                var retiring = executor.submit(() -> { if (retain) registry.retainKeys(java.util.Set.of()); else registry.evict("source@1"); });
                try {
                    assertTrue(closing.await(2, java.util.concurrent.TimeUnit.SECONDS));
                    retiring.get(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                    assertEquals(8, registry.reservedCapacity("source"));
                    assertEquals("SOURCE_BUSY", assertThrows(RuleException.class, () -> registry.getOrCreate("source@2", config)).resolvedCode());
                    assertNotNull(registry.getOrCreate("other@1", config));
                    var ownerClose = executor.submit(registry::closeAll);
                    assertThrows(java.util.concurrent.TimeoutException.class, () -> ownerClose.get(100, java.util.concurrent.TimeUnit.MILLISECONDS), "Owner close must await cleanup that was already removed from the cache");
                    finish.countDown(); ownerClose.get(2, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(0, registry.reservedCapacity("source"));
                } finally { finish.countDown(); }
            } finally { finish.countDown(); registry.closeAll(); }
        }
    }

    @Test void cancellingCapacityWaitDoesNotInterruptPhysicalPoolCleanup() throws Exception {
        var registry = new HikariBusinessDataSourcePool.SimpleRegistry(8);
        var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:1/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
        var closing = new java.util.concurrent.CountDownLatch(1); var finish = new java.util.concurrent.CountDownLatch(1);
        var requestDone = new java.util.concurrent.CountDownLatch(1); var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = registry.getOrCreate("source@1", config);
            var callback = HikariBusinessDataSourcePool.class.getDeclaredField("afterClose"); callback.setAccessible(true);
            Runnable release = (Runnable) callback.get(first);
            callback.set(first, (Runnable) () -> {
                closing.countDown();
                try { assertTrue(finish.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException unexpected) { interrupted.set(true); throw new AssertionError(unexpected); }
                release.run();
            });
            var request = executor.submit(() -> {
                try { registry.getOrCreate("source", "source@2", config, System.nanoTime() + 2_000_000_000L); }
                catch (java.sql.SQLTimeoutException expected) { assertTrue(Thread.currentThread().isInterrupted()); }
                finally { requestDone.countDown(); }
            });
            try {
                assertTrue(closing.await(2, java.util.concurrent.TimeUnit.SECONDS)); request.cancel(true);
                assertTrue(requestDone.await(500, java.util.concurrent.TimeUnit.MILLISECONDS));
                assertFalse(interrupted.get()); assertEquals(8, registry.reservedCapacity("source"));
            } finally { finish.countDown(); }
        } finally { finish.countDown(); registry.closeAll(); awaitCapacity(registry, "source", 0); }
    }

    @Test void poolStatsReportConfiguredMaximumRatherThanCurrentTotal() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var config = new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 4, 0, 1000);
            try (var pool = new HikariBusinessDataSourcePool("stats", config); var connection = pool.borrow()) {
                assertEquals(4, pool.stats().max(), "Maximum is capacity, not the number of physical connections created so far");
                assertEquals(pool.stats().active() + pool.stats().idle(), pool.stats().total());
            }
        }
    }
}
