package com.lingye.server.store;

import com.lingye.server.contract.Platform;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.migrate.CatalogMigrator;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class CatalogRepositoryLifecycleTest {
    @TempDir Path dir;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void closedRepositoryRejectsNewOwnersInsteadOfRetainingDeadPools() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var repository = repository(pg)) {
            repository.retain();
            repository.release();
            assertThrows(IllegalStateException.class, repository::retain,
                    "a completed last-owner close must make future retention fail immediately");
            assertNoCatalogConnections(pg);
        }
    }

    @Test void closingOnePlatformPreservesSharedRepositoryUntilTheLastPlatformCloses() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var repository = repository(pg);
             var first = platform("first", repository); var second = platform("second", repository)) {
            first.createApp(JSON.readTree("{\"name\":\"shared\",\"code\":\"shared\"}"));
            first.close();
            first.close();
            assertEquals(1, second.listApps().size());
            second.createApp(JSON.readTree("{\"name\":\"survivor\",\"code\":\"survivor\"}"));
            assertEquals(2, second.listApps().size());
            second.close();
            assertNoCatalogConnections(pg);
            assertThrows(IllegalStateException.class, repository::retain);
        }
    }

    @Test void explicitCloseWaitsForExistingOwnersAndRejectsNewOnes() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var repository = repository(pg)) {
            repository.retain();
            try {
                repository.close();
                try (var read = repository.beginRead()) {
                    assertNotNull(read.read());
                    read.commit();
                }
                assertThrows(IllegalStateException.class, repository::retain);
            } finally { repository.release(); }
            assertNoCatalogConnections(pg);
        }
    }

    @Test void lastOwnerReleaseRacingNewOwnerCannotHandOutAClosedPool() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int attempt = 0; attempt < 20; attempt++) {
                try (var repository = repository(pg)) {
                    repository.retain();
                    var start = new CountDownLatch(1);
                    var releasing = workers.submit(() -> { start.await(); repository.release(); return null; });
                    var acquiring = workers.submit(() -> {
                        start.await();
                        try { repository.retain(); }
                        catch (IllegalStateException alreadyClosed) { return null; }
                        try (var read = repository.beginRead()) {
                            assertNotNull(read.read());
                            read.commit();
                        } finally { repository.release(); }
                        return null;
                    });
                    start.countDown();
                    releasing.get(5, TimeUnit.SECONDS);
                    acquiring.get(5, TimeUnit.SECONDS);
                }
            }
            assertNoCatalogConnections(pg);
        }
    }

    @Test void migrationClosesPoolsAfterDryRunApplyAndRejectedImport() throws Exception {
        Path catalog = dir.resolve("catalog");
        Files.createDirectories(catalog);
        Files.writeString(catalog.resolve("contract-catalog.json"), "{\"schemaVersion\":2,\"apps\":[],\"sources\":[],\"endpoints\":[],\"sqlAssets\":[]}");
        try (var pg = new IsolatedPostgres(dir)) {
            var migrator = new CatalogMigrator();
            assertTrue(migrator.run(catalog, url(pg), "lingye", "fixture-password", true).ok);
            assertNoCatalogConnections(pg);
            assertTrue(migrator.run(catalog, url(pg), "lingye", "fixture-password", false).ok);
            assertNoCatalogConnections(pg);
            try (var platform = Platform.openPostgres(dir.resolve("writer"), url(pg), "lingye", "fixture-password")) {
                platform.createApp(JSON.readTree("{\"name\":\"existing\",\"code\":\"existing\"}"));
            }
            assertNoCatalogConnections(pg);
            assertThrows(IllegalStateException.class, () -> migrator.run(catalog, url(pg), "lingye", "fixture-password", false));
            assertNoCatalogConnections(pg);
        }
    }

    private Platform platform(String name, CatalogRepository repository) {
        Path data = dir.resolve(name);
        return new Platform(data, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(data.resolve("versions.json")), null, repository);
    }
    private PostgresCatalogRepository repository(IsolatedPostgres pg) { return new PostgresCatalogRepository(url(pg), "lingye", "fixture-password"); }
    private String url(IsolatedPostgres pg) { return "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"; }

    private void assertNoCatalogConnections(IsolatedPostgres pg) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        int remaining;
        do {
            try (var connection = pg.connection(); var rows = connection.createStatement().executeQuery(
                    "SELECT count(*) FROM pg_stat_activity WHERE application_name IN ('lingye-catalog-read','lingye-catalog-write')")) {
                assertTrue(rows.next()); remaining = rows.getInt(1);
            }
            if (remaining == 0) return;
            Thread.sleep(10);
        } while (System.nanoTime() < end);
        assertEquals(0, remaining, "all metadata backends owned by the completed operation must be closed");
    }
}
