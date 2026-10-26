package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class InvocationIdempotencyTest {
    @TempDir Path dir;
    final IdempotencyLimits limits = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
    static final String SCOPE = "POST /orders caller-secret";
    static final String KEY = "order-key-1234";

    InvocationIdempotency service(IdempotencyLimits settings) {
        return new InvocationIdempotency(new FileInvocationIdempotencyStore(dir.resolve("records"), settings), SecretBox.load(dir.resolve("secrets")), settings);
    }

    @Test void completedResponseSurvivesRestartWithoutPlaintextSecrets() throws Exception {
        var first = service(limits);
        var response = first.execute(SCOPE, KEY, "request-sensitive", () -> new InvocationIdempotency.StoredResponse(201, "{\"secret\":\"response-sensitive\"}"));
        assertFalse(response.replayed());
        var replay = service(limits).execute(SCOPE, KEY, "request-sensitive", () -> { fail("must not execute a completed key"); return null; });
        assertTrue(replay.replayed());
        assertEquals(response.status(), replay.status());
        assertEquals(response.body(), replay.body());
        var status = first.lookup(SCOPE, KEY);
        assertEquals("completed", status.state());
        assertEquals(201, status.status());
        assertNotNull(status.completedAt());
        try (var files = Files.list(dir.resolve("records"))) {
            for (Path path : files.toList()) {
                String persisted = Files.readString(path);
                for (String secret : new String[]{"caller-secret", KEY, "request-sensitive", "response-sensitive"}) assertFalse(persisted.contains(secret), path.toString());
            }
        }
    }

    @Test void independentInstancesAdmitOnlyOneAttemptAndNeverWaitForBusinessWork() throws Exception {
        var first = service(limits); var second = service(limits);
        var started = new CountDownLatch(1); var finish = new CountDownLatch(1);
        var effects = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var execution = executor.submit(() -> first.execute(SCOPE, KEY, "same", () -> {
                effects.incrementAndGet(); started.countDown();
                try { assertTrue(finish.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
                return new InvocationIdempotency.StoredResponse(200, "ok");
            }));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            try {
                var rejection = executor.submit(() -> assertThrows(RuleException.class, () -> second.execute(SCOPE, KEY, "same", () -> { effects.incrementAndGet(); return null; })));
                assertEquals("IDEMPOTENCY_UNKNOWN", rejection.get(2, TimeUnit.SECONDS).resolvedCode());
                assertEquals("unknown", second.lookup(SCOPE, KEY).state());
            } finally { finish.countDown(); }
            assertEquals("ok", execution.get(3, TimeUnit.SECONDS).body());
        }
        assertEquals(1, effects.get());
    }

    @Test void changedFingerprintConflictsWhileCallerAndRouteScopesRemainIndependent() {
        var service = service(limits); var effects = new AtomicInteger();
        service.execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "first"));
        var error = assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "b", () -> { effects.incrementAndGet(); return null; }));
        assertEquals(409, error.status); assertEquals("IDEMPOTENCY_CONFLICT", error.resolvedCode());
        assertEquals("independent", service.execute(SCOPE + "2", KEY, "b", () -> new InvocationIdempotency.StoredResponse(202, "independent")).body());
        assertEquals(0, effects.get());
    }

    @Test void supplierFailureLeavesDurableUnknownAcrossRestart() {
        var first = service(limits);
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> first.execute(SCOPE, KEY, "a", () -> { throw new IllegalStateException("after effect"); })).resolvedCode());
        var second = service(limits);
        assertEquals("unknown", second.lookup(SCOPE, KEY).state());
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> second.execute(SCOPE, KEY, "a", () -> { fail("unknown cannot be retried"); return null; })).resolvedCode());
    }

    @Test void capacityIsPersistedAndRejectedBeforeSupplierButExistingResultStillReplays() {
        var settings = new IdempotencyLimits(1, 1024 * 1024, 4096, 250);
        service(settings).execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        var second = service(settings);
        var error = assertThrows(RuleException.class, () -> second.execute(SCOPE, KEY + "2", "a", () -> { fail("capacity must precede effects"); return null; }));
        assertEquals("IDEMPOTENCY_CAPACITY", error.resolvedCode()); assertEquals(429, error.status);
        assertTrue(second.execute(SCOPE, KEY, "a", () -> null).replayed());
    }

    @Test void byteReservationIsRejectedBeforeExecutingEvenForSmallActualResponse() {
        var settings = new IdempotencyLimits(10, 1024, 4096, 250);
        var error = assertThrows(RuleException.class, () -> service(settings).execute(SCOPE, KEY, "a", () -> { fail("insufficient reserved bytes"); return null; }));
        assertEquals("IDEMPOTENCY_CAPACITY", error.resolvedCode());
    }

    @Test void malformedKeyAndOversizedResponseCannotEnableRepeatExecution() {
        var first = service(limits);
        for (String key : new String[]{"", "short", "spaces are bad", "a".repeat(129), "éééééééé"})
            assertEquals(400, assertThrows(RuleException.class, () -> first.execute(SCOPE, key, "a", () -> { fail(); return null; })).status);
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> first.execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "é".repeat(4096)))).resolvedCode());
        assertEquals("unknown", service(limits).lookup(SCOPE, KEY).state());
    }

    @Test void corruptOrMissingPersistentStateFailsClosed() throws Exception {
        service(limits).execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        Path snapshot = dir.resolve("records/records.jsonl");
        Files.writeString(snapshot, "{\"version\":1}\n");
        assertThrows(RuleException.class, () -> service(limits).execute(SCOPE, KEY, "a", () -> { fail("corrupt state cannot reset claims"); return null; }));
        Files.delete(snapshot);
        assertThrows(RuleException.class, () -> service(limits).execute(SCOPE, KEY, "a", () -> { fail("missing state cannot reset claims"); return null; }));
    }

    @Test void failedCompletionKeepsDurableClaimAndNeverReturnsUnrecordedSuccess() {
        var backing = new FileInvocationIdempotencyStore(dir.resolve("records"), limits);
        InvocationIdempotencyStore failure = new InvocationIdempotencyStore() {
            public Claim claim(String scope, String key, String fingerprint) { return backing.claim(scope, key, fingerprint); }
            public Entry lookup(String scope, String key) { return backing.lookup(scope, key); }
            public void complete(String scope, String key, String owner, int status, String cipher) { throw new IllegalStateException("disk failed"); }
            public void release(String scope, String key, String owner) { backing.release(scope, key, owner); }
            public int purgeCompleted(long completedBefore, int limit) { return backing.purgeCompleted(completedBefore, limit); }
            public Usage usage() { return backing.usage(); }
            public Resolution resolveUnknown(String scope, String key, long createdAt, int status, String cipher) { return backing.resolveUnknown(scope, key, createdAt, status, cipher); }
            public CapacityLimits reconfigure(CapacityLimits next) { return backing.reconfigure(next); }
        };
        var service = new InvocationIdempotency(failure, SecretBox.load(dir.resolve("secrets")), limits);
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "effect happened"))).resolvedCode());
        assertEquals("unknown", service(limits).lookup(SCOPE, KEY).state());
    }

    @Test void abruptProcessExitLeavesUnknownAndProtectsTheKey() throws Exception {
        service(limits);
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), InvocationIdempotencyTest.class.getName(), dir.toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
            assertEquals("unknown", service(limits).lookup(SCOPE, KEY).state());
            assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> service(limits).execute(SCOPE, KEY, "crash", () -> { fail(); return null; })).resolvedCode());
        } finally { if (process.isAlive()) process.destroyForcibly().waitFor(); }
    }

    public static void main(String[] args) {
        var directory = Path.of(args[0]);
        var limits = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
        var service = new InvocationIdempotency(new FileInvocationIdempotencyStore(directory.resolve("records"), limits), SecretBox.load(directory.resolve("secrets")), limits);
        service.execute(SCOPE, KEY, "crash", () -> { Runtime.getRuntime().halt(0); return null; });
        throw new AssertionError("halt did not terminate");
    }

    @Test void heldFileLockTimesOutBeforeAnyBusinessExecution() throws Exception {
        var service = service(limits);
        try (var channel = FileChannel.open(dir.resolve("records/records.lock"), StandardOpenOption.WRITE); var lock = channel.lock()) {
            long start = System.nanoTime();
            assertEquals(503, assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "a", () -> { fail(); return null; })).status);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1500);
        }
        assertNull(service.lookup(SCOPE, KEY));
    }

    @Test void completionReplacesWorstCaseReservationWithActualEncryptedBytes() throws Exception {
        var settings = new IdempotencyLimits(10, 11000, 4096, 250);
        var first = service(settings); var second = service(settings);
        var entered = new CountDownLatch(1); var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var active = executor.submit(() -> first.execute(SCOPE, KEY, "a", () -> {
                entered.countDown();
                try { assertTrue(finish.await(5, TimeUnit.SECONDS)); } catch (InterruptedException error) { throw new RuntimeException(error); }
                return new InvocationIdempotency.StoredResponse(200, "ok");
            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try { assertEquals("IDEMPOTENCY_CAPACITY", assertThrows(RuleException.class, () -> second.execute(SCOPE, KEY + "2", "a", () -> { fail(); return null; })).resolvedCode()); }
            finally { finish.countDown(); }
            active.get(3, TimeUnit.SECONDS);
        }
        assertEquals("ok2", service(settings).execute(SCOPE, KEY + "2", "a", () -> new InvocationIdempotency.StoredResponse(200, "ok2")).body());
    }

    @Test void changedCapacityConfigurationKeepsStoredCapacityInsteadOfResettingRecords() {
        service(limits).execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        var larger = service(new IdempotencyLimits(11, 2 * 1024 * 1024, 4096, 250));
        assertTrue(larger.execute(SCOPE, KEY, "a", () -> null).replayed());
        var usage = larger.usage();
        assertEquals(10, usage.maxRecords()); assertEquals(1024 * 1024, usage.maxStoredBytes());
        assertEquals(new InvocationIdempotencyStore.CapacityLimits(11, 2 * 1024 * 1024, 4096), usage.configured());
        // A process whose own response ceiling exceeds the stored one refuses new keys before any business execution.
        var bigger = service(new IdempotencyLimits(10, 1024 * 1024, 8192, 250));
        assertEquals("IDEMPOTENCY_UNAVAILABLE", assertThrows(RuleException.class, () -> bigger.execute(SCOPE, KEY + "2", "a", () -> { fail(); return null; })).resolvedCode());
        assertTrue(bigger.execute(SCOPE, KEY, "a", () -> null).replayed());
        assertNull(bigger.lookup(SCOPE, KEY + "2"));
    }

    @Test void truncatedCompletedSnapshotNeverLosesTheProtection() throws Exception {
        service(limits).execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        Path snapshot = dir.resolve("records/records.jsonl");
        byte[] bytes = Files.readAllBytes(snapshot);
        Files.write(snapshot, java.util.Arrays.copyOf(bytes, bytes.length - 72));
        assertThrows(RuleException.class, () -> service(limits));
    }

    @Test void configurationIntegerOverflowCannotSilentlyWrapToValidCapacity() {
        String name = "lingye.idempotency.maxRecords";
        String before = System.getProperty(name);
        try {
            System.setProperty(name, "4294967306");
            assertThrows(IllegalArgumentException.class, IdempotencyLimits::configured);
        } finally { if (before == null) System.clearProperty(name); else System.setProperty(name, before); }
    }

    @Test void wrongEncryptionKeyCannotReplayOrReexecuteCompletedBusinessWork() {
        service(limits).execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "secret"));
        var wrong = new InvocationIdempotency(new FileInvocationIdempotencyStore(dir.resolve("records"), limits), SecretBox.load(dir.resolve("other-secrets")), limits);
        assertEquals("IDEMPOTENCY_UNAVAILABLE", assertThrows(RuleException.class, () -> wrong.execute(SCOPE, KEY, "a", () -> { fail(); return null; })).resolvedCode());
        assertEquals("completed", wrong.lookup(SCOPE, KEY).state());
    }
}
