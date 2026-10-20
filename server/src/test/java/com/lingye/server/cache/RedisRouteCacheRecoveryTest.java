package com.lingye.server.cache;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Owns a fresh temporary Redis process; never connects to a user's Redis or invokes redis-cli shutdown. */
class RedisRouteCacheRecoveryTest {
    @Test void luaFencingOwnershipAndIncrementalCollectionWorkOnIsolatedRedis(@TempDir Path temp) throws Exception {
        int port; try (var reservation = new ServerSocket(0)) { port = reservation.getLocalPort(); }
        Process redis = new ProcessBuilder(redisBinary(), "--port", Integer.toString(port), "--bind", "127.0.0.1",
                "--dir", temp.toString(), "--save", "", "--appendonly", "no")
                .redirectErrorStream(true).redirectOutput(temp.resolve("redis.log").toFile()).start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos(); boolean ready = false;
            while (System.nanoTime() < deadline && redis.isAlive()) {
                try (var socket = new Socket("127.0.0.1", port)) { ready=true; break; }
                catch (java.io.IOException ignored) { Thread.sleep(10); }
            }
            assertTrue(ready, "temporary Redis should bind its isolated ephemeral port");
            var config = new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS,"redis://127.0.0.1:"+port,"isolated:",
                    Duration.ZERO,Duration.ofMillis(500),Duration.ofSeconds(2),Duration.ZERO,Duration.ZERO,
                    2,Duration.ZERO,2,Duration.ofSeconds(1));
            var clock = new RouteCacheRecoveryTest.MutableClock();
            try (var store = new RedisPublishedRouteCacheStore(config)) {
                var expected = new LinkedHashMap<String,String>(); expected.put("absent",null);
                assertTrue(store.compareAndWrite(expected,Map.of("owner","first"),Set.of(),Duration.ZERO));
                assertFalse(store.compareAndWrite(Map.of("owner","second"),Map.of("payload","obsolete"),Set.of("owner"),Duration.ZERO));
                assertEquals("first",store.get("owner").orElseThrow()); assertTrue(store.get("payload").isEmpty());
                var cache = new PublishedRouteCache(config,SecretBox.load(temp.resolve("key")),new ObjectMapper(),store,clock);
                cache.rebuildAll(() -> Map.of("/old",RouteCacheRecoveryTest.JSON.createObjectNode().put("version",1)));
                String old=store.get("isolated:active").orElseThrow();
                try (var coordinator = new RouteCacheRecoveryCoordinator(new RouteCacheRecoveryTest.MemoryRepository(),cache)) {
                    assertTrue(coordinator.recoverNow().cacheReady());
                    assertEquals(1,cache.resolve("/current").path("version").asInt());
                    assertEquals(400,assertThrows(RuleException.class,()->cache.resolve("/old")).status);
                    for(int i=0;i<80;i++) cache.cleanupNamespaces();
                    assertTrue(scanAll(store,"isolated:"+old+":*").isEmpty());
                    assertEquals(1,scanAll(store,"isolated:namespace:*").size());
                    assertEquals(1,cache.resolve("/current").path("version").asInt());
                }
            }
        } finally {
            redis.destroy();
            if (!redis.waitFor(5,TimeUnit.SECONDS)) { redis.destroyForcibly(); assertTrue(redis.waitFor(5,TimeUnit.SECONDS)); }
            assertFalse(redis.isAlive());
        }
    }
    private static List<String> scanAll(PublishedRouteCacheStore store,String pattern) {
        List<String> keys=new ArrayList<>(); String cursor="0";
        do { var page=store.scan(pattern,cursor,10); keys.addAll(page.keys()); cursor=page.cursor(); } while(!"0".equals(cursor));
        return keys;
    }
    private static String redisBinary() {
        String configured=System.getProperty("lingye.test.redis.bin",System.getenv("LINGYE_TEST_REDIS_BIN"));
        if(configured!=null&&!configured.isBlank())return configured;
        for(String path:List.of("/opt/homebrew/bin/redis-server","/usr/local/bin/redis-server","/usr/bin/redis-server"))
            if(java.nio.file.Files.isExecutable(Path.of(path)))return path;
        return "redis-server";
    }
}
