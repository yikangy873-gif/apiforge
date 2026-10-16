package com.sharedagent.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Bounded, process-local administrator sessions. Restart invalidates every session. */
@Service
public final class AdminAuth {
    public static final String COOKIE_NAME = "AGENT_ADMIN_SESSION";
    private static final Duration SESSION_TTL = Duration.ofHours(8);
    private static final Duration LOGIN_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_SESSIONS = 128;
    private static final int MAX_LOGIN_ADDRESSES = 1024;
    private static final int MAX_LOGIN_ATTEMPTS = 5;
    private final boolean localMode;
    private final String localCsrf;
    private final String username;
    private final byte[] passwordSalt;
    private final byte[] passwordHash;
    private final boolean cookieSecure;
    private final Origin publicOrigin;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Attempts> attempts = new HashMap<>();
    private final Object lock = new Object();

    @Autowired
    public AdminAuth(Environment environment) { this(environment, Clock.systemUTC()); }

    AdminAuth(Environment environment, Clock clock) {
        this.localMode = "local-single-user".equals(environment.getProperty("agent.admin-mode", "session"));
        this.localCsrf = newToken();
        String configuredUser = environment.getProperty("agent.admin-username", "");
        String configuredPassword = environment.getProperty("agent.admin-password", "");
        if (!localMode && (configuredUser.isBlank() || configuredUser.length() > 128
                || configuredPassword.length() < 12 || configuredPassword.length() > 1024)) {
            throw new IllegalStateException("Administrator username and a password of 12 to 1024 characters must be configured.");
        }
        this.username = configuredUser;
        this.clock = Objects.requireNonNull(clock);
        this.cookieSecure = environment.getProperty("agent.cookie-secure", Boolean.class, true);
        String configuredOrigin = environment.getProperty("agent.public-origin", "");
        try {
            this.publicOrigin = configuredOrigin.isBlank() ? null : parseOrigin(configuredOrigin);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("The public browser origin configuration is invalid.");
        }
        if (localMode && (publicOrigin == null || !loopback(publicOrigin.host())))
            throw new IllegalStateException("Local administrator mode requires an explicit loopback browser origin.");
        this.passwordSalt = new byte[32];
        random.nextBytes(passwordSalt);
        this.passwordHash = derivePassword(configuredPassword);
    }

    public Map<String, String> login(HttpServletRequest request, HttpServletResponse response, JsonNode body) {
        if (localMode) return current(request);
        validateOrigin(request);
        takeLoginAttempt(request.getRemoteAddr());
        if (body == null || !body.isObject() || !body.path("username").isTextual() || !body.path("password").isTextual()) {
            throw unauthorized();
        }
        String suppliedUser = body.path("username").asText();
        String suppliedPassword = body.path("password").asText();
        if (suppliedUser.length() > 128 || suppliedPassword.length() < 12 || suppliedPassword.length() > 1024) throw unauthorized();
        boolean validUser = MessageDigest.isEqual(username.getBytes(StandardCharsets.UTF_8), suppliedUser.getBytes(StandardCharsets.UTF_8));
        byte[] suppliedHash = derivePassword(suppliedPassword);
        boolean validPassword = MessageDigest.isEqual(passwordHash, suppliedHash);
        Arrays.fill(suppliedHash, (byte) 0);
        if (!(validUser & validPassword)) throw unauthorized();

        String token = newToken();
        String csrf = newToken();
        Instant now = clock.instant();
        synchronized (lock) {
            sessions.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
            String previous = sessionKey(request);
            if (sessions.size() >= MAX_SESSIONS && (previous == null || !sessions.containsKey(previous))) {
                throw new ApiException(429, "ADMIN_SESSION_LIMIT", "Administrator session capacity has been reached.");
            }
            if (previous != null) sessions.remove(previous);
            sessions.put(digestToken(token), new Session(csrf, now.plus(SESSION_TTL)));
        }
        setCookie(response, token, SESSION_TTL);
        return Map.of("username", username, "csrfToken", csrf);
    }

    public Map<String, String> current(HttpServletRequest request) {
        if (localMode) {
            if (!loopback(request.getRemoteAddr())) throw unauthorized();
            var hosts=request.getHeaders("Host");
            if(hosts==null||!hosts.hasMoreElements())throw unauthorized();
            String host=hosts.nextElement();
            if(hosts.hasMoreElements())throw unauthorized();
            try {if(!publicOrigin.host().equals(parseOrigin("http://"+host).host()))throw unauthorized();}
            catch(RuntimeException error){throw unauthorized();}
            validateOrigin(request);
            return Map.of("username", "本机开发", "mode", "local-single-user", "csrfToken", localCsrf);
        }
        String key = sessionKey(request);
        Session session = key == null ? null : sessions.get(key);
        if (session == null) throw unauthorized();
        if (!clock.instant().isBefore(session.expiresAt())) {
            sessions.remove(key, session);
            throw unauthorized();
        }
        return Map.of("username", username, "csrfToken", session.csrfToken());
    }

