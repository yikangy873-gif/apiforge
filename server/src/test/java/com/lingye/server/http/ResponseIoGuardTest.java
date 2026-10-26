package com.lingye.server.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ResponseIoGuardTest {
    @Test void closedUnarmedScopeCannotArmOrAcquireCapacity() throws Exception {
        try (var guard = guard(1000, 1)) {
            var closed = guard.scope(() -> fail("A finished scope cannot abort"));
            closed.close();
            assertThrows(IOException.class, closed::armWrite);
            assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
        }
    }

    @Test void outputCannotResurrectAClosedUnarmedScope() throws Exception {
        try (var guard = guard(1000, 1)) {
            var closed = guard.scope(() -> fail("A finished scope cannot abort"));
            var output = closed.output(new ByteArrayOutputStream());
            closed.close();
            assertThrows(IOException.class, () -> output.write(1));
            assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
        }
    }

    @Test void completedResponsesCancelTheirTimersAndReturnCapacity() throws Exception {
        try (var guard = guard(1000, 1)) {
            try (var first = guard.scope(() -> fail("A completed write cannot abort"))) {
                first.armWrite();
                try (var excess = guard.scope(() -> {})) { assertThrows(IOException.class, excess::armWrite); }
                assertEquals(1, guard.activeCount());
            }
            try (var next = guard.scope(() -> {})) { next.armWrite(); }
            assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
        }
    }

    @Test void rejectedBodyDiscardUsesAnExactByteBoundAndOnlyOneRegistration() throws Exception {
        try (var guard = new ResponseIoGuard(new ResponseIoGuard.Settings(1000, 250, 7, 1));
             var scope = guard.scope(() -> fail("A finite in-memory discard must not expire"))) {
            scope.armWrite();
            var input = new java.io.ByteArrayInputStream(new byte[100]);
            guard.discardRejectedBody(input, scope);
            assertEquals(93, input.available());
            assertEquals(1, guard.activeCount()); assertEquals(1, guard.queuedTimeouts());
        }
    }

    @Test void unarmedBusinessWorkHasNoTimerAndStopDoesNotInterruptIt() throws Exception {
        var guard = guard(10, 1);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        try (var owners = Executors.newSingleThreadExecutor()) {
            var work = owners.submit(() -> {
                try (var scope = guard.scope(() -> fail("Business work has not started response I/O"))) {
                    entered.countDown();
                    try { release.await(); }
                    catch (InterruptedException error) { interrupted.set(true); }
                }
            });
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS)); Thread.sleep(30);
                assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
                guard.close(); assertFalse(work.isDone()); assertFalse(interrupted.get());
            } finally { release.countDown(); guard.close(); }
            work.get(2, TimeUnit.SECONDS); assertFalse(interrupted.get());
        }
    }

    @Test void expiryAndFinishCannotInterruptTheNextTaskOnTheSameOwnerThread() throws Exception {
        try (var guard = guard(2, 1); var owners = Executors.newSingleThreadExecutor()) {
            var late = new AtomicBoolean();
            for (int count = 0; count < 150; count++) {
                owners.submit(() -> {
                    var finished = new AtomicBoolean();
                    try (var scope = guard.scope(() -> { if (finished.get()) late.set(true); })) {
                        scope.armWrite();
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
                    } catch (IOException error) { throw new AssertionError(error); }
                    finished.set(true);
                    assertFalse(Thread.currentThread().isInterrupted(), "Only the completed scope's own interrupt is cleared");
                }).get(2, TimeUnit.SECONDS);
                owners.submit(() -> assertFalse(Thread.currentThread().isInterrupted())).get(2, TimeUnit.SECONDS);
            }
            assertFalse(late.get());
            assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
        }
    }

    @Test void expiryWakesAWriterThatRetriedAndWaitedAgainBeforeItsConnectionClosed() throws Exception {
        // Tomcat's blocking write swallows an interrupt, retries and waits again with its own (10s) timeout;
        // only a write on the closed connection ends it. Close here after the writer has parked again.
        try (var guard = guard(20, 1)) {
            var closed = new AtomicBoolean(); var attempts = new AtomicInteger();
            var finished = new CountDownLatch(1); var leftInterrupted = new AtomicBoolean(true);
            Object writable = new Object();
            Thread writer = Thread.ofPlatform().start(() -> {
                Thread self = Thread.currentThread();
                try (var scope = guard.scope(() -> {
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while ((attempts.get() < 2 || self.getState() != Thread.State.TIMED_WAITING) && System.nanoTime() < end) Thread.onSpinWait();
                    closed.set(true);
                })) {
                    scope.armWrite();
                    while (!closed.get()) {
                        attempts.incrementAndGet();
                        synchronized (writable) {
                            try { writable.wait(5_000); }
                            catch (InterruptedException spurious) { /* Tomcat continues the write loop. */ }
                        }
                    }
                } catch (IOException error) { throw new AssertionError(error); }
                leftInterrupted.set(Thread.currentThread().isInterrupted());
                finished.countDown();
            });
            try {
                assertTrue(finished.await(1, TimeUnit.SECONDS), "an expired write must not sleep out the container timeout");
                assertTrue(attempts.get() >= 2, "the writer must have retried before the connection closed");
                assertFalse(leftInterrupted.get());
            } finally { writer.interrupt(); writer.join(); }
            assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
        }
    }

    @Test void stopWakesArmedIoButDoesNotStartADeadlineForUnarmedBusinessWork() throws Exception {
        var guard = guard(60_000, 2);
        var entered = new CountDownLatch(1); var finished = new CountDownLatch(1);
        var aborted = new AtomicInteger();
        Thread owner = Thread.ofPlatform().start(() -> {
            try (var scope = guard.scope(aborted::incrementAndGet)) {
                scope.armWrite(); entered.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException expected) { assertTrue(scope.expired()); }
            } catch (IOException error) { throw new AssertionError(error); }
            finally { finished.countDown(); }
        });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertTimeoutPreemptively(Duration.ofSeconds(2), guard::close);
        assertTrue(finished.await(2, TimeUnit.SECONDS)); owner.join();
        assertEquals(1, aborted.get()); assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
        assertTimeoutPreemptively(Duration.ofMillis(100), guard::close);
        try (var unarmed = guard.scope(() -> fail("An unarmed scope must not abort business work"))) {
            assertThrows(IOException.class, unarmed::armWrite);
        }
    }

    @Test void concurrentStopAndFirstArmDoNotLeakRegistrations() throws Exception {
        try (var owners = Executors.newSingleThreadExecutor()) {
            for (int attempt = 0; attempt < 100; attempt++) {
                var guard = guard(60_000, 1);
                var entered = new CountDownLatch(1);
                var task = owners.submit(() -> {
                    try (var scope = guard.scope(() -> {})) {
                        entered.countDown(); scope.armWrite();
                    } catch (IOException stopped) { /* Either the arm or stop may win. */ }
                    assertFalse(Thread.currentThread().isInterrupted());
                });
                assertTrue(entered.await(2, TimeUnit.SECONDS)); guard.close(); task.get(2, TimeUnit.SECONDS);
                assertEquals(0, guard.activeCount()); assertEquals(0, guard.queuedTimeouts());
            }
        }
    }

    @Test void responseSettingsRequirePositiveLimits() {
        assertThrows(IllegalArgumentException.class, () -> new ResponseIoGuard.Settings(0, 250, 1000, 1));
        assertThrows(IllegalArgumentException.class, () -> new ResponseIoGuard.Settings(10, 0, 1000, 1));
        assertThrows(IllegalArgumentException.class, () -> new ResponseIoGuard.Settings(10, 250, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new ResponseIoGuard.Settings(10, 250, 1000, 0));
    }

    private static ResponseIoGuard guard(int timeout, int capacity) {
        return new ResponseIoGuard(new ResponseIoGuard.Settings(timeout, 250, 1_000_001, capacity));
    }
}
