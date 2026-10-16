package com.sharedagent.security;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageNotReadableException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AdminSecurityTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PASSWORD = "test-private-password";

    private static StandardEnvironment environment(Map<String, Object> overrides) {
        StandardEnvironment env = new StandardEnvironment();
        Map<String, Object> values = new HashMap<>();
        values.put("agent.admin-username", "admin");
        values.put("agent.admin-password", PASSWORD);
        values.putAll(overrides);
        env.getPropertySources().addFirst(new MapPropertySource("security-test", values));
        return env;
    }
    private static JsonNode credentials(String password) {
        return JSON.createObjectNode().put("username", "admin").put("password", password);
    }
    private static Login login(AdminAuth auth, String remote) {
        Exchange exchange = new Exchange("POST", "/admin/v1/session");
        exchange.remote = remote;
        Map<String, String> result = auth.login(exchange.request(), exchange.response(), credentials(PASSWORD));
        String cookie = exchange.responseHeaders.get("Set-Cookie").getFirst().split(";")[0];
        return new Login(cookie.substring(cookie.indexOf('=') + 1), result.get("csrfToken"));
    }
    private record Login(String token, String csrf) {
        Exchange exchange(String method, String path) {
            Exchange exchange = new Exchange(method, path);
            exchange.cookies = new Cookie[]{new Cookie(AdminAuth.COOKIE_NAME, token)};
            exchange.headers.put("X-CSRF-Token", List.of(csrf));
            return exchange;
        }
    }

    @Test void localModeIsExplicitLoopbackOnlyAndKeepsOriginAndCsrf() {
        AdminAuth auth = new AdminAuth(environment(Map.of("agent.admin-mode", "local-single-user",
                "agent.admin-username", "", "agent.admin-password", "", "agent.public-origin", "http://127.0.0.1:5173")));
        Exchange request = new Exchange("GET", "/admin/v1/session");
        request.headers.put("Host", List.of("127.0.0.1:5173"));
        Map<String, String> session = auth.current(request.request());
        assertEquals("local-single-user", session.get("mode"));
        assertTrue(session.get("csrfToken").length() >= 32);
        assertThrows(ApiException.class, () -> auth.validateCsrf(request.request(), session.get("csrfToken")));
        request.headers.put("X-CSRF-Token", List.of(session.get("csrfToken")));
        assertDoesNotThrow(() -> auth.validateCsrf(request.request(), session.get("csrfToken")));
        request.remote = "192.168.1.20";
        assertThrows(ApiException.class, () -> auth.current(request.request()));
        request.remote = "127.0.0.1";
        request.headers.put("Host", List.of("rebind.example:5173"));
        assertThrows(ApiException.class, () -> auth.current(request.request()));
        request.headers.put("Host", List.of("127.0.0.1:5173"));
        request.headers.put("Origin", List.of("https://evil.example"));
        assertThrows(ApiException.class, () -> auth.current(request.request()));
    }

    @Test void localModeRequiresExplicitLoopbackPublicOrigin() {
        for (String origin : List.of("", "http://0.0.0.0:5173", "https://console.example")) {
            assertThrows(IllegalStateException.class, () -> new AdminAuth(environment(Map.of(
                "agent.admin-mode", "local-single-user", "agent.public-origin", origin))));
        }
    }

    @Test void loginCreatesSecureCookieAndOpaqueCsrfSession() {
        AdminAuth auth = new AdminAuth(environment(Map.of()));
        Exchange exchange = new Exchange("POST", "/admin/v1/session");
        Map<String, String> result = auth.login(exchange.request(), exchange.response(), credentials(PASSWORD));
        assertEquals("admin", result.get("username"));
        assertNotNull(result.get("csrfToken"));
        assertTrue(result.get("csrfToken").length() >= 32);
        String cookie = exchange.responseHeaders.get("Set-Cookie").getFirst();
        assertTrue(cookie.contains("HttpOnly"));
        assertTrue(cookie.contains("Secure"));
        assertTrue(cookie.contains("SameSite=Strict"));
        assertTrue(cookie.contains("Path=/admin/v1"));
        assertFalse(cookie.contains(PASSWORD));
        assertFalse(result.toString().contains(PASSWORD));
        assertEquals("no-store", exchange.responseHeaders.get("Cache-Control").getFirst());
    }

    @Test void missingOrWeakConfigurationFailsClosed() {
        assertThrows(IllegalStateException.class, () -> new AdminAuth(environment(Map.of("agent.admin-username", ""))));
        assertThrows(IllegalStateException.class, () -> new AdminAuth(environment(Map.of("agent.admin-password", "too-short"))));
        assertThrows(IllegalStateException.class, () -> new AdminAuth(environment(Map.of("agent.public-origin", "https://user:private@console.example"))));
    }

    @Test void credentialsNeverAppearInLoginErrors() {
        AdminAuth auth = new AdminAuth(environment(Map.of()));
        Exchange exchange = new Exchange("POST", "/admin/v1/session");
        ApiException error = assertThrows(ApiException.class, () -> auth.login(exchange.request(), exchange.response(), credentials("private-wrong-password")));
        assertEquals(401, error.status());
        assertFalse(error.toString().contains("private"));
        assertNull(error.getCause());
    }

    @Test void sessionsExpireAfterEightHoursAndLogoutInvalidatesThem() {
        MutableClock clock = new MutableClock();
        AdminAuth auth = new AdminAuth(environment(Map.of("agent.cookie-secure", false)), clock);
        Login first = login(auth, "1.1.1.1");
        Exchange request = first.exchange("GET", "/admin/v1/session");
        assertEquals("admin", auth.current(request.request()).get("username"));
        clock.advance(Duration.ofHours(8));
        assertEquals(401, assertThrows(ApiException.class, () -> auth.current(request.request())).status());
        Login second = login(auth, "1.1.1.1");
        Exchange logout = second.exchange("DELETE", "/admin/v1/session");
        auth.logout(logout.request(), logout.response());
        assertEquals(401, assertThrows(ApiException.class, () -> auth.current(logout.request())).status());
        assertTrue(logout.responseHeaders.get("Set-Cookie").getFirst().contains("Max-Age=0"));
        assertFalse(logout.responseHeaders.get("Set-Cookie").getFirst().contains("Secure"));
    }

    @Test void loginRotatesSessionRatherThanReusingAttackerCookie() {
        AdminAuth auth = new AdminAuth(environment(Map.of()));
        Login old = login(auth, "1.1.1.1");
        Exchange again = old.exchange("POST", "/admin/v1/session");
        Map<String, String> result = auth.login(again.request(), again.response(), credentials(PASSWORD));
        assertNotEquals(old.csrf, result.get("csrfToken"));
        assertFalse(again.responseHeaders.get("Set-Cookie").getFirst().contains(old.token));
        assertThrows(ApiException.class, () -> auth.current(old.exchange("GET", "/admin/v1/session").request()));
    }

    @Test void loginRateLimitUsesRemoteAddressAndHasBoundedStorage() {
        MutableClock clock = new MutableClock();
        AdminAuth auth = new AdminAuth(environment(Map.of()), clock);
        for (int i = 0; i < 5; i++) {
            Exchange exchange = new Exchange("POST", "/admin/v1/session");
            exchange.headers.put("X-Forwarded-For", List.of("spoof-" + i));
            assertEquals(401, assertThrows(ApiException.class, () -> auth.login(exchange.request(), exchange.response(), credentials("wrong"))).status());
        }
        Exchange blocked = new Exchange("POST", "/admin/v1/session");
        assertEquals(429, assertThrows(ApiException.class, () -> auth.login(blocked.request(), blocked.response(), credentials(PASSWORD))).status());
        clock.advance(Duration.ofMinutes(1));
        assertEquals("admin", auth.login(blocked.request(), blocked.response(), credentials(PASSWORD)).get("username"));
        for (int i = 1; i < 1024; i++) {
            Exchange exchange = new Exchange("POST", "/admin/v1/session");
            exchange.remote = "source-" + i;
            assertEquals(401, assertThrows(ApiException.class, () -> auth.login(exchange.request(), exchange.response(), credentials("wrong"))).status());
        }
        Exchange capacity = new Exchange("POST", "/admin/v1/session");
        capacity.remote = "new-source";
        assertEquals(429, assertThrows(ApiException.class, () -> auth.login(capacity.request(), capacity.response(), credentials("wrong"))).status());
    }

    @Test void maximum128SessionsAndExpiredSessionsAreReclaimed() {
        MutableClock clock = new MutableClock();
        AdminAuth auth = new AdminAuth(environment(Map.of()), clock);
        for (int i = 0; i < 128; i++) login(auth, "source-" + i);
        Exchange extra = new Exchange("POST", "/admin/v1/session");
        extra.remote = "extra-source";
        assertEquals(429, assertThrows(ApiException.class, () -> auth.login(extra.request(), extra.response(), credentials(PASSWORD))).status());
        clock.advance(Duration.ofHours(8));
        assertDoesNotThrow(() -> login(auth, "extra-source"));
    }

    @Test void guardProtectsEveryAdminPathExceptSessionPost() throws Exception {
        AdminAuth auth = new AdminAuth(environment(Map.of()));
        RequestGuard guard = new RequestGuard(auth);
        for (String path : List.of("/admin/v1/session", "/admin/v1/models", "/admin/v1;matrix=x/models", "/%61dmin/v1/models")) {
            Exchange exchange = new Exchange("GET", path);
            AtomicInteger called = new AtomicInteger();
            guard.doFilter(exchange.request(), exchange.response(), (req, res) -> called.incrementAndGet());
            assertEquals(401, exchange.status, path);
            assertEquals(0, called.get());
            assertErrorBody(exchange, "AUTH_REQUIRED");
        }
        Exchange login = new Exchange("POST", "/admin/v1/session");
        AtomicInteger called = new AtomicInteger();
        guard.doFilter(login.request(), login.response(), (req, res) -> called.incrementAndGet());
        assertEquals(1, called.get());
    }

    @Test void allAdminMutationsIncludingLogoutNeedCsrf() throws Exception {
        AdminAuth auth = new AdminAuth(environment(Map.of()));
        RequestGuard guard = new RequestGuard(auth);
        Login login = login(auth, "1.1.1.1");
        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            Exchange exchange = login.exchange(method, method.equals("DELETE") ? "/admin/v1/session" : "/admin/v1/models");
            exchange.headers.remove("X-CSRF-Token");
            guard.doFilter(exchange.request(), exchange.response(), (req, res) -> fail("CSRF bypass"));
            assertEquals(403, exchange.status);
            assertErrorBody(exchange, "CSRF_INVALID");
        }
        Exchange valid = login.exchange("PUT", "/admin/v1/models");
        AtomicInteger called = new AtomicInteger();
        guard.doFilter(valid.request(), valid.response(), (req, res) -> called.incrementAndGet());
        assertEquals(1, called.get());
    }

    @Test void configuredOriginProtectsLoginAndAuthenticatedAdminCalls() throws Exception {
        AdminAuth auth = new AdminAuth(environment(Map.of("agent.public-origin", "https://console.example")));
        RequestGuard guard = new RequestGuard(auth);
        for (String origin : List.of("https://evil.example", "null", "https://console.example.evil", "https://console.example:444")) {
            Exchange exchange = new Exchange("POST", "/admin/v1/session");
            exchange.headers.put("Origin", List.of(origin));
            guard.doFilter(exchange.request(), exchange.response(), (req, res) -> fail("Origin bypass"));
            assertEquals(403, exchange.status);
        }
        Exchange valid = new Exchange("POST", "/admin/v1/session");
        valid.headers.put("Origin", List.of("https://console.example:443"));
        AtomicInteger called = new AtomicInteger();
        guard.doFilter(valid.request(), valid.response(), (req, res) -> called.incrementAndGet());
        assertEquals(1, called.get());
        Login login = login(auth, "1.1.1.1");
        Exchange authenticated = login.exchange("GET", "/admin/v1/session");
        authenticated.headers.put("Origin", List.of("https://evil.example"));
        guard.doFilter(authenticated.request(), authenticated.response(), (req, res) -> fail("Origin bypass"));
        assertEquals(403, authenticated.status);
    }

    @Test void jsonSizeLimitCountsActualBytesForChunkedRequests() throws Exception {
        RequestGuard guard = new RequestGuard(new AdminAuth(environment(Map.of())));
        for (String contentType : List.of("application/json", "application/problem+json;charset=UTF-8")) {
            Exchange exchange = new Exchange("POST", "/v1/example");
            exchange.headers.put("Content-Type", List.of(contentType));
            exchange.body = "界".repeat(65537).getBytes(StandardCharsets.UTF_8);
            exchange.declaredLength = -1;
            guard.doFilter(exchange.request(), exchange.response(), (req, res) -> fail("Oversize JSON reached controller"));
            assertEquals(413, exchange.status);
            assertErrorBody(exchange, "REQUEST_TOO_LARGE");
            assertTrue(exchange.readBytes.get() <= 192 * 1024 + 1);
        }
    }

    @Test void declaredLengthIsNotTrustedAndExactBoundaryIsReplayable() throws Exception {
        RequestGuard guard = new RequestGuard(new AdminAuth(environment(Map.of())));
        Exchange lying = new Exchange("PUT", "/v1/example");
        lying.headers.put("Content-Type", List.of("application/json"));
        lying.body = new byte[192 * 1024 + 1];
        lying.declaredLength = 1;
        guard.doFilter(lying.request(), lying.response(), (req, res) -> fail("Body bypass"));
        assertEquals(413, lying.status);
        Exchange exact = new Exchange("PATCH", "/v1/example");
        exact.headers.put("Content-Type", List.of("application/json"));
        exact.body = new byte[192 * 1024];
        exact.declaredLength = -1;
        AtomicInteger length = new AtomicInteger();
        guard.doFilter(exact.request(), exact.response(), (req, res) -> length.set(req.getInputStream().readAllBytes().length));
        assertEquals(192 * 1024, length.get());
    }

    @Test void responseWrapperPreservesUtf8JsonForController() throws Exception {
        RequestGuard guard = new RequestGuard(new AdminAuth(environment(Map.of())));
        Exchange exchange = new Exchange("POST", "/v1/example");
        exchange.headers.put("Content-Type", List.of("application/json"));
        exchange.body = "{\"name\":\"测试\"}".getBytes(StandardCharsets.UTF_8);
        AtomicReference<String> value = new AtomicReference<>();
        guard.doFilter(exchange.request(), exchange.response(), (req, res) -> value.set(req.getReader().readLine()));
        assertEquals("{\"name\":\"测试\"}", value.get());
    }

    @Test void filterAndAdviceErrorsAreSanitizedAndHaveFreshRequestIds() throws Exception {
        RequestGuard guard = new RequestGuard(new AdminAuth(environment(Map.of())));
        Exchange exchange = new Exchange("GET", "/health/live");
        exchange.headers.put("X-Request-ID", List.of("attacker-controlled"));
        guard.doFilter(exchange.request(), exchange.response(), (req, res) -> { throw new ServletException("private SQL/password"); });
        assertEquals(500, exchange.status);
        assertErrorBody(exchange, "INTERNAL_ERROR");
        assertFalse(exchange.output.toString().contains("private"));
        ApiErrors errors = new ApiErrors();
        var unexpected = errors.handleUnexpected(new RuntimeException("private key"), exchange.request());
        assertEquals(500, unexpected.getStatusCode().value());
        assertFalse(unexpected.getBody().toString().contains("private"));
        var malformed = errors.handleUnreadable(new HttpMessageNotReadableException("private JSON body", new HttpInputMessage() {
            public InputStream getBody() { return InputStream.nullInputStream(); }
            public HttpHeaders getHeaders() { return new HttpHeaders(); }
        }), exchange.request());
        assertEquals(400, malformed.getStatusCode().value());
        assertFalse(malformed.getBody().toString().contains("private"));
        var business = errors.handleApi(new ApiException(409, "VERSION_CONFLICT", "The resource changed."), exchange.request());
        assertEquals(409, business.getStatusCode().value());
        assertEquals("VERSION_CONFLICT", business.getBody().get("code"));
    }

    private static void assertErrorBody(Exchange exchange, String code) {
        exchange.writer.flush();
        JsonNode body = JSON.readTree(exchange.output.toString());
        assertEquals(code, body.path("code").asText());
        assertFalse(body.path("message").asText().isBlank());
        assertDoesNotThrow(() -> UUID.fromString(body.path("requestId").asText()));
        assertEquals(3, body.size());
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-10-15T00:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }

    /** Minimal servlet boundary doubles keep these unit tests independent of Spring's test dependencies. */
    private static final class Exchange {
        final String method, path;
        String remote = "127.0.0.1";
        Cookie[] cookies;
        byte[] body = new byte[0];
        long declaredLength = -1;
        int status = 200;
        final AtomicInteger readBytes = new AtomicInteger();
        final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Map<String, List<String>> responseHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Map<String, Object> attributes = new HashMap<>();
        final StringWriter output = new StringWriter();
        final PrintWriter writer = new PrintWriter(output);
        Exchange(String method, String path) { this.method = method; this.path = path; }
        HttpServletRequest request() {
            ByteArrayInputStream bytes = new ByteArrayInputStream(body);
            ServletInputStream input = new ServletInputStream() {
                public int read() { int value = bytes.read(); if (value >= 0) readBytes.incrementAndGet(); return value; }
                public int read(byte[] b, int offset, int length) { int n = bytes.read(b, offset, length); if (n > 0) readBytes.addAndGet(n); return n; }
                public boolean isFinished() { return bytes.available() == 0; }
                public boolean isReady() { return true; }
                public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
            };
            return (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getMethod" -> this.method;
                case "getRequestURI", "getServletPath" -> path;
                case "getContextPath" -> "";
                case "getRemoteAddr" -> remote;
                case "getCookies" -> cookies;
                case "getHeader" -> headers.getOrDefault((String) args[0], List.of()).stream().findFirst().orElse(null);
                case "getHeaders" -> Collections.enumeration(headers.getOrDefault((String) args[0], List.of()));
                case "getHeaderNames" -> Collections.enumeration(headers.keySet());
                case "getContentType" -> headers.getOrDefault("Content-Type", List.of()).stream().findFirst().orElse(null);
                case "getContentLengthLong" -> declaredLength;
                case "getContentLength" -> (int) declaredLength;
                case "getInputStream" -> input;
                case "getReader" -> new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
                case "getAttribute" -> attributes.get((String) args[0]);
                case "setAttribute" -> { attributes.put((String) args[0], args[1]); yield null; }
                case "removeAttribute" -> { attributes.remove((String) args[0]); yield null; }
                default -> defaultValue(method.getReturnType());
            });
        }
        HttpServletResponse response() {
            return (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{HttpServletResponse.class}, (proxy, method, args) -> switch (method.getName()) {
                case "setStatus" -> { status = (int) args[0]; yield null; }
                case "getStatus" -> status;
                case "setHeader" -> { responseHeaders.put((String) args[0], List.of((String) args[1])); yield null; }
                case "addHeader" -> { responseHeaders.computeIfAbsent((String) args[0], key -> new ArrayList<>()).add((String) args[1]); yield null; }
                case "getWriter" -> writer;
                case "isCommitted" -> false;
                default -> defaultValue(method.getReturnType());
            });
        }
        static Object defaultValue(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            return null;
        }
    }
}
