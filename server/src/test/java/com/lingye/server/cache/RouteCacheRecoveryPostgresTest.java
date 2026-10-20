package com.lingye.server.cache;

import com.lingye.server.datasource.SecretBox;
import com.lingye.server.store.PostgresCatalogRepository;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.sql.ResultSet;
import static org.junit.jupiter.api.Assertions.*;

class RouteCacheRecoveryPostgresTest {
    @Test void intentCommitsWithCatalogAndRollbackFenceIsRecoveredAcrossRepositoryOwners(@TempDir Path temp) throws Exception {
        try (var pg = new IsolatedPostgres(temp)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            try (var firstRepo = new PostgresCatalogRepository(url,"lingye","fixture-password");
                 var secondRepo = new PostgresCatalogRepository(url,"lingye","fixture-password")) {
                try (var c=pg.connection(); var q=c.createStatement(); var r=q.executeQuery("SELECT to_regclass('ly_route_cache_sync')")) {
                    assertTrue(r.next()); assertNotNull(r.getString(1), "persistent cache synchronization intent table is required");
                }
                var config = new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS,"redis://unused","pg-recovery:",
                        Duration.ZERO,Duration.ofMillis(100),Duration.ofSeconds(2),Duration.ZERO,Duration.ZERO);
                var store = new InMemoryPublishedRouteCacheStore();
                var firstCache = new PublishedRouteCache(config,SecretBox.load(temp.resolve("key")),new ObjectMapper(),store);
                var secondCache = new PublishedRouteCache(config,SecretBox.load(temp.resolve("key")),new ObjectMapper(),store);
                try (var first = new RouteCacheRecoveryCoordinator(firstRepo,firstCache);
                     var second = new RouteCacheRecoveryCoordinator(secondRepo,secondCache)) {
                    try (var tx=firstRepo.begin()) {
                        first.beforeCommit(tx,RouteCacheRecoveryTest.journal());
                        assertTrue(tx.routeCacheSyncPending()); tx.commit();
                    }
                    try (var tx=secondRepo.begin()) { assertTrue(tx.routeCacheSyncPending()); tx.commit(); }
                    assertTrue(second.recoverNow().cacheReady());
                    try (var tx=firstRepo.begin()) {
                        assertFalse(tx.routeCacheSyncPending());
                        first.beforeCommit(tx,RouteCacheRecoveryTest.journal());
                        // No commit: PostgreSQL rolls back the intent while Redis remains safely fenced.
                    }
                    assertTrue(secondCache.recoveryPending());
                    assertTrue(second.recoverNow().cacheReady());
                    assertEquals(true,secondCache.status().get("healthy"));
                    try (var c=firstRepo.maintenanceDataSource().getConnection(); var q=c.createStatement();
                         ResultSet result=q.executeQuery("SELECT count(*) FROM ly_route_cache_sync")) {
                        assertTrue(result.next()); assertEquals(0,result.getInt(1));
                    }
                }
            }
        }
    }
}
