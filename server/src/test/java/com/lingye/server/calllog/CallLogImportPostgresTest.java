package com.lingye.server.calllog;

import com.lingye.server.support.IsolatedPostgres;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 旧日志迁移（方案第 9 节）：文件日志、归档与早期数组文件导入日志库，只导正式调用，按主键去重，可重复执行。 */
class CallLogImportPostgresTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final ObjectMapper json = new ObjectMapper();

    private static CallLogDatabaseSettings settings(IsolatedPostgres pg) {
        return new CallLogDatabaseSettings(pg.url(), "lingye", "fixture-password", "call_log", 2, 60, 60, 1L << 30, false,
                3, 7, ZONE, Duration.ofSeconds(2), "importer");
    }

    /** 旧格式记录：没有第 5 节的新字段，客户端只有 clientAddress，行数只有 rowCount。 */
    private static Map<String, Object> legacy(OffsetDateTime at) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("at", at.toString());
        row.put("appId", "app-1"); row.put("appCode", "demo"); row.put("appName", "演示");
        row.put("endpointId", "ep-1"); row.put("endpointName", "查询"); row.put("method", "POST"); row.put("path", "/api/open/demo/q");
        row.put("revisionId", "rev-1"); row.put("revisionNumber", 2);
        row.put("clientAddress", "192.0.2.10");
        row.put("requestParams", Map.of("id", 1));
        row.put("outcome", "success"); row.put("resultCode", "0000"); row.put("httpStatus", 200); row.put("durationMs", 9); row.put("rowCount", 3);
        row.put("errorMessage", null); row.put("errorId", null);
        row.put("test", false);
        row.put("responseBody", Map.of("code", "0000", "rows", List.of(Map.of("a", 1))));
        return row;
    }

    private String journalLine(Map<String, Object> record) throws Exception {
        return json.writeValueAsString(Map.of("token", UUID.randomUUID().toString(), "storedAt", record.get("at"), "record", record));
    }

    @Test void importsFormalCallsOnceAndCanBeRepeated(@TempDir Path dir) throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZONE);
        Path data = Files.createDirectories(dir.resolve("data"));
        var early = legacy(now.minusDays(20));          // 只在早期数组文件里
        var archived = legacy(now.minusDays(10));       // 归档与当前文件都有
        var current = legacy(now.minusHours(2));
        current.put("source", "published"); current.put("requestId", "req-current"); current.put("clientIp", "198.51.100.7");
        current.put("peerAddress", "10.0.0.5"); current.put("returnedRows", 3); current.put("affectedRows", null);
        var test = legacy(now.minusHours(1)); test.put("test", true);
        var incomplete = legacy(now.minusHours(1)); incomplete.remove("revisionId");
        var expired = legacy(now.minusDays(70));
        Files.writeString(data.resolve("open-calls.json"), json.writeValueAsString(List.of(early, archived)));
        Files.createDirectories(data.resolve("open-calls-archive"));
        Files.writeString(data.resolve("open-calls-archive").resolve("a1.jsonl"),
                "{\"format\":\"lingye-call-log\",\"version\":1,\"generation\":\"g1\",\"losses\":{}}\n" + journalLine(archived) + "\n" + journalLine(expired) + "\n");
        Files.writeString(data.resolve("open-calls.jsonl"),
                "{\"format\":\"lingye-call-log\",\"version\":1,\"generation\":\"g2\",\"losses\":{}}\n"
                        + journalLine(archived) + "\n" + journalLine(current) + "\n" + journalLine(test) + "\n" + journalLine(incomplete) + "\n"
                        + "{\"token\":\"half", StandardCharsets.UTF_8);
        byte[] before = Files.readAllBytes(data.resolve("open-calls.jsonl"));

        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg"))) {
            var preview = CallLogImport.run(settings(pg), data, true, Clock.system(ZONE));
            assertEquals(3, preview.files());
            assertEquals(8, preview.read());
            assertEquals(1, preview.unreadable(), "崩溃留下的半行");
            assertEquals(2, preview.duplicates(), "archived 在三个文件里各出现一次");
            assertEquals(2, preview.notFormal());
            assertEquals(1, preview.expired());
            assertEquals(3, preview.imported());
            try (Connection c = pg.connection(); Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT count(*) FROM pg_namespace WHERE nspname = 'call_log'")) {
                r.next();
                assertEquals(0, r.getInt(1), "预演不连日志库、不建表");
            }

            var first = CallLogImport.run(settings(pg), data, false, Clock.system(ZONE));
            assertEquals(3, first.imported(), first.describe());
            var again = CallLogImport.run(settings(pg), data, false, Clock.system(ZONE));
            assertEquals(0, again.imported(), "重复执行不重复写入：" + again.describe());
            assertTrue(again.describe().contains("其余 3 条已在日志库中"), again.describe());

            try (Connection c = pg.connection(); Statement s = c.createStatement()) {
                try (ResultSet r = s.executeQuery("SELECT count(*), count(DISTINCT id) FROM call_log.invocation")) {
                    r.next();
                    assertEquals(3, r.getInt(1));
                    assertEquals(3, r.getInt(2));
                }
                try (ResultSet r = s.executeQuery("SELECT client_ip, peer_address, returned_rows, request_id, channel, server_instance "
                        + "FROM call_log.invocation WHERE id = '" + early.get("id") + "'")) {
                    assertTrue(r.next());
                    assertEquals("192.0.2.10", r.getString(1), "旧 clientAddress 写入 client_ip");
                    assertEquals("192.0.2.10", r.getString(2), "也写入 peer_address");
                    assertEquals(3, r.getInt(3), "旧 rowCount 写入 returned_rows");
                    assertNull(r.getString(4), "缺少的字段保持为空，不推测补值");
                    assertNull(r.getString(5));
                    assertEquals("importer", r.getString(6));
                }
                try (ResultSet r = s.executeQuery("SELECT client_ip, peer_address FROM call_log.invocation WHERE request_id = 'req-current'")) {
                    assertTrue(r.next());
                    assertEquals("198.51.100.7", r.getString(1));
                    assertEquals("10.0.0.5", r.getString(2));
                }
                try (ResultSet r = s.executeQuery("SELECT response_body FROM call_log.payload WHERE id = '" + archived.get("id") + "'")) {
                    assertTrue(r.next());
                    assertEquals(Map.of("code", "0000", "rows", List.of(Map.of("a", 1))), json.readValue(r.getString(1), Map.class));
                }
            }
        }
        assertArrayEquals(before, Files.readAllBytes(data.resolve("open-calls.jsonl")), "导入只读文件");
    }
}
