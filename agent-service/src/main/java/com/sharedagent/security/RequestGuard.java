package com.sharedagent.security;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.io.*;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Authentication and byte limits run before JSON conversion or controller invocation. */
public final class RequestGuard implements Filter {
    private static final int MAX_JSON_BYTES = 192 * 1024;
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private final AdminAuth auth;

    public RequestGuard(AdminAuth auth) { this.auth = auth; }

    @Override
    public void doFilter(ServletRequest incoming, ServletResponse outgoing, FilterChain chain) throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) incoming;
        HttpServletResponse response = (HttpServletResponse) outgoing;
        ApiErrors.initializeRequestId(request, response);
        try {
            String method = request.getMethod().toUpperCase(Locale.ROOT);
            boolean mutation = !SAFE_METHODS.contains(method);
            if (mutation && isJson(request.getContentType())) request = readBoundedJson(request);
            String path = canonicalPath(request);
            if(path.startsWith("/v1/"))response.setHeader("Cache-Control","no-store");
            if (path.equals("/admin/v1") || path.startsWith("/admin/v1/")) {
                response.setHeader("Cache-Control", "no-store");
                auth.validateOrigin(request);
                if (!("POST".equals(method) && "/admin/v1/session".equals(path))) {
                    Map<String, String> session = auth.current(request);
                    if (mutation) auth.validateCsrf(request, session.get("csrfToken"));
                }
            }
            chain.doFilter(request, response);
        } catch (ApiException failure) {
            ApiErrors.write(request, response, failure);
        } catch (Exception failure) {
            // Servlet/JSON/transport messages may embed private request data. Never propagate them to a response.
            ApiErrors.write(request, response, ApiErrors.internalError());
        }
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) return false;
        String mediaType = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return "application/json".equals(mediaType) || (mediaType.startsWith("application/") && mediaType.endsWith("+json"));
    }

    private static HttpServletRequest readBoundedJson(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX_JSON_BYTES) throw tooLarge();
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        InputStream stream = request.getInputStream();
        while (true) {
            int count = stream.read(buffer, 0, Math.min(buffer.length, MAX_JSON_BYTES + 1 - content.size()));
            if (count < 0) break;
            if (count == 0) continue;
            content.write(buffer, 0, count);
            if (content.size() > MAX_JSON_BYTES) throw tooLarge();
        }
        return new JsonBodyRequest(request, content.toByteArray());
    }

    private static String canonicalPath(HttpServletRequest request) {
        try {
            String path = URI.create(request.getRequestURI()).getPath();
            String context = request.getContextPath();
            if (context != null && !context.isEmpty() && path.startsWith(context)) path = path.substring(context.length());
            if (path.indexOf('\\') >= 0) throw new IllegalArgumentException();
            ArrayDeque<String> segments = new ArrayDeque<>();
            for (String segment : path.split("/")) {
                int matrix = segment.indexOf(';');
                if (matrix >= 0) segment = segment.substring(0, matrix);
                if (segment.isEmpty() || ".".equals(segment)) continue;
                if ("..".equals(segment)) {
                    if (!segments.isEmpty()) segments.removeLast();
                } else segments.addLast(segment);
            }
            return "/" + String.join("/", segments);
        } catch (RuntimeException failure) {
            throw new ApiException(400, "INVALID_REQUEST", "The request path is invalid.");
        }
    }

    private static ApiException tooLarge() { return new ApiException(413, "REQUEST_TOO_LARGE", "The JSON request exceeds the 192 KiB limit."); }

    private static final class JsonBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;
        JsonBodyRequest(HttpServletRequest request, byte[] body) { super(request); this.body = body; }
        @Override public int getContentLength() { return body.length; }
        @Override public long getContentLengthLong() { return body.length; }
        @Override public ServletInputStream getInputStream() {
            ByteArrayInputStream bytes = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return bytes.read(); }
                @Override public int read(byte[] value, int offset, int length) { return bytes.read(value, offset, length); }
                @Override public boolean isFinished() { return bytes.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new IllegalStateException("Asynchronous body reads are not supported."); }
            };
        }
        @Override public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }
}
