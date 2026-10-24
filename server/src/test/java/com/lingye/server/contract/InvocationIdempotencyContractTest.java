package com.lingye.server.contract;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class InvocationIdempotencyContractTest {
    final ObjectMapper json = new ObjectMapper();
    final BusinessGroovyContractTest fixture = new BusinessGroovyContractTest();
    static final String PATH = "/api/open/biz/business";

    void publish(Platform p) {
        String app = fixture.createApp(p), source = fixture.createSource(p, "synthetic");
        String id = (String) p.createEndpoint(app, fixture.config(BusinessGroovyContractTest.JDBC_SCRIPT)
                .put("datasourceId", source)).get("id");
        assertEquals("passed", p.testEndpoint(app, id,
                json.readTree("{\"payload\":{\"data\":{\"name\":\"trial\"}}}")).get("outcome"));
        assertEquals(true, p.publish(app, id).get("ok"));
    }

    @Test void sameRequestReplaysAcrossRestartAndDifferentBodyConflicts(@TempDir Path dir) {
        Map<String, Object> headers = Map.of("idempotency-key", "order-0001");
        Object first;
        try (var p = fixture.platform(dir)) {
            publish(p);
            var result = p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}",
                    null, headers, "test", "request-1");
            assertEquals(200, result.status(), result.toString());
            first = result.body();
            var replay = p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}",
                    null, headers, "test", "request-2");
            assertEquals(json.valueToTree(first), json.valueToTree(replay.body()));
            assertEquals(1, fixture.commits.get());
            var conflict = p.openHttp("POST", PATH, "{\"data\":{\"name\":\"different\"}}",
                    null, headers, "test", "request-3");
            assertEquals(409, conflict.status());
            assertEquals(1, fixture.commits.get());
        }
        try (var p = fixture.platform(dir)) {
            var replay = p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}",
                    null, headers, "test", "request-4");
            assertEquals(200, replay.status());
            assertEquals(json.valueToTree(first), json.valueToTree(replay.body()));
            assertEquals(1, fixture.commits.get());
        }
    }

    @Test void functionalHeadersAndQueryCannotSilentlyReuseKey(@TempDir Path dir) {
        try (var p = fixture.platform(dir)) {
            publish(p);
            var headers = Map.<String,Object>of("idempotency-key", "order-0002", "x-business-mode", "a");
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}",
                    "mode=a", headers, "test", "a").status());
            assertEquals(409, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}",
                    "mode=b", headers, "test", "b").status());
            assertEquals(409, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}",
                    "mode=a", Map.of("idempotency-key", "order-0002", "x-business-mode", "b"), "test", "c").status());
            assertEquals(1, fixture.commits.get());
        }
    }

    @Test void existingRequestsWithoutKeyRemainCompatible(@TempDir Path dir) {
        try (var p = fixture.platform(dir)) {
            publish(p);
            for (int i=0; i<2; i++)
                assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"legacy\"}}",
                        null, Map.of(), "test", "legacy-" + i).status());
            assertEquals(2, fixture.commits.get());
        }
        assertFalse(java.nio.file.Files.exists(dir.resolve("invocation-idempotency")));
    }

    @Test void expiredCompletedKeyRunsAgainAfterPurgeAndStatusShowsCapacity(@TempDir Path dir) {
        Map<String, Object> headers = Map.of("idempotency-key", "order-0003");
        try (var p = fixture.platform(dir)) {
            publish(p);
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}", null, headers, "test", "r1").status());
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}", null, headers, "test", "r2").status());
            assertEquals(1, fixture.commits.get());
            var status = p.idempotencyStatus();
            assertEquals(true, status.get("initialized"));
            assertEquals(24, status.get("retentionHours"));
            assertEquals(1, status.get("records"));
            assertEquals(0, status.get("unknownRecords"));
            var key = p.invocationStatus(json.valueToTree(Map.of("method", "POST", "path", PATH, "key", "order-0003")), headers);
            assertEquals((Long) key.get("completedAt") + 24L * 3_600_000, key.get("expiresAt"));

            assertEquals(0, p.purgeExpiredIdempotency(System.currentTimeMillis()));
            assertEquals(1, p.purgeExpiredIdempotency(System.currentTimeMillis() + 25L * 3_600_000));
            assertEquals("not_found", p.invocationStatus(json.valueToTree(Map.of("method", "POST", "path", PATH, "key", "order-0003")), headers).get("state"));
            assertEquals(0, p.idempotencyStatus().get("records"));
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}", null, headers, "test", "r3").status());
            assertEquals(2, fixture.commits.get(), "an expired key is a new request");
            assertEquals(1, p.idempotencyStatus().get("records"));
        }
    }

    @Test void statusAndPurgeWithoutKeyedCallsNeverCreateTheStore(@TempDir Path dir) {
        try (var p = fixture.platform(dir)) {
            publish(p);
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"legacy\"}}", null, Map.of(), "test", "legacy").status());
            var status = p.idempotencyStatus();
            assertEquals(false, status.get("initialized"));
            assertEquals(24, status.get("retentionHours"));
            assertFalse(status.containsKey("records"));
            assertEquals(0, p.purgeExpiredIdempotency(System.currentTimeMillis() + 25L * 3_600_000));
        }
        assertFalse(java.nio.file.Files.exists(dir.resolve("invocation-idempotency")));
    }

    @Test void requiredKeysRejectBeforeBusinessAndCredentialsKeepSeparateScopes(@TempDir Path dir) {
        System.setProperty("lingye.idempotency.requireWriteKey", "true");
        try (var p = fixture.platform(dir)) {
            publish(p);
            assertEquals(400, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"legacy\"}}",
                    null, Map.of(), "test", "missing").status());
            assertEquals(0, fixture.commits.get());
            for (String credential : java.util.List.of("Bearer a", "Bearer b"))
                assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"scoped\"}}",
                        null, Map.of("idempotency-key", "scope-0001", "authorization", credential),
                        "test", "scoped").status());
            assertEquals(2, fixture.commits.get());
        } finally { System.clearProperty("lingye.idempotency.requireWriteKey"); }
    }
}
