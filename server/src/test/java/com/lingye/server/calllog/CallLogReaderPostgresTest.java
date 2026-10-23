package com.lingye.server.calllog;

import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 日志库查询（方案第 7 节）：默认时间范围、索引字段筛选、游标、计数上限、报文检索限制与大报文预览。 */
class CallLogReaderPostgresTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 同一 JVM 里其他测试类留下的线程（如文件日志的 lingye-call-log-<uuid>）不算本用例泄漏。 */
    private java.util.Set<Thread> threadsBefore = java.util.Set.of();

    @org.junit.jupiter.api.BeforeEach void rememberThreads() { threadsBefore = java.util.Set.copyOf(Thread.getAllStackTraces().keySet()); }

    @AfterEach void noCallLogThreadsLeft() throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        List<String> alive;
        do {
            alive = Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && !threadsBefore.contains(t)).map(Thread::getName)
                    .filter(name -> name.startsWith("lingye-call-log")).toList();
            if (alive.isEmpty()) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("call-log threads still running: " + alive);
    }

    private static CallLogDatabase open(IsolatedPostgres pg, Path spool) {
        var settings = new CallLogDatabaseSettings(pg.url(), "lingye", "fixture-password", "call_log", 2, 60, 60, 1L << 30, false,
                3, 7, ZONE, Duration.ofSeconds(2), "test-instance");
        return CallLogDatabase.start(settings, spool, new ObjectMapper(), Clock.system(ZONE), 1 << 20);
    }

    private static Map<String, Object> row(OffsetDateTime at, String endpointId, int status, String channel) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("at", at.toString());
        row.put("appId", "app-1"); row.put("appCode", "demo"); row.put("appName", "演示应用");
        row.put("endpointId", endpointId); row.put("endpointName", "查询订单"); row.put("method", "POST"); row.put("path", "/api/open/demo/" + endpointId);
        row.put("revisionId", "rev-1"); row.put("revisionNumber", 3);
        row.put("clientIp", "198.51.100.7"); row.put("peerAddress", "10.0.0.5"); row.put("channel", channel);
        row.put("requestParams", Map.of("orderNo", "A-" + endpointId, "password", "***"));
        row.put("outcome", status == 200 ? "success" : "failed"); row.put("resultCode", status == 200 ? "0000" : "9999");
        row.put("httpStatus", status); row.put("durationMs", 15); row.put("returnedRows", 2); row.put("affectedRows", null);
        row.put("requestId", "req-" + UUID.randomUUID());
        row.put("responseBody", Map.of("code", "0000", "data", Map.of("name", "张三")));
        return row;
    }

    private static CallLogReader.Query query(String endpointId, Integer status, String channel, String lookup, String requestKeyword,
                                             String responseKeyword, Instant start, Instant end, int limit, int offset, String before) {
        return new CallLogReader.Query(null, endpointId, null, null, null, requestKeyword, responseKeyword, null, status, channel,
                null, null, lookup, start, end, limit, offset, before);
    }

    private static List<Object> ids(CallLogReader.Page page) { return page.items().stream().map(r -> r.get("id")).toList(); }

    @Test void filtersUseTheDefaultDayAndLookupsSpanTheRetention(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg")); CallLogDatabase db = open(pg, dir.resolve("spool"))) {
            OffsetDateTime now = OffsetDateTime.now(ZONE);
            var recent = row(now.minusMinutes(10), "ep-1", 200, "public_https");
            var failed = row(now.minusHours(2), "ep-2", 500, "local");
            failed.put("errorId", "err-1"); failed.put("errorMessage", "库存不足");
            var yesterday = row(now.minusHours(26), "ep-1", 200, "public_https");
            var old = row(now.minusDays(30), "ep-1", 200, "public_https");
            for (var r : List.of(recent, failed, yesterday, old)) db.offer(r);
            assertTrue(db.awaitShipped(Duration.ofSeconds(30)), String.valueOf(db.status()));
            CallLogReader reader = db.reader();

            var day = reader.query(query(null, null, null, null, null, null, null, null, 50, 0, null));
            assertEquals(List.of(recent.get("id"), failed.get("id")), ids(day), "默认最近 24 小时，按时间倒序");
            assertTrue(day.defaultRange());
            assertFalse(day.totalCapped());
            Map<String, Object> first = day.items().getFirst();
            assertEquals("198.51.100.7", first.get("clientAddress"));
            assertEquals(2, first.get("rowCount"));
            assertEquals(Boolean.TRUE, first.get("payloadDeferred"));
            assertFalse(first.containsKey("responseBody"), "列表不读报文表");
            assertTrue(String.valueOf(first.get("at")).endsWith("+08:00"));

            assertEquals(List.of(failed.get("id")), ids(reader.query(query(null, 500, null, null, null, null, null, null, 50, 0, null))));
            assertEquals(List.of(failed.get("id")), ids(reader.query(query(null, null, "local", null, null, null, null, null, 50, 0, null))));
            assertEquals(List.of(failed.get("id")), ids(reader.query(query(null, null, null, "err-1", null, null, null, null, 50, 0, null))));
            // requestId / errorId 定位不受默认 24 小时限制，跨整个保留期。
            assertEquals(List.of(old.get("id")), ids(reader.query(query(null, null, null, (String) old.get("requestId"), null, null, null, null, 50, 0, null))));
            Instant monthAgo = now.minusDays(31).toInstant();
            assertEquals(List.of(recent.get("id"), yesterday.get("id"), old.get("id")),
                    ids(reader.query(query("ep-1", null, null, null, null, null, monthAgo, null, 50, 0, null))));

            // 游标翻页：与 offset 翻页结果一致，不重复不遗漏。
            var page1 = reader.query(query(null, null, null, null, null, null, monthAgo, null, 2, 0, null));
            assertEquals(4, page1.total());
            assertNotNull(page1.nextBefore());
            var page2 = reader.query(query(null, null, null, null, null, null, monthAgo, null, 2, 0, page1.nextBefore()));
            assertEquals(List.of(yesterday.get("id"), old.get("id")), ids(page2));
            assertEquals(ids(reader.query(query(null, null, null, null, null, null, monthAgo, null, 2, 2, null))), ids(page2));

            RuleException deep = assertThrows(RuleException.class, () -> reader.query(query(null, null, null, null, null, null, null, null, 50, 9_960, null)));
            assertEquals(400, deep.status);
            RuleException wide = assertThrows(RuleException.class,
                    () -> reader.query(query(null, null, null, null, null, null, now.minusDays(70).toInstant(), null, 50, 0, null)));
            assertTrue(wide.getMessage().contains("60 天"), wide.getMessage());
            assertThrows(RuleException.class, () -> reader.query(query(null, null, null, null, null, null, null, null, 50, 0, "not-a-cursor")));
        }
    }

    @Test void payloadSearchIsBoundedAndMatchesTheStoredMaskedText(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg")); CallLogDatabase db = open(pg, dir.resolve("spool"))) {
            OffsetDateTime now = OffsetDateTime.now(ZONE);
            var recent = row(now.minusMinutes(10), "ep-1", 200, "local");
            var earlier = row(now.minusHours(5), "ep-1", 500, "local");
            earlier.put("errorMessage", "库存不足");
            db.offer(recent);
            db.offer(earlier);
            assertTrue(db.awaitShipped(Duration.ofSeconds(30)));
            CallLogReader reader = db.reader();

            // 未选接口时默认只查最近 1 小时。
            var noEndpoint = reader.query(query(null, null, null, null, "a-ep-1", null, null, null, 50, 0, null));
            assertEquals(List.of(recent.get("id")), ids(noEndpoint));
            assertTrue(Duration.between(noEndpoint.start(), noEndpoint.end()).compareTo(Duration.ofHours(1)) <= 0);
            RuleException tooWide = assertThrows(RuleException.class, () -> reader.query(query(null, null, null, null, "a-ep-1", null,
                    now.minusHours(6).toInstant(), null, 50, 0, null)));
            assertTrue(tooWide.getMessage().contains("1 小时"), tooWide.getMessage());
            // 选了接口最长 24 小时；出参关键词同时匹配报文、错误信息和业务码。
            assertEquals(List.of(recent.get("id"), earlier.get("id")),
                    ids(reader.query(query("ep-1", null, null, null, null, "张三", now.minusHours(6).toInstant(), null, 50, 0, null))));
            assertEquals(List.of(earlier.get("id")),
                    ids(reader.query(query("ep-1", null, null, null, null, "库存", now.minusHours(6).toInstant(), null, 50, 0, null))));
            assertThrows(RuleException.class, () -> reader.query(query("ep-1", null, null, null, null, "张三",
                    now.minusHours(30).toInstant(), null, 50, 0, null)));
            // 已脱敏的值按存储的掩码匹配，搜不到原文。
            assertEquals(List.of(), ids(reader.query(query("ep-1", null, null, null, "secret-value", null, null, null, 50, 0, null))));
        }
    }

    @Test void totalsStopAtTenThousand(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg")); CallLogDatabase db = open(pg, dir.resolve("spool"))) {
            db.offer(row(OffsetDateTime.now(ZONE), "ep-1", 200, "local"));
            assertTrue(db.awaitShipped(Duration.ofSeconds(30)));
            try (Connection c = pg.connection(); Statement s = c.createStatement()) {
                s.execute("INSERT INTO call_log.invocation (id, called_at, outcome, endpoint_id) "
                        + "SELECT 'bulk-' || g, now() - g * interval '1 second', 'success', 'ep-bulk' FROM generate_series(1, 10050) g");
            }
            var page = db.reader().query(query("ep-bulk", null, null, null, null, null, null, null, 50, 0, null));
            assertEquals(CallLogReader.COUNT_CAP, page.total());
            assertTrue(page.totalCapped());
            assertEquals(50, page.items().size());
            var last = db.reader().query(query("ep-bulk", null, null, null, null, null, null, null, 50, 9_950, null));
            assertEquals(50, last.items().size());
            // 超过 1 万条之后只能用游标往后翻。
            var beyond = db.reader().query(query("ep-bulk", null, null, null, null, null, null, null, 50, 0, last.nextBefore()));
            assertEquals("bulk-10001", beyond.items().getFirst().get("id"));
        }
    }

    @Test void detailPreviewsLargePayloadsAndLoadsThemInFull(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg")); CallLogDatabase db = open(pg, dir.resolve("spool"))) {
            var small = row(OffsetDateTime.now(ZONE), "ep-1", 200, "local");
            var large = row(OffsetDateTime.now(ZONE), "ep-1", 200, "local");
            large.put("responseBody", Map.of("data", "x".repeat(200_000)));
            db.offer(small);
            db.offer(large);
            assertTrue(db.awaitShipped(Duration.ofSeconds(30)));
            CallLogReader reader = db.reader();

            var detail = reader.detail((String) small.get("id"), OffsetDateTime.parse((String) small.get("at")).toInstant(), false);
            assertEquals(Map.of("code", "0000", "data", Map.of("name", "张三")), detail.get("responseBody"));
            assertEquals(Map.of("orderNo", "A-ep-1", "password", "***"), detail.get("requestParams"));

            Instant at = OffsetDateTime.parse((String) large.get("at")).toInstant();
            var preview = reader.detail((String) large.get("id"), at, false);
            assertEquals(Boolean.TRUE, preview.get("responseTruncated"));
            assertEquals(CallLogReader.PREVIEW_CHARS, ((String) preview.get("responsePreview")).length());
            assertFalse(preview.containsKey("responseBody"));
            assertTrue(((Number) preview.get("responseBytes")).longValue() > 200_000);
            var full = reader.detail((String) large.get("id"), at, true);
            assertEquals("x".repeat(200_000), ((Map<?, ?>) full.get("responseBody")).get("data"));

            assertNull(reader.detail((String) large.get("id"), at.minusSeconds(5), false), "时间不对查不到");
        }
    }

    @Test void rejectionsAreCountedPerMinuteAndLargePayloadsAreSummarised(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg")); CallLogDatabase db = open(pg, dir.resolve("spool"))) {
            var small = row(OffsetDateTime.now(ZONE), "ep-1", 200, "local");
            var big = row(OffsetDateTime.now(ZONE), "ep-big", 200, "public_https");
            big.put("responseBody", Map.of("data", "y".repeat(100_000)));
            var bigRequest = row(OffsetDateTime.now(ZONE), "ep-big", 200, "public_https");
            bigRequest.put("requestBytes", 80_000);
            db.offer(small); db.offer(big); db.offer(bigRequest);
            assertTrue(db.awaitShipped(Duration.ofSeconds(30)), String.valueOf(db.status()));
            for (int i = 0; i < 5; i++) db.reject("public_https", "NOT_FOUND", null);
            db.reject("local", "METHOD_NOT_ALLOWED", "ep-1");
            db.reject("local", "METHOD_NOT_ALLOWED", "ep-1");
            db.reject("public_http", "PROTOCOL_MISMATCH", null);
            db.flushRejectionsNow();
            // 同一分钟再来一次：按主键累加，不新起一行。
            db.reject("public_https", "NOT_FOUND", null);
            db.flushRejectionsNow();
            try (var c = pg.connection(); var s = c.createStatement();
                 var r = s.executeQuery("SELECT count(*) - count(DISTINCT minute), sum(count) FROM call_log.rejection_minute WHERE reason = 'NOT_FOUND'")) {
                r.next();
                assertEquals(0, r.getInt(1), "同一分钟只有一行（跨分钟时各一行）");
                assertEquals(6, r.getInt(2));
            }

            Map<String, Object> stats = db.reader().stats(null, null);
            Map<?, ?> rejections = (Map<?, ?>) stats.get("rejections");
            assertEquals(9L, ((Number) rejections.get("total")).longValue());
            assertEquals(Map.of("NOT_FOUND", 6L, "METHOD_NOT_ALLOWED", 2L, "PROTOCOL_MISMATCH", 1L), rejections.get("byReason"));
            assertEquals(Map.of("ep-1", 2L), rejections.get("byEndpoint"));
            assertEquals(Boolean.TRUE, ((Map<?, ?>) stats.get("range")).get("defaulted"));
            List<?> large = (List<?>) stats.get("largePayloads");
            assertEquals(1, large.size(), "只有 ep-big 超过 64 KB");
            Map<?, ?> entry = (Map<?, ?>) large.getFirst();
            assertEquals("ep-big", entry.get("endpointId"));
            assertEquals(2L, entry.get("calls"));
            assertEquals(1L, entry.get("largeRequests"));
            assertEquals(1L, entry.get("largeResponses"));
            assertTrue(((Number) entry.get("maxResponseBytes")).longValue() > 100_000);

            // 日志库不可用时计数留在内存，恢复后写入。
            pg.stop();
            db.reject("local", "SOURCE_BUSY", "ep-1");
            db.flushRejectionsNow();
            assertEquals(1, ((Number) db.status().get("rejectionsPending")).intValue());
            assertNotNull(db.status().get("rejectionError"));
            pg.start();
            // 重启后连接池里可能还有断开的旧连接，第一次写可能失败；后台每 30 秒重试，这里多试几次。
            for (int i = 0; i < 5 && ((Number) db.status().get("rejectionsPending")).intValue() > 0; i++) db.flushRejectionsNow();
            assertEquals(0, ((Number) db.status().get("rejectionsPending")).intValue(), String.valueOf(db.status()));
            Map<?, ?> after = (Map<?, ?>) db.reader().stats(null, null).get("rejections");
            assertEquals(1L, ((Map<?, ?>) after.get("byReason")).get("SOURCE_BUSY"));
        }
    }
}
