package com.lingye.server.contract;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class CatalogCodecTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void snapshotRoundTripKeepsEveryFieldAndUnknownExtensions() throws Exception {
        ObjectNode stored = (ObjectNode) json.readTree("""
                {"revisionId":"r1","revisionNumber":3,"stamp":"s","method":"PUT","path":"/p","pathMode":"custom","successHttpStatus":201,
                 "transport":"both","contentType":"application/json","datasourceId":"ds","sql":"SELECT 1","params":[],
                 "timeoutSec":9,"maxReturnRows":10,"maxAffectedRows":2,"responseScript":"return 1","responseEncoding":"structured",
                 "responseShape":"object","responseTemplate":"{}","successCode":"OK","successMessage":"好","failureCode":"E",
                 "failureMessage":"坏","jsonExample":"{}","mode":"script","workflow":null,"responseMapping":null,"frozenWorkflow":null,"futureField":{"kept":true},
                 "frozenSource":{"id":"ds","configVersion":4}}""");
        Platform.PublishedSnapshot snap = CatalogCodec.readSnapshot(stored);
        assertEquals("both", snap.transport);
        assertEquals(201, snap.successHttpStatus);
        assertEquals(3L, snap.revisionNumber);
        // 经 JSON 文本再解析，避免 Long/Int 等节点类型差异影响比较；落库形态就是 JSON 文本。
        JsonNode written = json.readTree(json.writeValueAsString(CatalogCodec.writeSnapshot(snap, json)));
        // 脚本模式也总是写出 workflow/responseMapping/frozenWorkflow（为 null），这里用规范化后的输入比较。
        assertEquals(stored, written, "读写往返必须逐字段一致，未知字段原样保留");
    }

    @Test void missingOrInvalidStoredFieldsUseDocumentedDefaults() throws Exception {
        JsonNode old = json.readTree("{\"revisionId\":\"r0\",\"responseShape\":\"table\",\"successCode\":\"  \",\"revisionNumber\":-1}");
        Platform.PublishedSnapshot snap = CatalogCodec.readSnapshot(old);
        assertEquals("POST", snap.method);
        assertEquals("rows", snap.responseShape);
        assertEquals("0000", snap.successCode);
        assertEquals("https", snap.transport);
        assertEquals(EndpointRoutePolicy.PREFIXED, snap.pathMode);
        assertEquals(200, snap.successHttpStatus);
        assertNull(snap.revisionNumber);
        assertNull(CatalogCodec.validRevisionNumber(CatalogCodec.MAX_SAFE_REVISION + 1));
    }

    @Test void appsAndSourcesRoundTrip() throws Exception {
        ArrayNode apps = json.createArrayNode();
        Platform.App app = new Platform.App("a", "应用", "code", "t1", "t2");
        app.rowVersion = 5;
        CatalogCodec.writeApp(apps, app);
        Platform.App read = CatalogCodec.readApp(apps.get(0));
        assertEquals(List.of("a", "应用", "code", "t1", "t2", 5L), List.of(read.id, read.name, read.code, read.createdAt, read.updatedAt, read.rowVersion));

        ArrayNode sources = json.createArrayNode();
        Platform.Source source = new Platform.Source("s", "pg", "postgresql", "h", 5432, "db", "public", "u", "", "stale", null, "t1", "t2");
        source.passwordCipher = "cipher";
        source.configVersion = 3;
        source.rowVersion = 7;
        source.forceStale = true;
        source.invalidatedAt = java.time.Instant.parse("2026-10-21T00:00:00Z");
        CatalogCodec.writeSource(sources, source);
        Platform.Source back = DatasourceRules.fromNode(sources.get(0));
        assertEquals(List.of("s", "cipher", 3L, 7L, true, "stale"), List.of(back.id, back.passwordCipher, back.configVersion, back.rowVersion, back.forceStale, back.status));
        assertEquals(source.invalidatedAt, back.invalidatedAt);
        assertNull(back.connectedAt);
    }
}
