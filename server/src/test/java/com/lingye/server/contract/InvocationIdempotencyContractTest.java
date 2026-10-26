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

    /** Leaves an unknown claim for the route exactly as a crash after the business effect would. */
    long leaveUnknown(Platform p, String body, Map<String, Object> headers) {
        var identity = com.lingye.server.http.InvocationRequestIdentity.prepare("POST", PATH, body, null, headers, false);
        assertThrows(com.lingye.server.RuleException.class, () -> p.invocation.invocationIdempotency().execute(identity.scope(), identity.key(), identity.fingerprint(),
                () -> { throw new IllegalStateException("crashed after the business effect"); }));
        var status = p.invocationStatus(json.valueToTree(Map.of("method", "POST", "path", PATH, "key", identity.key())), headers);
        assertEquals("unknown", status.get("state"));
        return (Long) status.get("createdAt");
    }

    Map<String, Object> resolve(Platform p, String key, long createdAt, String resolution, Map<String, Object> headers, long now) {
        return p.resolveInvocation(json.valueToTree(Map.of("method", "POST", "path", PATH, "key", key, "createdAt", createdAt, "resolution", resolution)), headers, now);
    }

    @Test void operatorResolvesUnknownCallsSoTheKeyRunsAgainOrReplaysTheExecutedMarker(@TempDir Path dir) {
        String body = "{\"data\":{\"name\":\"first\"}}";
        Map<String, Object> lost = Map.of("idempotency-key", "order-lost-01", "authorization", "Bearer caller");
        Map<String, Object> done = Map.of("idempotency-key", "order-done-01", "authorization", "Bearer caller");
        try (var p = fixture.platform(dir)) {
            publish(p);
            long lostAt = leaveUnknown(p, body, lost), doneAt = leaveUnknown(p, body, done);
            assertEquals(409, p.openHttp("POST", PATH, body, null, lost, "test", "r1").status());
            assertEquals(2, p.idempotencyStatus().get("unknownRecords"));
            long later = Math.max(lostAt, doneAt) + 65 * 60_000L;

            var early = assertThrows(com.lingye.server.RuleException.class, () -> resolve(p, "order-lost-01", lostAt, "not_executed", lost, lostAt + 60_000));
            assertEquals("IDEMPOTENCY_RESOLVE_TOO_EARLY", early.resolvedCode());
            // Another caller's credentials address another scope.
            var foreign = assertThrows(com.lingye.server.RuleException.class, () -> resolve(p, "order-lost-01", lostAt, "not_executed",
                    Map.of("authorization", "Bearer other"), later));
            assertEquals("IDEMPOTENCY_NOT_FOUND", foreign.resolvedCode());
            assertThrows(com.lingye.server.RuleException.class, () -> resolve(p, "order-lost-01", lostAt, "maybe", lost, later));

            var released = resolve(p, "order-lost-01", lostAt, "not_executed", lost, later);
            assertEquals("not_found", released.get("state"));
            var settled = resolve(p, "order-done-01", doneAt, "executed", done, later);
            assertEquals("completed", settled.get("state")); assertEquals(409, settled.get("httpStatus"));
            assertEquals(0, p.idempotencyStatus().get("unknownRecords"));

            assertEquals(200, p.openHttp("POST", PATH, body, null, lost, "test", "r2").status());
            assertEquals(1, fixture.commits.get(), "a key confirmed as not executed runs again");
            var marker = p.openHttp("POST", PATH, body, null, done, "test", "r3");
            assertEquals(409, marker.status());
            var shell = json.valueToTree(marker.body());
            assertEquals("IDEMPOTENCY_RESOLVED_EXECUTED", shell.path("code").asString(), shell.toString());
            assertEquals(1, fixture.commits.get(), "a key confirmed as executed never runs again");
        }
    }

    @Test void capacityIsRaisedOnlineAndStatusShowsStoredAndConfiguredValues(@TempDir Path dir) {
        Map<String, Object> headers = Map.of("idempotency-key", "order-cap-01");
        try (var p = fixture.platform(dir)) {
            publish(p);
            var uninitialized = assertThrows(com.lingye.server.RuleException.class, () -> p.reconfigureIdempotency(json.valueToTree(
                    Map.of("maxRecords", 20000, "maxStoredBytes", 512L * 1024 * 1024, "maxResponseBytes", 4 * 1024 * 1024))));
            assertEquals("IDEMPOTENCY_NOT_INITIALIZED", uninitialized.resolvedCode());
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}", null, headers, "test", "r1").status());
            var before = p.idempotencyStatus();
            assertEquals(true, before.get("configMatchesStore")); assertEquals(true, before.get("keyedCallsAccepted"));
            int response = (Integer) before.get("maxResponseBytes");
            assertThrows(com.lingye.server.RuleException.class, () -> p.reconfigureIdempotency(json.valueToTree(Map.of("maxRecords", "many"))));
            var shrinkResponse = assertThrows(com.lingye.server.RuleException.class, () -> p.reconfigureIdempotency(json.valueToTree(
                    Map.of("maxRecords", 20000, "maxStoredBytes", 512L * 1024 * 1024, "maxResponseBytes", response - 1))));
            assertEquals("IDEMPOTENCY_CAPACITY_CONFLICT", shrinkResponse.resolvedCode());

            var after = p.reconfigureIdempotency(json.valueToTree(Map.of("maxRecords", 20000, "maxStoredBytes", 512L * 1024 * 1024, "maxResponseBytes", response)));
            assertEquals(20000, after.get("maxRecords")); assertEquals(512L * 1024 * 1024, after.get("maxStoredBytes"));
            assertEquals(false, after.get("configMatchesStore")); assertEquals(true, after.get("keyedCallsAccepted"));
            assertEquals(before.get("maxRecords"), ((Map<?, ?>) after.get("previous")).get("maxRecords"));
            assertEquals(before.get("maxRecords"), ((Map<?, ?>) after.get("configured")).get("maxRecords"));
            assertEquals(1, after.get("records"));
            assertEquals(200, p.openHttp("POST", PATH, "{\"data\":{\"name\":\"first\"}}", null, headers, "test", "r2").status());
            assertEquals(1, fixture.commits.get());
        }
        // A restart with the old environment keeps the stored capacity.
        try (var p = fixture.platform(dir)) {
            assertEquals(20000, p.idempotencyStatus().get("maxRecords"));
        }
    }
}
