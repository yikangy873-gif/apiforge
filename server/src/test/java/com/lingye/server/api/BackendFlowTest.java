package com.lingye.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.RuleException;
import com.lingye.server.datasource.AuditLog;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.DataSourceService;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.ScriptExecutorTest;
import com.lingye.server.store.Catalog;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class BackendFlowTest {
    private static final String PASSWORD = "fixture-password-not-real";

    @Test
    void dataSourceRoundTripDoesNotLeakPasswordOrSkipRetest(@TempDir Path dir) throws Exception {
        Harness harness = new Harness(dir);
        harness.tester.fail = true;
        DataSourceService.Draft draft = draft("127.0.0.1");
        RuleException failed = assertThrows(RuleException.class, () -> harness.sources.test(null, badPassword(draft), true));
        assertTrue(failed.getMessage().contains("密码认证失败"));
        assertFalse(failed.getMessage().contains(PASSWORD));
        assertFalse(String.valueOf(failed.details).contains(PASSWORD));
        assertTrue(failed.details.get("echo").toString().contains("127.0.0.1"));
        assertFalse(failed.details.get("echo").toString().contains("password="));

        harness.tester.fail = false;
        harness.tester.live = false;
        harness.sources.test(null, draft, true);
        assertFalse(harness.versions.compatible(12));
        assertFalse(harness.versions.compatible(16));
        Map<String, Object> saved = harness.sources.create(draft);
        assertEquals(Boolean.TRUE, saved.get("connected"));
        assertEquals(Boolean.TRUE, saved.get("passwordSet"));
        assertFalse(saved.containsKey("password"));
        String stored = Files.readString(dir.resolve("catalog.json"));
        assertFalse(stored.contains(PASSWORD));
        assertTrue(harness.audit.lines().stream().noneMatch(line -> line.contains(PASSWORD)));

        DataSourceService.Draft renamed = new DataSourceService.Draft("renamed", draft.dbType(), draft.host(), draft.port(), draft.database(), draft.schema(), draft.username(), PASSWORD, draft.options());
        Map<String, Object> renamedView = harness.sources.update(String.valueOf(saved.get("id")), renamed, true);
        assertEquals("renamed", renamedView.get("name"));
        assertEquals(Boolean.TRUE, renamedView.get("connected"));

        DataSourceService.Draft moved = new DataSourceService.Draft("renamed", draft.dbType(), "10.0.0.8", draft.port(), draft.database(), draft.schema(), draft.username(), PASSWORD, draft.options());
        RuleException stale = assertThrows(RuleException.class, () -> harness.sources.update(String.valueOf(saved.get("id")), moved, true));
        assertTrue(stale.getMessage().contains("不能当作已连接"));
        harness.sources.test(String.valueOf(saved.get("id")), moved, true);
        assertEquals(Boolean.TRUE, harness.sources.update(String.valueOf(saved.get("id")), moved, true).get("connected"));

        harness.tester.live = true;
        harness.tester.major = 16;
        harness.sources.test(null, draft, true);
        assertTrue(harness.versions.compatible(16));
        assertFalse(harness.versions.compatible(12));
        assertTrue(harness.sources.compatibility(12).get("reason").toString().contains("不能视为兼容"));
    }

    @Test
    void deleteNamesReferencesAndBlankApiTracksTestPublish(@TempDir Path dir) throws Exception {
        Harness harness = new Harness(dir);
        harness.sources.test(null, draft("127.0.0.1"), true);
        String sourceId = String.valueOf(harness.sources.create(draft("127.0.0.1")).get("id"));
        Map<String, Object> blank = harness.apis.createBlank();
        assertEquals("", blank.get("sql"));
        assertEquals(java.util.List.of(), blank.get("parameters"));
        assertNull(blank.get("outputs"));
        assertEquals("POST", blank.get("method"));
        assertEquals("application/json", blank.get("contentType"));
        assertEquals(Boolean.FALSE, blank.get("tested"));
        String apiId = String.valueOf(blank.get("id"));

        var generated = harness.apis.parametersFromExample("{\"example\":{\"staffId\":424242,\"orderId\":434343,\"nested\":{\"a\":1}}}");
        assertEquals(java.util.List.of("nested"), generated.get("ignored"));
        String sample = com.lingye.server.sql.SqlTextTest.sample();
        Map<String, Object> saved = harness.apis.update(apiId, harness.mapper.readTree("""
                {"name":"恢复","path":"/recovery","method":"POST","datasourceId":"%s","parameters":%s,"example":{"staffId":424242,"orderId":434343},"sql":%s,"timeoutSeconds":9,"maxRows":20,"maxAffectedRows":3}
                """.formatted(sourceId, harness.mapper.writeValueAsString(generated.get("parameters")), harness.mapper.writeValueAsString(sample))));
        assertEquals(sourceId, saved.get("datasourceId"));
        assertFalse(saved.get("sql").toString().contains("424242"));
        assertFalse(String.valueOf(saved.get("parameters")).contains("nested"));
        RuleException early = assertThrows(RuleException.class, () -> harness.apis.publish(apiId));
        assertTrue(early.getMessage().contains("尚未测试通过"));

        harness.session.columns = java.util.List.of("manualrecovery");
        harness.session.rows = java.util.List.of(java.util.List.of("1"));
        harness.session.resultSet = true;
        Map<String, Object> tested = harness.apis.test(apiId, "{\"staffId\":525252,\"orderId\":535353}");
        assertEquals(Boolean.FALSE, tested.get("committed"));
        assertEquals(Boolean.TRUE, tested.get("rolledBack"));
        assertEquals(1, harness.opens.get());
        assertFalse(harness.session.sqls.get(0).contains("424242"));
        assertFalse(harness.session.sqls.get(0).contains("525252"));
        assertTrue(harness.session.sqls.get(0).contains("?::numeric"));
        assertEquals(java.util.List.of(new java.math.BigInteger("525252"), new java.math.BigInteger("535353")), harness.session.params.get(0));
        Map<String, Object> detail = harness.apis.get(apiId);
        assertEquals(Boolean.TRUE, detail.get("tested"));
        assertTrue(detail.get("outputs").toString().contains("manualrecovery"));
        assertFalse(detail.get("outputs").toString().contains("424242"));
        Map<String, Object> published = harness.apis.publish(apiId);
        assertEquals(Boolean.TRUE, published.get("published"));
        assertFalse(published.containsKey("url"));
        assertFalse(published.toString().contains("http"));

        harness.session.sqls.clear();
        harness.session.commitCount = 0;
        Map<String, Object> invoked = harness.apis.invoke(apiId, "{\"staffId\":525252,\"orderId\":535353}");
        assertEquals(Boolean.TRUE, invoked.get("committed"));
        assertEquals(1, harness.session.commitCount);
        assertEquals(2, harness.opens.get());

        RuleException blocked = assertThrows(RuleException.class, () -> harness.sources.delete(sourceId));
        assertTrue(blocked.getMessage().contains("引用"));
        assertTrue(blocked.details.get("references").toString().contains("恢复"));
        assertEquals(1, harness.apis.list().size());
        assertEquals("POST", harness.apis.list().get(0).get("method"));
        assertEquals(Boolean.TRUE, harness.apis.list().get(0).get("tested"));
    }

    @Test
    void rejectsBadJsonTypesGetWritesAndNestedValues(@TempDir Path dir) throws Exception {
        Harness harness = new Harness(dir);
        harness.sources.test(null, draft("127.0.0.1"), true);
        String sourceId = String.valueOf(harness.sources.create(draft("127.0.0.1")).get("id"));
        String apiId = String.valueOf(harness.apis.createBlank().get("id"));
        assertThrows(RuleException.class, () -> harness.apis.update(apiId, harness.mapper.readTree("{\"datasourceIds\":[\"a\", \"b\"]}")));
        RuleException getWrite = assertThrows(RuleException.class, () -> harness.apis.update(apiId, harness.mapper.readTree("""
                {"method":"GET","datasourceId":"%s","sql":"INSERT INTO t (id) VALUES (1)"}
                """.formatted(sourceId))));
        assertTrue(getWrite.getMessage().contains("GET"));
        harness.apis.update(apiId, harness.mapper.readTree("""
                {"name":"q","path":"/q","method":"POST","datasourceId":"%s","parameters":[{"name":"id","type":"integer","required":true}],"sql":"SELECT id FROM t WHERE id = :id"}
                """.formatted(sourceId)));
        RuleException json = assertThrows(RuleException.class, () -> harness.apis.test(apiId, "{"));
        assertEquals("无法按 JSON 解析", json.getMessage());
        RuleException missing = assertThrows(RuleException.class, () -> harness.apis.test(apiId, "{}"));
        assertEquals("id", missing.field);
        assertTrue(missing.getMessage().contains("必填"));
        RuleException type = assertThrows(RuleException.class, () -> harness.apis.test(apiId, "{\"id\":\"abc\"}"));
        assertEquals("id", type.field);
        assertTrue(type.getMessage().contains("类型不符"));
        harness.apis.update(apiId, harness.mapper.readTree("""
                {"parameters":[{"name":"id","type":"string","required":true}]}
                """.formatted()));
        RuleException nested = assertThrows(RuleException.class, () -> harness.apis.test(apiId, "{\"id\":{\"evil\":\"t; drop\"}}"));
        assertTrue(nested.getMessage().contains("嵌套"));
        harness.session.columns = java.util.List.of("id");
        harness.session.rows = java.util.List.of(java.util.List.of("ok"));
        harness.session.resultSet = true;
        harness.apis.test(apiId, "{\"id\":\"x'; drop table t; --\"}");
        assertEquals("SELECT id FROM t WHERE id = ?", harness.session.sqls.get(0).trim().replaceAll("\\s+", " "));
        assertFalse(harness.session.sqls.get(0).contains("drop"));
    }

    @Test
    void legacyApiAcceptsPutAndDeleteMethods(@TempDir Path dir) throws Exception {
        Harness harness = new Harness(dir);
        harness.sources.test(null, draft("127.0.0.1"), true);
        String sourceId = String.valueOf(harness.sources.create(draft("127.0.0.1")).get("id"));
        for (String method : List.of("PUT", "DELETE")) {
            String id = String.valueOf(harness.apis.createBlank().get("id"));
            Map<String, Object> saved = harness.apis.update(id, harness.mapper.readTree("""
                    {"name":"%s","path":"/legacy-%s","method":"%s","datasourceId":"%s","sql":"SELECT 1 AS n"}
                    """.formatted(method.toLowerCase(), method.toLowerCase(), method, sourceId)));
            assertEquals(method, saved.get("method"));
        }
    }

    private static DataSourceService.Draft draft(String host) {
        return new DataSourceService.Draft("main", "PostgreSQL", host, 5432, "app", "public", "lingye", PASSWORD, Map.of());
    }

    private static DataSourceService.Draft badPassword(DataSourceService.Draft draft) {
        return new DataSourceService.Draft(draft.name(), draft.dbType(), draft.host(), draft.port(), draft.database(), draft.schema(), draft.username(), "wrong-" + PASSWORD, draft.options());
    }

    static final class Harness {
        final Catalog catalog = new Catalog();
        final Catalog.FileCatalog files;
        final AuditLog audit = new AuditLog();
        final VersionRegistry versions;
        final FakeTester tester = new FakeTester();
        final DataSourceService sources;
        final ScriptExecutorTest.FakeSession session = new ScriptExecutorTest.FakeSession();
        final AtomicInteger opens = new AtomicInteger();
        final ApiService apis;
        final tools.jackson.databind.ObjectMapper mapper = new tools.jackson.databind.ObjectMapper();

        Harness(Path dir) {
            files = new Catalog.FileCatalog(dir.resolve("catalog.json"));
            versions = new VersionRegistry(dir.resolve("tested-versions.json"));
            sources = new DataSourceService(catalog, files, SecretBox.load(dir), tester, versions, audit);
            apis = new ApiService(catalog, files, sources, source -> {
                opens.incrementAndGet();
                return session;
            });
        }
    }

    static final class FakeTester implements ConnectionTester {
        boolean fail;
        boolean live;
        int major = 16;
        public Probe test(Request request) {
            if (fail) return Probe.fail("密码认证失败");
            return Probe.ok(major + ".1", major, live);
        }
    }
}
