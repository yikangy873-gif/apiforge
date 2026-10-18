package com.lingye.server.store;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.BusinessDataSourcePool;
import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import com.lingye.server.datasource.SourceAdmission;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SourceTestPoolBudgetTest {
    @TempDir Path dir;

    @Test void retiredTestsKeepTheirOwnQuotaUntilShutdownWhilePublishedKeepsAFullPool() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16, 8);
            var testConfig = config(pg.port, 2);
            var held = new ArrayList<java.sql.Connection>();
            var closing = new CountDownLatch(2); var finish = new CountDownLatch(1);
            try {
                for (int revision = 1; revision <= 4; revision++) {
                    String key = "source@" + revision + "#test";
                    var pool = registry.getOrCreate("source", key, testConfig, SourceAdmission.Kind.TEST, deadline());
                    if (revision <= 2) held.add(pool.borrow());
                    else {
                        var callback = HikariBusinessDataSourcePool.class.getDeclaredField("afterClose"); callback.setAccessible(true);
                        Runnable release = (Runnable) callback.get(pool);
                        callback.set(pool, (Runnable) () -> {
                            closing.countDown();
                            try { assertTrue(finish.await(4, TimeUnit.SECONDS)); }
                            catch (InterruptedException unexpected) { throw new AssertionError(unexpected); }
                            release.run();
                        });
                    }
                    registry.evict(key);
                }
                assertTrue(closing.await(2, TimeUnit.SECONDS));
                assertEquals(8, registry.reservedTestCapacity("source"));
                assertEquals(8, registry.reservedCapacity("source"));
                RuleException busy = assertThrows(RuleException.class, () -> registry.getOrCreate("source", "source@5#test", testConfig, SourceAdmission.Kind.TEST, deadline()));
                assertEquals("SOURCE_BUSY", busy.resolvedCode());
                var published = registry.getOrCreate("source", "source@5", config(pg.port, 8), SourceAdmission.Kind.PUBLISHED, deadline());
                try (var connection = published.borrow(); var rows = connection.createStatement().executeQuery("SELECT 1")) {
                    assertTrue(rows.next()); assertEquals(1, rows.getInt(1));
                }
                assertEquals(8, published.stats().max());
                assertEquals(16, registry.reservedCapacity("source"));
                assertNotNull(registry.getOrCreate("other", "other@1#test", testConfig, SourceAdmission.Kind.TEST, deadline()));
                finish.countDown();
                for (var connection : held) connection.close();
                long wait = deadline();
                while (registry.reservedTestCapacity("source") != 0 && System.nanoTime() < wait) Thread.sleep(5);
                assertEquals(0, registry.reservedTestCapacity("source"));
                assertNotNull(registry.getOrCreate("source", "source@5#test", testConfig, SourceAdmission.Kind.TEST, deadline()));
            } finally {
                finish.countDown();
                for (var connection : held) connection.close();
                registry.closeAll();
            }
            assertEquals(0, registry.reservedCapacity("source"));
            assertEquals(0, registry.reservedTestCapacity("source"));
        }
    }

    @Test void sameRevisionTestPoolIsReusedButCannotBePromotedToPublished() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16, 8);
            try {
                var test = registry.getOrCreate("source", "source@1#test", config(pg.port, 2), SourceAdmission.Kind.TEST, deadline());
                assertSame(test, registry.getOrCreate("source", "source@1#test", config(pg.port, 2), SourceAdmission.Kind.TEST, deadline()));
                assertThrows(IllegalArgumentException.class, () -> registry.getOrCreate("source", "source@1#test", config(pg.port, 8), SourceAdmission.Kind.PUBLISHED, deadline()));
                try (var first = test.borrow(); var second = test.borrow()) {
                    var published = registry.getOrCreate("source", "source@1", config(pg.port, 8), SourceAdmission.Kind.PUBLISHED, deadline());
                    assertNotSame(test, published);
                    try (var formal = published.borrow()) { assertFalse(formal.isClosed()); }
                    assertEquals(2, test.stats().max()); assertEquals(8, published.stats().max());
                    assertEquals(10, registry.reservedCapacity("source"));
                    assertEquals(2, registry.reservedTestCapacity("source"));
                }
            } finally { registry.closeAll(); }
        }
    }

    @Test void aFullTestQuotaRotatesOnlyIdleTestPools() throws Exception {
        var registry = new HikariBusinessDataSourcePool.SimpleRegistry(16, 2);
        try {
            var published = registry.getOrCreate("source", "source@1", config(1, 8), SourceAdmission.Kind.PUBLISHED, deadline());
            var first = registry.getOrCreate("source", "source@1#test", config(1, 2), SourceAdmission.Kind.TEST, deadline());
            var second = registry.getOrCreate("source", "source@2#test", config(1, 2), SourceAdmission.Kind.TEST, deadline());
            assertSame(published, registry.get("source@1").orElseThrow(), "A full TEST quota must not retire unrelated idle published capacity");
            assertEquals(10, registry.reservedCapacity("source"));
            assertEquals(2, registry.reservedTestCapacity("source"));
            assertThrows(com.lingye.server.datasource.PoolRetiredException.class, first::borrow);
            assertNotNull(second);
        } finally { registry.closeAll(); }
    }

    @Test void pendingTestAcquisitionAndCancellationKeepThePublishedReservationAvailable() throws Exception {
        var registry = new HikariBusinessDataSourcePool.SimpleRegistry(10, 2);
        try (var socketServer = new java.net.ServerSocket(0);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var pool = registry.getOrCreate("source", "source@1#test", config(socketServer.getLocalPort(), 2), SourceAdmission.Kind.TEST, deadline());
            var accepted = executor.submit(socketServer::accept);
            var done = new CountDownLatch(1);
            var request = executor.submit(() -> {
                try (var ignored = pool.borrow()) { fail("A silent server cannot supply a PostgreSQL connection"); }
                catch (java.sql.SQLException expected) { }
                finally { done.countDown(); }
            });
            try (var socket = accepted.get(2, TimeUnit.SECONDS)) {
                long wait = deadline();
                while (pool.stats().waiting() == 0 && System.nanoTime() < wait) Thread.sleep(5);
                assertEquals(1, pool.stats().waiting());
                assertEquals("SOURCE_BUSY", assertThrows(RuleException.class, () -> registry.getOrCreate("source", "source@2#test", config(1, 2), SourceAdmission.Kind.TEST, deadline())).resolvedCode());
                assertNotNull(registry.getOrCreate("source", "source@2", config(1, 8), SourceAdmission.Kind.PUBLISHED, deadline()));
                assertEquals(10, registry.reservedCapacity("source"));
                request.cancel(true); assertTrue(done.await(2, TimeUnit.SECONDS));
            }
            registry.evict("source@1#test");
            long wait = deadline();
            while (registry.reservedTestCapacity("source") != 0 && System.nanoTime() < wait) Thread.sleep(5);
            assertEquals(0, registry.reservedTestCapacity("source"));
            assertNotNull(registry.getOrCreate("source", "source@2#test", config(1, 2), SourceAdmission.Kind.TEST, deadline()));
        } finally { registry.closeAll(); }
    }

    private static long deadline() { return System.nanoTime() + TimeUnit.SECONDS.toNanos(3); }
    private static BusinessDataSourcePool.PoolConfig config(int port, int size) {
        return new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + port + "/postgres?sslmode=disable&loginTimeout=1&socketTimeout=1", "lingye", "fixture-password", "public", size, 0, 1000);
    }
}
