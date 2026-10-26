package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

/** Online capacity migration: the persisted capacity governs every process sharing the store. */
class IdempotencyCapacityTest {
    @TempDir Path dir;
    static final String SCOPE = "POST /orders caller-secret";
    final ObjectMapper json = new ObjectMapper();

    InvocationIdempotency service(IdempotencyLimits settings) {
        return new InvocationIdempotency(new FileInvocationIdempotencyStore(dir.resolve("records"), settings), SecretBox.load(dir.resolve("secrets")), settings);
    }

    static InvocationIdempotencyStore.CapacityLimits capacity(int records, long bytes, int response) {
        return new InvocationIdempotencyStore.CapacityLimits(records, bytes, response);
    }

    InvocationIdempotency.StoredResponse ok(InvocationIdempotency service, String key) {
        return service.execute(SCOPE, key, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok-" + key));
    }

    String code(Runnable action) { return assertThrows(RuleException.class, action::run).resolvedCode(); }

    tools.jackson.databind.JsonNode header() throws Exception {
        return json.readTree(Files.readString(dir.resolve("records/records.jsonl")).lines().findFirst().orElseThrow());
    }

    @Test void raisingCapacityTakesEffectForEveryProcessWithoutRestartOrLosingRecords() throws Exception {
        var old = new IdempotencyLimits(2, 1024 * 1024, 4096, 250);
        var a = service(old); var b = service(old);
        ok(a, "key-0001"); ok(a, "key-0002");
        assertEquals("IDEMPOTENCY_CAPACITY", code(() -> ok(b, "key-0003")));

        assertEquals(capacity(2, 1024 * 1024, 4096), a.reconfigure(capacity(5, 2 * 1024 * 1024, 4096)));
        assertEquals(5, header().path("maxRecords").asInt()); assertEquals(2 * 1024 * 1024, header().path("maxStoredBytes").asLong());
        // b still runs with the old configuration and is admitted under the new stored capacity.
        assertFalse(ok(b, "key-0003").replayed());
        var usage = b.usage();
        assertEquals(5, usage.maxRecords()); assertEquals(3, usage.records());
        assertEquals(capacity(2, 1024 * 1024, 4096), usage.configured());
        // A restart with the old configuration keeps the stored capacity and every protected key.
        var restarted = service(old);
        for (String key : new String[]{"key-0001", "key-0002", "key-0003"}) assertTrue(ok(restarted, key).replayed());
        assertEquals(5, restarted.usage().maxRecords());
        ok(restarted, "key-0004"); ok(restarted, "key-0005");
        assertEquals("IDEMPOTENCY_CAPACITY", code(() -> ok(restarted, "key-0006")));
    }

    @Test void shrinkingIsAllowedOnlyWhileCurrentRecordsFitAndTheResponseCeilingNeverShrinks() throws Exception {
        var limits = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
        var service = service(limits);
        // Large enough that the stored bytes exceed one claim's reservation.
        for (String key : new String[]{"key-0001", "key-0002", "key-0003"})
            service.execute(SCOPE, key, "a", () -> new InvocationIdempotency.StoredResponse(200, "y".repeat(3000)));
        long used = service.usage().storedBytes();
        assertTrue(used > limits.reservationBytes());

        assertEquals("IDEMPOTENCY_CAPACITY_CONFLICT", code(() -> service.reconfigure(capacity(2, 1024 * 1024, 4096))));
        assertEquals("IDEMPOTENCY_CAPACITY_CONFLICT", code(() -> service.reconfigure(capacity(10, used - 1, 4096))));
        assertEquals("IDEMPOTENCY_CAPACITY_CONFLICT", code(() -> service.reconfigure(capacity(10, 1024 * 1024, 4095))));
        assertEquals("IDEMPOTENCY_CAPACITY_INVALID", code(() -> service.reconfigure(capacity(10, limits.reservationBytes() - 1, 4096))));
        assertEquals("IDEMPOTENCY_CAPACITY_INVALID", code(() -> service.reconfigure(capacity(1_000_001, 1024 * 1024, 4096))));
        assertEquals("IDEMPOTENCY_CAPACITY_INVALID", code(() -> service.reconfigure(capacity(10, 1024 * 1024, 16 * 1024 * 1024 + 1))));
        assertEquals(10, header().path("maxRecords").asInt());

        service.reconfigure(capacity(3, used, 4096));
        assertEquals(3, service.usage().maxRecords());
        assertEquals("IDEMPOTENCY_CAPACITY", code(() -> ok(service, "key-0004")));
        for (String key : new String[]{"key-0001", "key-0002", "key-0003"}) assertTrue(ok(service, key).replayed());
    }

    @Test void raisingTheResponseCeilingKeepsOlderClaimsAndRepaysTheirExactReservation() throws Exception {
        var small = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
        var old = service(small);
        assertThrows(RuleException.class, () -> old.execute(SCOPE, "unknown-0001", "a", () -> { throw new IllegalStateException("after effect"); }));
        long createdAt = old.lookup(SCOPE, "unknown-0001").createdAt();

        var large = new IdempotencyLimits(10, 1024 * 1024, 8192, 250);
        assertEquals("IDEMPOTENCY_UNAVAILABLE", code(() -> ok(service(large), "key-before")), "a larger own ceiling waits for the store");
        assertEquals("IDEMPOTENCY_CAPACITY_CONFLICT", code(() -> service(large).reconfigure(capacity(10, 1024 * 1024, 4096))));
        old.reconfigure(capacity(10, 1024 * 1024, 8192));

        var upgraded = service(large);
        assertEquals("unknown", upgraded.lookup(SCOPE, "unknown-0001").state());
        String big = "x".repeat(6000);
        assertEquals(200, upgraded.execute(SCOPE, "big-0001", "a", () -> new InvocationIdempotency.StoredResponse(200, big)).status());
        // A process still configured for 4096 bytes replays the larger stored result.
        assertEquals(big, service(small).execute(SCOPE, "big-0001", "a", () -> null).body());
        assertEquals(2, header().path("count").asInt());

        long before = upgraded.usage().storedBytes();
        assertNull(upgraded.resolveUnknown(SCOPE, "unknown-0001", createdAt, null, createdAt + Duration.ofMinutes(65).toMillis()));
        assertEquals(before - small.reservationBytes(), upgraded.usage().storedBytes());
        assertTrue(ok(upgraded, "key-after").status() == 200);
        assertEquals(IdempotencyLimits.reservationBytes(8192), upgraded.usage().reservationBytes());
    }
}
