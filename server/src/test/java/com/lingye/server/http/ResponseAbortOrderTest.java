package com.lingye.server.http;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ResponseAbortOrderTest {
    @Test void expiryWakesTheOwnerBeforeCallingTheTransportAbort() throws Exception {
        var observedInterrupt = new AtomicBoolean();
        try (var guard = new ResponseIoGuard(new ResponseIoGuard.Settings(50, 250, 1000, 1));
             var owners = Executors.newSingleThreadExecutor()) {
            owners.submit(() -> {
                Thread owner = Thread.currentThread();
                try (var scope = guard.scope(() -> observedInterrupt.set(owner.isInterrupted()))) {
                    scope.armWrite();
                    while (!scope.expired()) LockSupport.park();
                } catch (java.io.IOException error) { throw new AssertionError(error); }
                assertFalse(owner.isInterrupted(), "The completed scope must clear only its own interrupt");
            }).get(2, TimeUnit.SECONDS);
            assertTrue(observedInterrupt.get(), "Transport close can wait for the owner's input lock, so wake the owner first");
            assertEquals(0, guard.activeCount());
        }
    }
}
