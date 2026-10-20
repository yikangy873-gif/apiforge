package com.lingye.server.http;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class InvocationRequestIdentityTest {
    @Test void identicalRequestHasStableIdentityAcrossIndependentJvmStarts() throws Exception {
        String expected = hash("{\"credentials\":{\"authorization\":\"Bearer stable\"},\"method\":\"POST\",\"path\":\"/api/open/demo/write\"}")
                + " " + hash("{\"body\":\"{}\",\"headers\":{\"authorization\":\"Bearer stable\",\"x-business-mode\":\"a\"},\"query\":\"\"}");
        for (int index = 0; index < 8; index++) {
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), InvocationRequestIdentityTest.class.getName())
                    .redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                assertEquals(0, process.exitValue(), output);
                assertEquals(expected, output, "same request must retain its durable key scope and fingerprint after a process restart");
            } finally { if (process.isAlive()) process.destroyForcibly().waitFor(); }
        }
    }

    @Test void legacyRequestsWithoutKeyDoNotGainHeaderValidation() {
        assertNull(InvocationRequestIdentity.prepare("POST", "/api/open/demo/write", "{}", null,
                Map.of("legacy-header", 123), false));
    }

    public static void main(String[] args) {
        var request = InvocationRequestIdentity.prepare("POST", "/api/open/demo/write", "{}", null,
                Map.of("Idempotency-Key", "review-0001", "Authorization", "Bearer stable", "X-Business-Mode", "a", "X-Request-Id", "trace-only"), false);
        System.out.println(request.scope() + " " + request.fingerprint());
    }

    private static String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
