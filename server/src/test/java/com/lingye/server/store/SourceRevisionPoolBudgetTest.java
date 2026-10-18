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
                    registry.getOrCreate("source@2", config);
                    assertEquals(16, registry.reservedCapacity("source"));
                    var busy = assertThrows(RuleException.class, () -> registry.getOrCreate("source@3", config), "A retired pool with an outstanding borrower still owns its eight-connection reservation");
                    assertEquals(429, busy.status);
                    assertEquals("SOURCE_BUSY", busy.resolvedCode());
                    assertDoesNotThrow(() -> registry.getOrCreate("other-source@1", config), "Another stable source has an independent capacity budget");
                    try (var rows = lease.createStatement().executeQuery("SELECT 1")) { assertTrue(rows.next()); }
                }
                assertEquals(8, registry.reservedCapacity("source"));
                assertDoesNotThrow(() -> registry.getOrCreate("source@3", config));
            } finally { registry.closeAll(); }
        }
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