    public void logout(HttpServletRequest request, HttpServletResponse response) {
        validateOrigin(request);
        current(request);
        if (localMode) return;
        sessions.remove(sessionKey(request));
        setCookie(response, "", Duration.ZERO);
    }

    void validateOrigin(HttpServletRequest request) {
        if (publicOrigin == null) return;
        Enumeration<String> values = request.getHeaders("Origin");
        if (values == null || !values.hasMoreElements()) return; // Non-browser clients do not send Origin.
        String origin = values.nextElement();
        if (values.hasMoreElements()) throw originRejected();
        try {
            if (!publicOrigin.equals(parseOrigin(origin))) throw originRejected();
        } catch (RuntimeException failure) {
            throw originRejected();
        }
    }

    void validateCsrf(HttpServletRequest request, String expected) {
        Enumeration<String> values = request.getHeaders("X-CSRF-Token");
        if (values == null || !values.hasMoreElements()) throw csrfRejected();
        String supplied = values.nextElement();
        if (values.hasMoreElements() || supplied == null || supplied.length() > 128
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw csrfRejected();
        }
    }

    private void takeLoginAttempt(String remoteAddress) {
        String address = remoteAddress == null ? "unknown" : remoteAddress;
        Instant now = clock.instant();
        synchronized (lock) {
            attempts.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().expiresAt()));
            Attempts prior = attempts.get(address);
            if (prior == null) {
                if (attempts.size() >= MAX_LOGIN_ADDRESSES) throw rateLimited();
                attempts.put(address, new Attempts(1, now.plus(LOGIN_WINDOW)));
            } else {
                if (prior.count() >= MAX_LOGIN_ATTEMPTS) throw rateLimited();
                attempts.put(address, new Attempts(prior.count() + 1, prior.expiresAt()));
            }
        }
    }

    private String sessionKey(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        String token = null;
        for (Cookie cookie : cookies) {
            if (!COOKIE_NAME.equals(cookie.getName())) continue;
            if (token != null || cookie.getValue() == null || !cookie.getValue().matches("[A-Za-z0-9_-]{43}")) return null;
            token = cookie.getValue();
        }
        return token == null ? null : digestToken(token);
    }

    private void setCookie(HttpServletResponse response, String token, Duration age) {
        response.addHeader("Set-Cookie", ResponseCookie.from(COOKIE_NAME, token).path("/admin/v1")
                .httpOnly(true).secure(cookieSecure).sameSite("Strict").maxAge(age).build().toString());
        response.setHeader("Cache-Control", "no-store");
    }

    private String newToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private byte[] derivePassword(String password) {
        char[] characters = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(characters, passwordSalt, 120_000, 256);
        Arrays.fill(characters, '\0');
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception failure) {
            throw new IllegalStateException("Administrator credential verification is unavailable.");
        } finally {
            spec.clearPassword();
        }
    }

    private static String digestToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("Session verification is unavailable.");
        }
    }

    private static boolean loopback(String host) {
        return Set.of("127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1").contains(host == null ? "" : host);
    }

    private static Origin parseOrigin(String value) {
        if (value == null || value.length() > 2048 || !value.equals(value.strip())) throw new IllegalArgumentException();
        URI uri = URI.create(value);
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) throw new IllegalArgumentException();
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
        return new Origin(scheme, uri.getHost().toLowerCase(Locale.ROOT), port);
    }

    private static ApiException unauthorized() { return new ApiException(401, "AUTH_REQUIRED", "Administrator authentication is required."); }
    private static ApiException rateLimited() { return new ApiException(429, "LOGIN_RATE_LIMITED", "Too many login attempts. Try again later."); }
    private static ApiException originRejected() { return new ApiException(403, "ORIGIN_REJECTED", "The browser origin is not allowed."); }
    private static ApiException csrfRejected() { return new ApiException(403, "CSRF_INVALID", "A valid CSRF token is required."); }
    private record Session(String csrfToken, Instant expiresAt) { }
    private record Attempts(int count, Instant expiresAt) { }
    private record Origin(String scheme, String host, int port) { }
}
