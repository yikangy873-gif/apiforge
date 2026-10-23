package com.lingye.server.contract;

import com.lingye.server.cache.InMemoryPublishedRouteCacheStore;
import com.lingye.server.cache.PublishedRouteCache;
import com.lingye.server.cache.PublishedRouteCacheConfig;
import com.lingye.server.calllog.CallLogDatabase;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.http.InvocationChannel;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 元库模式 + 路由缓存：路由缓存在执行前判定接口不存在的 404，本机端口和对外端口都计入拒绝计数。 */
class CallLogRouteCacheRejectionTest {
    private static final List<String> PROPERTIES = List.of("lingye.callLog.store", "lingye.callLog.dbUrl", "lingye.callLog.dbUser",
            "lingye.callLog.dbPassword", "lingye.callLog.instance");
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach void clear() { PROPERTIES.forEach(System::clearProperty); Platform.routeCacheOverride.remove(); }

    @Test void routeCacheNotFoundIsCounted(@TempDir Path dir) throws Exception {
        Path data = Files.createDirectories(dir.resolve("catalog"));
        var config = new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS, "redis://127.0.0.1:1", "rejections:",
                Duration.ZERO, Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO,
                50, Duration.ofSeconds(60), 16, Duration.ofHours(1));
        Platform.routeCacheOverride.set(new PublishedRouteCache(config, SecretBox.load(data), json, new InMemoryPublishedRouteCacheStore()));
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            System.setProperty("lingye.callLog.store", "postgres");
            System.setProperty("lingye.callLog.dbUrl", url);
            System.setProperty("lingye.callLog.dbUser", "lingye");
            System.setProperty("lingye.callLog.dbPassword", "fixture-password");
            System.setProperty("lingye.callLog.instance", "node-cache");
            try (Platform platform = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                awaitHealthy(platform);
                assertEquals(404, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/nobody/here", "{}", null, Map.of(), "127.0.0.1", "local-404").status());
                // 对外端口上这个 404 以异常交给控制器（既有行为），同样计数。
                var rejected = assertThrows(com.lingye.server.RuleException.class, () -> platform.openHttp(InvocationChannel.PUBLIC_HTTPS, "POST",
                        "/api/open/nobody/here", "{}", null, Map.of(), "127.0.0.1", "https-404"));
                assertEquals(404, rejected.status);
                CallLogDatabase database = (CallLogDatabase) field(platform.services, "callLogDatabase");
                // 没有调用日志要写，等日志库建好表再写计数（之前写失败的计数留在内存里）。
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (!Boolean.TRUE.equals(database.status().get("ready")) && System.nanoTime() < deadline) Thread.sleep(20);
                // “就绪”后分区可能还在建，第一次写可能失败留在内存（后台每 30 秒重试）；这里重试到写完。
                do { database.flushRejectionsNow(); Thread.sleep(50); }
                while (((Number) database.status().get("rejectionsPending")).intValue() > 0 && System.nanoTime() < deadline);
                Map<String, Long> counts = new HashMap<>();
                try (Connection c = pg.connection(); Statement s = c.createStatement();
                     ResultSet r = s.executeQuery("SELECT channel || '/' || reason, sum(count) FROM call_log.rejection_minute GROUP BY 1")) {
                    while (r.next()) counts.put(r.getString(1), r.getLong(2));
                }
                assertEquals(Map.of("local/NOT_FOUND", 1L, "public_https/NOT_FOUND", 1L), counts, String.valueOf(database.status()));
            }
        }
    }

    private static Object field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void awaitHealthy(Platform platform) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Map<String, Object> status = Map.of();
        while (System.nanoTime() < deadline) {
            status = platform.publishedRouteCacheStatus();
            if (Boolean.TRUE.equals(status.get("healthy"))) return;
            Thread.sleep(20);
        }
        fail(status.toString());
    }
}
