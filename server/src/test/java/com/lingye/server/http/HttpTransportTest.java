package com.lingye.server.http;

import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HttpTransportTest {
    @TempDir Path dir;

    @Test void rejectedIncompleteBodiesReceiveComplete429AndCloseAfterBoundedDiscard() throws Exception {
        // Forty bounded 250ms discards must not first expire the separate request holding the lane.
        try (var server = start(64, 16, 30); var first = request(server.port, body())) {
            Thread.sleep(100);
            for (int i = 0; i < 40; i++) {
                try (var rejected = request(server.port, body())) {
                    rejected.setSoTimeout(1000);
                    String response = new String(rejected.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertTrue(response.startsWith("HTTP/1.1 429"), response);
                    assertTrue(response.contains("MANAGEMENT_BUSY"), response);
                    assertTrue(response.contains("transport-test"), response);
                }
            }
            assertEquals(200, healthy(server.port, "/api/sql/tables", "{\"sql\":\"SELECT 1\"}"));
        }
    }

    @Test void abandonedHeadersAndBodiesExpireAndReturnLaneCapacity() throws Exception {
        try (var server = start(64, 16, 1);
             var header = request(server.port, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\n");
             var body = request(server.port, body())) {
            Thread.sleep(100);
            assertEquals(429, healthy(server.port, "/api/apps", "{}"));
            // Tomcat 可能先回错误响应再断开；要求的是在超时内关闭并归还车道容量。
            assertTrue(closesWithin(header, 4000), "partial headers must expire");
            assertTrue(closesWithin(body, 4000), "partial body must expire");
            assertEquals(200, healthy(server.port, "/api/apps", null));
        }
    }

    @Test void partialHeaderConnectionsAboveTheLimitAreReleasedByTimeout() throws Exception {
        try (var server = start(8, 64, 1)) { assertExcessReleased(server.port, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\n"); }
    }

    @Test void connectionsWithoutAnyRequestBytesAreBounded() throws Exception {
        try (var server = start(8, 64, 1)) { assertExcessReleased(server.port, ""); }
    }

    /**
     * Tomcat 把超出 maxConnections 的连接留在系统队列而不占工作线程；保证的是：已接入的空闲/半截连接按读超时
     * 分批关闭，全部连接在有限时间内释放，之后新请求正常处理（不会被永久占满）。
     */
    private void assertExcessReleased(int port, String partial) throws Exception {
        var sockets = new ArrayList<Socket>();
        try {
            for (int i = 0; i < 24; i++) sockets.add(request(port, partial));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            for (Socket socket : sockets) {
                long left = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                assertTrue(closesWithin(socket, (int) Math.min(left, Integer.MAX_VALUE)), "idle connection retained past the bounded timeout");
            }
            assertEquals(200, healthy(port, "/api/apps", null));
        } finally { for (Socket socket : sockets) socket.close(); }
    }

    private static boolean closesWithin(Socket socket, int millis) throws Exception {
        socket.setSoTimeout(millis);
        try {
            while (socket.getInputStream().read() != -1) { /* 允许先收到错误响应 */ }
            return true;
        } catch (SocketTimeoutException open) {
            return false;
        } catch (java.net.SocketException reset) {
            return true;
        }
    }

    private static String body() {
        return "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nX-Request-Id: transport-test\r\nContent-Type: application/json\r\nContent-Length: 32\r\nConnection: close\r\n\r\n{";
    }

    private static Socket request(int port, String request) throws Exception {
        var socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(1500);
        socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return socket;
    }

    private static int healthy(int port, String path, String body) throws Exception {
        String request = (body == null ? "GET " : "POST ") + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                + (body == null ? "" : "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n")
                + "\r\n" + (body == null ? "" : body);
        try (var socket = request(port, request)) {
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(response.split(" ")[1]);
        }
    }

    private Running start(int connections, int tasks, int seconds) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dlingye.http.maxConnections=" + connections, "-Dlingye.http.transportLimit=" + tasks,
                "-Dlingye.http.readTimeoutSeconds=" + seconds,
                "-cp", System.getProperty("java.class.path"), HttpTransportProcess.class.getName(), dir.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("server.log").toFile()).start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(dir.resolve("port")) && process.isAlive() && System.nanoTime() < end) Thread.sleep(20);
        if (!Files.exists(dir.resolve("port"))) {
            process.destroyForcibly();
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
        }
    }
}
