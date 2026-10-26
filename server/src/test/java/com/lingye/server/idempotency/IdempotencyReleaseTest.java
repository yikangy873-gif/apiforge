package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class IdempotencyReleaseTest {
    @TempDir Path dir;
    final IdempotencyLimits limits = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
    static final String SCOPE = "POST /orders caller-secret";
    static final String KEY = "order-key-1234";
    private final ObjectMapper json = new ObjectMapper();

    InvocationIdempotency service(IdempotencyLimits settings) {
        return new InvocationIdempotency(new FileInvocationIdempotencyStore(dir.resolve("records"), settings), SecretBox.load(dir.resolve("secrets")), settings);
    }

    @Test void rejectionBeforeExecutionReturnsCapacityAndRunsAgain() throws Exception {
        var settings = new IdempotencyLimits(1, 1024 * 1024, 4096, 250);
        var calls = new AtomicInteger();
        var first = service(settings).execute(SCOPE, KEY, "same", attempt -> {
            calls.incrementAndGet();
            assertFalse(attempt.started());
            return new InvocationIdempotency.StoredResponse(400, "{\"code\":\"VALIDATION\"}");
        });
        assertEquals(400, first.status());
        assertFalse(first.replayed());
        assertNull(service(settings).lookup(SCOPE, KEY));
        var header = json.readTree(Files.readString(dir.resolve("records/records.jsonl")).lines().findFirst().orElseThrow());
        assertEquals(0, header.path("count").asInt());
        assertEquals(0, header.path("reservedBytes").asLong());
        var again = service(settings).execute(SCOPE, KEY, "same", attempt -> {
            calls.incrementAndGet();
            attempt.markStarted();
            return new InvocationIdempotency.StoredResponse(200, "ok");
        });
        assertEquals("ok", again.body());
        assertEquals(2, calls.get());
        assertTrue(service(settings).execute(SCOPE, KEY, "same", attempt -> { fail("completed key must replay"); return null; }).replayed());
    }

    @Test void successWithoutMarkerIsStillDurable() {
        var first = service(limits).execute(SCOPE, KEY, "same", attempt -> new InvocationIdempotency.StoredResponse(200, "ok"));
        assertFalse(first.replayed());
        assertTrue(service(limits).execute(SCOPE, KEY, "same", attempt -> { fail("must replay"); return null; }).replayed());
    }

    @Test void startedErrorIsReplayed() {
        var calls = new AtomicInteger();
        var first = service(limits).execute(SCOPE, KEY, "same", attempt -> {
            calls.incrementAndGet();
            attempt.markStarted();
            return new InvocationIdempotency.StoredResponse(422, "business");
        });
        assertFalse(first.replayed());
        var replay = service(limits).execute(SCOPE, KEY, "same", attempt -> {
            calls.incrementAndGet();
            return new InvocationIdempotency.StoredResponse(200, "should-not-run");
        });
        assertTrue(replay.replayed());
        assertEquals(422, replay.status());
        assertEquals("business", replay.body());
        assertEquals(1, calls.get());
    }

    @Test void peerSeesUnknownUntilThePreExecutionClaimIsReleased() throws Exception {
        var first = service(limits);
        var second = service(limits);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var execution = executor.submit(() -> first.execute(SCOPE, KEY, "same", attempt -> {
                calls.incrementAndGet();
                started.countDown();
                try { assertTrue(finish.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { throw new RuntimeException(error); }
                return new InvocationIdempotency.StoredResponse(404, "missing");
            }));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            try {
                var rejection = executor.submit(() -> assertThrows(RuleException.class, () -> second.execute(SCOPE, KEY, "same", attempt -> {
                    calls.incrementAndGet();
                    return new InvocationIdempotency.StoredResponse(200, "overlap");
                })));
                assertEquals("IDEMPOTENCY_UNKNOWN", rejection.get(2, TimeUnit.SECONDS).resolvedCode());
                assertEquals("unknown", second.lookup(SCOPE, KEY).state());
            } finally { finish.countDown(); }
            assertEquals(404, execution.get(3, TimeUnit.SECONDS).status());
        }
        assertEquals(1, calls.get());
        assertNull(service(limits).lookup(SCOPE, KEY));
        var later = service(limits).execute(SCOPE, KEY, "same", attempt -> {
            calls.incrementAndGet();
            attempt.markStarted();
            return new InvocationIdempotency.StoredResponse(200, "later");
        });
        assertEquals("later", later.body());
        assertEquals(2, calls.get());
    }

    @Test void releaseRejectsForeignOwnerAndCompletedRecord() {
        var store = new FileInvocationIdempotencyStore(dir.resolve("records"), limits);
        var open = store.claim(InvocationIdempotency.hash(SCOPE), InvocationIdempotency.hash(KEY), InvocationIdempotency.hash("fp"));
        var foreign = assertThrows(RuleException.class, () -> store.release(open.entry().scopeHash(), open.entry().keyHash(), UUID.randomUUID().toString()));
        assertEquals("IDEMPOTENCY_UNAVAILABLE", foreign.resolvedCode());
        var still = store.lookup(open.entry().scopeHash(), open.entry().keyHash());
        assertEquals("unknown", still.state());
        assertEquals(open.entry().owner(), still.owner());
        new InvocationIdempotency(store, SecretBox.load(dir.resolve("secrets")), limits)
                .execute(SCOPE + "-done", KEY, "fp", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        var done = store.lookup(InvocationIdempotency.hash(SCOPE + "-done"), InvocationIdempotency.hash(KEY));
        var completed = assertThrows(RuleException.class, () -> store.release(done.scopeHash(), done.keyHash(), done.owner()));
        assertEquals("IDEMPOTENCY_UNAVAILABLE", completed.resolvedCode());
        assertEquals("completed", store.lookup(done.scopeHash(), done.keyHash()).state());
        assertNotNull(store.lookup(done.scopeHash(), done.keyHash()).responseCipher());
    }

    @Test void failedReleaseKeepsUnknownAndDoesNotReturnTheRejection() {
        var backing = new FileInvocationIdempotencyStore(dir.resolve("records"), limits);
        InvocationIdempotencyStore failure = new InvocationIdempotencyStore() {
            public Claim claim(String scope, String key, String fingerprint) { return backing.claim(scope, key, fingerprint); }
            public Entry lookup(String scope, String key) { return backing.lookup(scope, key); }
            public void complete(String scope, String key, String owner, int status, String cipher) { backing.complete(scope, key, owner, status, cipher); }
            public void release(String scope, String key, String owner) { throw new IllegalStateException("disk"); }
            public int purgeCompleted(long completedBefore, int limit) { return backing.purgeCompleted(completedBefore, limit); }
            public Usage usage() { return backing.usage(); }
            public Resolution resolveUnknown(String scope, String key, long createdAt, int status, String cipher) { return backing.resolveUnknown(scope, key, createdAt, status, cipher); }
            public CapacityLimits reconfigure(CapacityLimits next) { return backing.reconfigure(next); }
        };
        var service = new InvocationIdempotency(failure, SecretBox.load(dir.resolve("secrets")), limits);
        var error = assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "fp", attempt -> new InvocationIdempotency.StoredResponse(503, "busy")));
        assertEquals("IDEMPOTENCY_UNKNOWN", error.resolvedCode());
        assertEquals("unknown", backing.lookup(InvocationIdempotency.hash(SCOPE), InvocationIdempotency.hash(KEY)).state());
    }

    @Test void lockTimeoutDuringReleaseKeepsUnknown() throws Exception {
        var service = service(limits);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var task = executor.submit(() -> assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "fp", attempt -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { throw new RuntimeException(error); }
                return new InvocationIdempotency.StoredResponse(404, "missing");
            })).resolvedCode());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            try (var channel = FileChannel.open(dir.resolve("records/records.lock"), StandardOpenOption.WRITE); var lock = channel.lock()) {
                release.countDown();
                assertEquals("IDEMPOTENCY_UNKNOWN", task.get(3, TimeUnit.SECONDS));
            }
        }
        assertEquals("unknown", service.lookup(SCOPE, KEY).state());
    }
}
