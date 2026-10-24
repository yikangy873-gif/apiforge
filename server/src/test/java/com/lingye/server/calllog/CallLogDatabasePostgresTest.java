package com.lingye.server.calllog;

import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 在临时 PostgreSQL（生产为 12.16，用 LINGYE_PG_BIN 指向 12 运行）上验证调用日志写库。 */
class CallLogDatabasePostgresTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final ObjectMapper json = new ObjectMapper();

    /** 同一 JVM 里其他测试类留下的线程（如文件日志的 lingye-call-log-<uuid>）不算本用例泄漏。 */
    private java.util.Set<Thread> threadsBefore = java.util.Set.of();

    @org.junit.jupiter.api.BeforeEach void rememberThreads() { threadsBefore = java.util.Set.copyOf(Thread.getAllStackTraces().keySet()); }

    /** 每个用例结束后，写库相关的后台线程（发送、缓冲写入、连接池）都必须已退出。 */
    @org.junit.jupiter.api.AfterEach void noCallLogThreadsLeft() throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        java.util.List<String> alive;
        do {
            alive = Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && !threadsBefore.contains(t)).map(Thread::getName)
                    .filter(name -> name.startsWith("lingye-call-log")).toList();
            if (alive.isEmpty()) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("call-log threads still running: " + alive);
    }

    private static CallLogDatabaseSettings settings(IsolatedPostgres pg, long spoolBytes, boolean reject) {
        return new CallLogDatabaseSettings(pg.url(), "lingye", "fixture-password", "call_log", 2, 60, 30, spoolBytes, reject,
                3, 7, ZONE, Duration.ofSeconds(2), "test-instance");
    }

    private static CallLogDatabase open(CallLogDatabaseSettings settings, Path spool) {
        return CallLogDatabase.start(settings, spool, new ObjectMapper(), Clock.system(ZONE), 1 << 20);
    }

    private static Map<String, Object> row(OffsetDateTime at) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("at", at.toString());
        row.put("appId", "app-1"); row.put("appCode", "demo"); row.put("appName", "演示");
        row.put("endpointId", "ep-1"); row.put("endpointName", "查询"); row.put("method", "POST"); row.put("path", "/api/open/demo/q");
        row.put("revisionId", "rev-1"); row.put("revisionNumber", 3);
        row.put("clientAddress", "198.51.100.7"); row.put("clientIp", "198.51.100.7"); row.put("peerAddress", "10.0.0.5");
        row.put("channel", "public_https"); row.put("userAgent", "curl/8"); row.put("traceId", "4bf92f3577b34da6a3ce929d0e0e4736");
        row.put("requestBytes", 12); row.put("mode", "sql"); row.put("datasourceId", "ds-1");
        row.put("requestParams", Map.of("id", 7, "password", "***"));
        row.put("outcome", "success"); row.put("resultCode", "0000"); row.put("httpStatus", 200); row.put("durationMs", 15);
        row.put("rowCount", 1); row.put("returnedRows", 1); row.put("affectedRows", null);
        row.put("transactionStatus", "committed"); row.put("externalCalls", null);
        row.put("errorMessage", null); row.put("errorId", null); row.put("errorCode", null);
        row.put("requestId", "req-" + UUID.randomUUID());
        row.put("test", false); row.put("source", "published");
        row.put("responseBody", Map.of("code", "0000", "data", Map.of("name", "张三")));
        return row;
    }

    private static long count(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) { r.next(); return r.getLong(1); }
    }

    private static List<String> strings(Connection c, String sql) throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) { while (r.next()) out.add(r.getString(1)); }
        return out;
    }

    @Test void migratesIntoItsOwnSchemaAndStoresEveryFieldOnce(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection c = pg.connection()) {
            try (Statement s = c.createStatement()) { s.execute("CREATE TABLE public.meta_marker(id int)"); }
            Map<String, Object> row = row(OffsetDateTime.now(ZONE));
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                db.offer(row);
                db.offer(row); // 重复投递按主键去重
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)), String.valueOf(db.status()));
                assertEquals(true, db.status().get("ready"));
            }
            assertEquals(1, count(c, "SELECT count(*) FROM call_log.invocation"));
            assertEquals(1, count(c, "SELECT count(*) FROM call_log.payload"));
            assertEquals(1, count(c, "SELECT count(*) FROM call_log.flyway_schema_history WHERE version = '1' AND success"));
            assertEquals(1, count(c, "SELECT count(*) FROM call_log.flyway_schema_history WHERE version = '2' AND success"));
            assertEquals(1, count(c, "SELECT count(*) FROM call_log.flyway_schema_history WHERE version = '3' AND success"));
            assertEquals(1, count(c, "SELECT count(*) FROM call_log.flyway_schema_history WHERE version = '4' AND success"));
            // V4：报文两列在父表与每个已建分区上都是 STORAGE MAIN（压缩后优先行内）。
            assertEquals(List.of(), strings(c, "SELECT c.relname || '.' || a.attname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                    + "JOIN pg_attribute a ON a.attrelid=c.oid WHERE n.nspname='call_log' AND (c.relname='payload' OR c.relname LIKE 'payload\\_%') "
                    + "AND c.relkind IN ('p','r') AND a.attname IN ('request_params','response_body') AND a.attstorage <> 'm'"));
            // 分区父表、字段及非主键父索引都有中文说明；按天分区的子表、子索引不继承注释，不在此列。
            assertEquals(List.of(), strings(c, "SELECT c.relname || '.' || a.attname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                    + "JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped WHERE n.nspname='call_log' AND c.relkind='p' "
                    + "AND (nullif(obj_description(c.oid,'pg_class'),'') IS NULL OR nullif(col_description(c.oid,a.attnum),'') IS NULL)"));
            assertEquals(List.of(), strings(c, "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                    + "LEFT JOIN pg_constraint k ON k.conindid=c.oid WHERE n.nspname='call_log' AND c.relkind='I' AND k.oid IS NULL "
                    + "AND nullif(obj_description(c.oid,'pg_class'),'') IS NULL"));
            assertEquals(6, count(c, "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                    + "LEFT JOIN pg_constraint k ON k.conindid=c.oid WHERE n.nspname='call_log' AND c.relkind='I' AND k.oid IS NULL"));
            assertEquals(0, count(c, "SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name='flyway_schema_history'"));
            assertEquals(0, count(c, "SELECT count(*) FROM public.meta_marker"), "元库 public 模式的表不受影响");
            // 今天前 1 天到后 7 天，摘要、报文、拒绝计数三张表各 9 个分区。
            assertEquals(27, count(c, "SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='call_log' AND c.relkind='r'"));
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                    "SELECT i.channel, i.client_ip, i.peer_address, i.user_agent, i.trace_id, i.mode, i.datasource_id, i.http_status, i.returned_rows, "
                            + "i.affected_rows, i.transaction_status, i.error_code, i.server_instance, i.revision_number, i.request_bytes, i.response_bytes, "
                            + "p.request_params, p.response_body, i.tableoid::regclass::text FROM call_log.invocation i JOIN call_log.payload p USING (called_at, id)")) {
                assertTrue(r.next());
                assertEquals("public_https", r.getString(1));
                assertEquals("198.51.100.7", r.getString(2));
                assertEquals("10.0.0.5", r.getString(3));
                assertEquals("curl/8", r.getString(4));
                assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", r.getString(5));
                assertEquals("sql", r.getString(6));
                assertEquals("ds-1", r.getString(7));
                assertEquals(200, r.getInt(8));
                assertEquals(1, r.getInt(9));
                assertNull(r.getObject(10));
                assertEquals("committed", r.getString(11));
                assertNull(r.getString(12));
                assertEquals("test-instance", r.getString(13));
                assertEquals(3, r.getLong(14));
                assertEquals(12, r.getInt(15));
                assertEquals(json.writeValueAsBytes(row.get("responseBody")).length, r.getInt(16));
                assertEquals("***", json.readTree(r.getString(17)).path("password").asString());
                assertEquals("张三", json.readTree(r.getString(18)).path("data").path("name").asString());
                assertEquals("call_log.invocation_" + LocalDate.now(ZONE).toString().replace("-", ""), r.getString(19));
            }
        }
    }

    @Test void legacyRowsKeepMissingFieldsEmptyAndJsonNullStaysDistinct(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection c = pg.connection()) {
            Map<String, Object> legacy = new LinkedHashMap<>();
            legacy.put("id", "legacy-1"); legacy.put("at", OffsetDateTime.now(ZONE).toString());
            legacy.put("clientAddress", "127.0.0.1"); legacy.put("outcome", "failed"); legacy.put("httpStatus", 400); legacy.put("rowCount", 5);
            legacy.put("errorMessage", "bad\0value");
            Map<String, Object> nullBody = row(OffsetDateTime.now(ZONE));
            nullBody.put("responseBody", null);
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                db.offer(legacy);
                db.offer(nullBody);
                db.offer(Map.of("not", "a log row"));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)), String.valueOf(db.status()));
                assertEquals(1L, db.status().get("skippedRows"));
            }
            assertEquals(List.of("127.0.0.1|127.0.0.1|5|bad�value|"), strings(c,
                    "SELECT concat_ws('|', client_ip, peer_address, returned_rows, error_message, coalesce(channel,'')) FROM call_log.invocation WHERE id='legacy-1'"));
            assertEquals(List.of("absent"), strings(c, "SELECT coalesce(response_body, 'absent') FROM call_log.payload WHERE id='legacy-1'"));
            assertEquals(List.of("null"), strings(c, "SELECT response_body FROM call_log.payload WHERE id='" + nullBody.get("id") + "'"));
        }
    }

    @Test void outageIsBufferedLocallyAndBackfilledAfterRecovery(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir)) {
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                db.offer(row(OffsetDateTime.now(ZONE)));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)));
                pg.stop();
                for (int i = 0; i < 50; i++) db.offer(row(OffsetDateTime.now(ZONE)));
                assertFalse(db.awaitShipped(Duration.ofSeconds(3)));
                Map<String, Object> down = db.status();
                assertTrue(((Number) down.get("unshippedBytes")).longValue() > 0, String.valueOf(down));
                assertTrue(((Number) down.get("failureCount")).longValue() > 0, String.valueOf(down));
                assertFalse(db.rejecting());
                pg.start();
                assertTrue(db.awaitShipped(Duration.ofSeconds(60)), String.valueOf(db.status()));
                assertEquals(51L, db.status().get("shippedCount"));
                assertNull(db.status().get("lastError"));
            }
            try (Connection c = pg.connection()) { assertEquals(51, count(c, "SELECT count(*) FROM call_log.invocation")); }
        }
    }

    @Test void restartResumesUnshippedRowsFromTheLocalBuffer(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir)) {
            pg.stop();
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                for (int i = 0; i < 10; i++) db.offer(row(OffsetDateTime.now(ZONE)));
                Thread.sleep(500);
            }
            pg.start();
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                assertTrue(db.awaitShipped(Duration.ofSeconds(60)), String.valueOf(db.status()));
            }
            try (Connection c = pg.connection()) { assertEquals(10, count(c, "SELECT count(*) FROM call_log.invocation")); }
        }
    }

    @Test void fullBufferDropsByDefaultAndRejectsOnlyWhenConfigured(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir)) {
            pg.stop();
            try (CallLogDatabase drop = open(settings(pg, 1 << 20, false), dir.resolve("drop"))) {
                for (int i = 0; i < 2000; i++) drop.offer(row(OffsetDateTime.now(ZONE)));
                assertTrue(((Number) drop.status().get("droppedCount")).longValue() > 0, String.valueOf(drop.status()));
                assertEquals(true, drop.status().get("full"));
                assertFalse(drop.rejecting());
                assertEquals("drop", drop.status().get("onBufferFull"));
            }
            try (CallLogDatabase reject = open(settings(pg, 1 << 20, true), dir.resolve("reject"))) {
                for (int i = 0; i < 2000; i++) reject.offer(row(OffsetDateTime.now(ZONE)));
                assertTrue(reject.rejecting());
            }
            pg.start();
        }
    }

    @Test void createsMissingPastPartitionsAndDropsExpiredOnesPerTable(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection c = pg.connection()) {
            LocalDate today = LocalDate.now(ZONE);
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                // 20 天前的记录：分区不存在时当场补建。
                db.offer(row(today.minusDays(20).atTime(12, 0).atZone(ZONE).toOffsetDateTime()));
                // 超过 60 天的记录直接跳过，不为过期日期建分区。
                db.offer(row(today.minusDays(61).atTime(12, 0).atZone(ZONE).toOffsetDateTime()));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)), String.valueOf(db.status()));
                String old = today.minusDays(20).toString().replace("-", "");
                assertEquals(1, count(c, "SELECT count(*) FROM call_log.invocation_" + old));
                assertEquals(0, count(c, "SELECT count(*) FROM pg_class WHERE relname = 'invocation_" + today.minusDays(61).toString().replace("-", "") + "'"));
                // 报文只保留 30 天：35 天后再维护，invocation 的 20 天前分区（第 55 天）还在，payload 的已删除。
                db.maintain(today.plusDays(35), true);
                assertEquals(1, count(c, "SELECT count(*) FROM pg_class WHERE relname = 'invocation_" + old + "'"));
                assertEquals(0, count(c, "SELECT count(*) FROM pg_class WHERE relname = 'payload_" + old + "'"));
                db.maintain(today.plusDays(45), true);
                assertEquals(0, count(c, "SELECT count(*) FROM pg_class WHERE relname = 'invocation_" + old + "'"));
            }
        }
    }

    @Test void expiredPartitionsAreDetachedFirstAndLeftoverDetachedTablesAreDropped(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection c = pg.connection()) {
            LocalDate today = LocalDate.now(ZONE);
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                db.offer(row(today.minusDays(10).atTime(9, 0).atZone(ZONE).toOffsetDateTime()));
                db.offer(row(today.minusDays(5).atTime(9, 0).atZone(ZONE).toOffsetDateTime()));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)), String.valueOf(db.status()));
                String old = today.minusDays(10).toString().replace("-", "");
                String kept = today.minusDays(5).toString().replace("-", "");
                // 模拟上次维护在 DETACH 之后、DROP 之前中断：报文分区已脱离父表但还在。
                try (Statement s = c.createStatement()) { s.execute("ALTER TABLE call_log.payload DETACH PARTITION call_log.payload_" + old); }
                assertEquals(0, count(c, "SELECT count(*) FROM call_log.payload WHERE called_at < now() - interval '9 days'"));
                // 摘要保留 60 天、报文 30 天：today + 52 时 10 天前的分区全部过期（含已脱离的报文表）；
                // 5 天前的摘要还在保留期内，同一天的报文已过期、走先脱离再删除。
                db.maintain(today.plusDays(52), true);
                for (String table : List.of("invocation", "payload", "rejection_minute"))
                    assertEquals(0, count(c, "SELECT count(*) FROM pg_class WHERE relname = '" + table + "_" + old + "'"), table);
                assertEquals(1, count(c, "SELECT count(*) FROM call_log.invocation_" + kept));
                assertEquals(0, count(c, "SELECT count(*) FROM pg_class WHERE relname = 'payload_" + kept + "'"));
            }
        }
    }

    /** 可拨动的时钟：模拟“一小时后”触发例行分区维护。 */
    private static final class MovableClock extends Clock {
        private volatile java.time.Instant now = java.time.Instant.now();
        void advance(Duration by) { now = now.plus(by); }
        @Override public ZoneId getZone() { return ZONE; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public java.time.Instant instant() { return now; }
    }

    @Test void blockedMaintenanceIsRecordedAndDoesNotStopShipping(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection c = pg.connection(); Connection holder = pg.connection()) {
            MovableClock clock = new MovableClock();
            LocalDate today = LocalDate.now(clock);
            try (CallLogDatabase db = CallLogDatabase.start(settings(pg, 1 << 24, false), dir.resolve("spool"), new ObjectMapper(), clock, 1 << 20)) {
                db.offer(row(OffsetDateTime.now(ZONE)));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)), String.valueOf(db.status()));
                String future = "invocation_" + today.plusDays(7).toString().replace("-", "");
                try (Statement s = c.createStatement()) { s.execute("DROP TABLE call_log." + future); }
                holder.setAutoCommit(false);
                try (Statement s = holder.createStatement()) { s.execute("LOCK TABLE call_log.invocation IN ACCESS SHARE MODE"); }
                clock.advance(Duration.ofMinutes(61));
                long deadline = System.nanoTime() + 20_000_000_000L;
                while (db.status().get("maintenanceError") == null && System.nanoTime() < deadline) Thread.sleep(50);
                assertNotNull(db.status().get("maintenanceError"), String.valueOf(db.status()));
                // 维护失败期间照常写库（持锁的是只读会话，与写入不冲突）。
                for (int i = 0; i < 5; i++) db.offer(row(OffsetDateTime.now(ZONE)));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)), String.valueOf(db.status()));
                assertNull(db.status().get("lastError"));
                holder.rollback();
                // 5 分钟后重试，补建成功并清除失败原因。
                clock.advance(Duration.ofMinutes(6));
                deadline = System.nanoTime() + 20_000_000_000L;
                while (db.status().get("maintenanceError") != null && System.nanoTime() < deadline) Thread.sleep(50);
                assertNull(db.status().get("maintenanceError"), String.valueOf(db.status()));
                assertEquals(1, count(c, "SELECT count(*) FROM pg_class WHERE relname = '" + future + "'"));
            }
            assertEquals(6, count(c, "SELECT count(*) FROM call_log.invocation"));
        }
    }

    @Test void dropWaitsAtMostTheLockTimeoutWhenTheTableIsBusy(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection c = pg.connection(); Connection holder = pg.connection()) {
            LocalDate today = LocalDate.now(ZONE);
            try (CallLogDatabase db = open(settings(pg, 1 << 24, false), dir.resolve("spool"))) {
                db.offer(row(today.minusDays(10).atTime(9, 0).atZone(ZONE).toOffsetDateTime()));
                assertTrue(db.awaitShipped(Duration.ofSeconds(20)));
                holder.setAutoCommit(false);
                try (Statement s = holder.createStatement()) { s.execute("LOCK TABLE call_log.invocation IN ACCESS SHARE MODE"); }
                long started = System.nanoTime();
                assertThrows(java.sql.SQLException.class, () -> db.maintain(today.plusDays(60), true));
                assertTrue(System.nanoTime() - started < 10_000_000_000L, "drop should give up after lock_timeout");
                holder.rollback();
                db.maintain(today.plusDays(60), true);
                assertEquals(0, count(c, "SELECT count(*) FROM pg_class WHERE relname = 'invocation_" + today.minusDays(10).toString().replace("-", "") + "'"));
            }
        }
    }
}
