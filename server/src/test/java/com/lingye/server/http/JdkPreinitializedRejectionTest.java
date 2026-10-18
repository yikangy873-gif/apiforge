package com.lingye.server.http;

import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** A fresh JVM deliberately caches JDK defaults before ContractServer configures its transport. */
class JdkPreinitializedRejectionTest {
    @TempDir Path dir;

    @Test void earlierJdkServerCannotKeepATricklingRejectedBodyAlive() throws Exception { rejectedBody(true); }
    @Test void earlierJdkServerCannotKeepAStalledRejectedBodyAlive() throws Exception { rejectedBody(false); }

    private void rejectedBody(boolean trickle) throws Exception {
        try (var server = start(); var held = request(server.port, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 32\r\n\r\n{")) {
            long waiting = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (!Files.exists(dir.resolve("held")) && server.process.isAlive() && System.nanoTime() < waiting) Thread.sleep(10);
            assertTrue(Files.exists(dir.resolve("held")), "The held POST must acquire the management lane before the HTTP probe");
            try (var probe = request(server.port, "GET /api/apps HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")) {
                String response = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(response.startsWith("HTTP/1.1 429"), response);
            }
            long start = System.nanoTime();
            try (var rejected = request(server.port, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2000000\r\nX-Request-Id: preinitialized-body\r\nConnection: close\r\n\r\n{")) {
                Thread uploader = trickle ? Thread.ofPlatform().start(() -> {
                    try {
                        while (!Thread.currentThread().isInterrupted()) {
                            rejected.getOutputStream().write(' '); rejected.getOutputStream().flush(); Thread.sleep(10);
                        }
                    } catch (Exception closed) { /* Deadline closes a sender with pending body bytes. */ }
                }) : null;
                try {
                    String headers = headers(rejected);
                    assertTrue(headers.startsWith("HTTP/1.1 429"), headers);
                    int length = Integer.parseInt(headers.lines().filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                            .findFirst().orElseThrow().split(":", 2)[1].trim());
                    byte[] body = rejected.getInputStream().readNBytes(length);
                    assertEquals(length, body.length, "The rejection body must be complete before closing");
                    String json = new String(body, StandardCharsets.UTF_8);
                    assertTrue(json.contains("MANAGEMENT_BUSY"), json);
                    assertTrue(json.contains("preinitialized-body"), json);
                    try { assertEquals(-1, rejected.getInputStream().read(), "The rejected connection must close"); }
                    catch (java.net.SocketTimeoutException unbounded) { fail("Cached JDK drain defaults cannot extend the response deadline", unbounded); }
                    catch (java.net.SocketException closed) { /* Pending upload bytes may cause a bounded reset. */ }
                    assertTrue(System.nanoTime() - start < Duration.ofMillis(900).toNanos(), "The 200ms write / 250ms drain budget must remain elapsed-time bounded");
                } finally {
                    rejected.close();
                    if (uploader != null) { uploader.interrupt(); uploader.join(1000); assertFalse(uploader.isAlive()); }
                }
            }
        }
    }

    private static Socket request(int port, String request) throws Exception {
        var socket = new Socket("127.0.0.1", port); socket.setSoTimeout(2000);
        socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8)); socket.getOutputStream().flush();
        return socket;
    }

    private static String headers(Socket socket) throws Exception {
        var bytes = new ByteArrayOutputStream();
        int end = 0;
        while (end < 4 && bytes.size() < 8192) {
            int value = socket.getInputStream().read(); assertNotEquals(-1, value);
            bytes.write(value);
            end = switch (end) { case 0 -> value == '\r' ? 1 : 0; case 1 -> value == '\n' ? 2 : 0;
                case 2 -> value == '\r' ? 3 : 0; default -> value == '\n' ? 4 : 0; };
        }
        assertEquals(4, end); return bytes.toString(StandardCharsets.UTF_8);
    }

    private Running start() throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), ServerProcess.class.getName(), dir.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("server.log").toFile()).start();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(dir.resolve("port")) && process.isAlive() && System.nanoTime() < deadline) Thread.sleep(20);
        if (!Files.exists(dir.resolve("port"))) {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            fail("Server did not start: " + Files.readString(dir.resolve("server.log")));
        }
        return new Running(process, Integer.parseInt(Files.readString(dir.resolve("port"))));
    }

    private final class Running implements AutoCloseable {
        final Process process;
        final int port;
        Running(Process process, int port) { this.process = process; this.port = port; }
        @Override public void close() throws Exception {
            Files.writeString(dir.resolve("stop"), "stop");
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            assertFalse(process.isAlive(), "The owned test JVM must exit");
        }
    }

    public static final class ServerProcess {
        public static void main(String[] args) throws Exception {
            Path dir = Path.of(args[0]);
            // ServerConfig caches this once. Later configureJdk() calls cannot change it.
            System.setProperty("sun.net.httpserver.drainAmount", "65536");
            HttpServer earlier = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            earlier.stop(0);
            System.setProperty("lingye.http.writeTimeoutMs", "200");
            try (var server = new ContractServer(Platform.open(dir.resolve("data")),
                    new RequestAdmission.Limits(1, 1, 1, 1, Duration.ofMillis(50)))) {
                Files.writeString(dir.resolve("port"), Integer.toString(server.start(0)));
                var admissionField = ContractServer.class.getDeclaredField("admission");
                admissionField.setAccessible(true);
                var admission = (RequestAdmission) admissionField.get(server);
                var activeField = RequestAdmission.class.getDeclaredField("active");
                activeField.setAccessible(true);
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (!Files.exists(dir.resolve("stop")) && System.nanoTime() < deadline) {
                    // The parent sends only its held POST until this barrier is signalled.
                    boolean held;
                    synchronized (admission) {
                        held = ((int[]) activeField.get(admission))[RequestAdmission.Lane.MANAGEMENT.ordinal()] == 1;
                    }
                    if (held && !Files.exists(dir.resolve("held"))) Files.writeString(dir.resolve("held"), "held");
                    Thread.sleep(10);
                }
            }
        }
    }
}
