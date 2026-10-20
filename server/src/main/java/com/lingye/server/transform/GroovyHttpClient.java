package com.lingye.server.transform;

import com.lingye.server.RuleException;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.databind.json.JsonMapper;

/** Explicit-origin, bounded HTTP capability. It never inherits incoming headers, cookies or credentials. */
public final class GroovyHttpClient implements AutoCloseable {
    private static final int MAX_BODY = 262_144;
    private static final int MAX_HEADERS = 16_384;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");
    private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "connection", "transfer-encoding",
            "upgrade", "expect", "trailer", "te", "keep-alive", "proxy-authorization", "proxy-authenticate", "proxy-connection");
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).maxStringLength(MAX_BODY).maxNumberLength(1000).build())
            .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(16).build()).build()).build();

    public record Settings(Set<String> allowedOrigins, int timeoutMillis) {
        public Settings(Set<String> allowedOrigins) { this(allowedOrigins, 5000); }
        public Settings {
            if (timeoutMillis < 1 || timeoutMillis > 5000) throw new IllegalArgumentException("HTTP timeout must be between 1 and 5000 ms");
            Objects.requireNonNull(allowedOrigins);
            Set<String> normalized = new HashSet<>();
            for (String value : allowedOrigins) {
                try {
                    URI uri = URI.create(value);
                    if (uri.getRawPath()!=null && !uri.getRawPath().isEmpty() || uri.getRawQuery()!=null) throw new IllegalArgumentException();
                    normalized.add(origin(uri));
                } catch (RuntimeException error) {
                    throw new IllegalArgumentException("HTTP allowed origins must be exact http(s) origins without paths, credentials or wildcards");
                }
            }
            allowedOrigins = Set.copyOf(normalized);
        }
        public static Settings configured() {
            String configured = System.getenv("LINGYE_GROOVY_HTTP_ALLOWED_ORIGINS");
            if (configured == null || configured.isBlank()) return new Settings(Set.of());
            return new Settings(new HashSet<>(Arrays.stream(configured.split(",", -1)).map(String::trim).toList()));
        }
    }

    private final Settings settings;
    private final CloseableHttpClient client;
    private final ThreadPoolExecutor workers;
    private final Set<HttpUriRequestBase> activeRequests = ConcurrentHashMap.newKeySet();
    private final Set<Future<?>> activeTasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public GroovyHttpClient(Settings settings) {
        this.settings = Objects.requireNonNull(settings);
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(8).setMaxConnPerRoute(8)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofMilliseconds(settings.timeoutMillis())).build())
                .setConnectionFactory(ManagedHttpClientConnectionFactory.builder()
                        .http1Config(Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(8192).build()).build()).build();
        client = HttpClients.custom().setConnectionManager(connections)
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement()
                .disableAuthCaching().disableContentCompression().build();
        AtomicInteger number = new AtomicInteger();
        workers = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "lingye-groovy-http-" + number.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    public GroovyResponseTransform.HttpInvoker invoker(long deadlineNanos, boolean allowCalls, boolean readOnly) {
        AtomicInteger calls = new AtomicInteger();
        return options -> {
            if (!allowCalls) throw failure(400, "EXTERNAL_CALL_CONFIRMATION_REQUIRED", "测试外部 HTTP 调用需要显式确认");
            if (closed.get()) throw failure(503, "EXTERNAL_HTTP_CLOSED", "外部 HTTP 客户端已关闭");
            if (calls.incrementAndGet()>4) throw failure(400, "EXTERNAL_HTTP_CALL_LIMIT", "每次脚本最多调用 4 次外部 HTTP");
            return request(options, deadlineNanos, readOnly);
        };
    }

    private Map<String,Object> request(Map<String,Object> options, long deadlineNanos, boolean readOnly) {
        long started = System.nanoTime();
        long remaining = deadlineNanos - started;
        if (remaining <= 0) throw timeout();
        long callDeadline = started + Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(settings.timeoutMillis()));
        if (options == null || !Set.of("method", "url", "headers", "body").containsAll(options.keySet())) throw invalid("HTTP 请求选项不受支持");
        Object rawMethod = options.get("method");
        if (!(rawMethod instanceof String method) || !METHODS.contains(method)) throw invalid("HTTP 方法仅支持 GET、POST、PUT、DELETE");
        if (readOnly && !method.equals("GET")) throw invalid("GET 接口只允许发出 GET 请求");
        if (method.equals("GET") && options.containsKey("body")) throw invalid("GET 请求不能携带 body");
        URI uri;
        try {
            if (!(options.get("url") instanceof String url) || url.length()>8192) throw new IllegalArgumentException();
            uri = URI.create(url);
            if (!settings.allowedOrigins().contains(origin(uri))) throw new IllegalArgumentException();
        } catch (RuntimeException error) { throw invalid("HTTP 地址未列入允许的精确 origin 或格式无效"); }
        HttpUriRequestBase request = new HttpUriRequestBase(method, uri);
        long timeoutMillis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(callDeadline-System.nanoTime()));
        request.setConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofMilliseconds(timeoutMillis))
                .setResponseTimeout(Timeout.ofMilliseconds(timeoutMillis)).setAuthenticationEnabled(false)
                .setRedirectsEnabled(false).setContentCompressionEnabled(false).build());
        copyHeaders(options.get("headers"), request);
        if (options.containsKey("body")) {
            Object body = options.get("body");
            checkJson(body, 0, new int[]{200_000});
            byte[] encoded;
            try {
                BoundedOutput output = new BoundedOutput(MAX_BODY);
                JSON.writeValue(output, body);
                encoded = output.toByteArray();
            } catch (RuntimeException error) { throw invalid("HTTP 请求 JSON 无效或超过 256 KiB"); }
            request.setEntity(new ByteArrayEntity(encoded, ContentType.APPLICATION_JSON));
        }
        if (System.nanoTime() >= callDeadline) throw timeout();
        activeRequests.add(request);
        Future<Map<String,Object>> task = null;
        try {
            if (closed.get()) throw failure(503, "EXTERNAL_HTTP_CLOSED", "外部 HTTP 客户端已关闭");
            task = workers.submit(() -> execute(request, callDeadline));
            activeTasks.add(task);
            if (closed.get()) { request.cancel(); task.cancel(true); throw failure(503, "EXTERNAL_HTTP_CLOSED", "外部 HTTP 客户端已关闭"); }
            long waitNanos = callDeadline-System.nanoTime();
            if (waitNanos <= 0) throw new TimeoutException();
            return task.get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) { throw timeout(); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw failure(504, "EXTERNAL_HTTP_CANCELLED", "外部 HTTP 调用已取消"); }
        catch (RejectedExecutionException error) { throw failure(503, "EXTERNAL_HTTP_BUSY", "外部 HTTP 并发调用已达上限"); }
        catch (CancellationException error) { throw failure(503, "EXTERNAL_HTTP_CANCELLED", "外部 HTTP 调用已取消"); }
        catch (ExecutionException error) {
            if (error.getCause() instanceof RuleException rule) throw rule;
            // Deliberately omit underlying errors: transport exceptions can include URI query credentials.
            throw failure(502, "EXTERNAL_HTTP_FAILED", "外部 HTTP 调用失败");
        } finally {
            request.cancel();
            if (task != null) { task.cancel(true); activeTasks.remove(task); }
            activeRequests.remove(request);
        }
    }

    @SuppressWarnings("deprecation")
    private Map<String,Object> execute(HttpUriRequestBase request, long deadline) throws IOException {
        // CloseMode.IMMEDIATE avoids draining a malicious response after a size/status rejection.
        try (var response = client.execute(request)) {
            try {
                int status = response.getCode();
                if (status >= 300 && status <= 399) throw failure(502, "EXTERNAL_HTTP_REDIRECT_BLOCKED", "外部 HTTP 重定向已拒绝");
                Map<String,Object> headers = new LinkedHashMap<>();
                int headerBytes = 0;
                for (Header header : response.getHeaders()) {
                    headerBytes += header.getName().length() + header.getValue().getBytes(StandardCharsets.UTF_8).length;
                    if (headerBytes > MAX_HEADERS) throw invalid("HTTP 响应头超过 16 KiB");
                    String name = header.getName().toLowerCase(Locale.ROOT);
                    @SuppressWarnings("unchecked") List<String> values = (List<String>)headers.computeIfAbsent(name, ignored -> new ArrayList<String>());
                    values.add(header.getValue());
                }
                Object body = null;
                var entity = response.getEntity();
                if (entity != null) {
                    if (entity.getContentLength()>MAX_BODY) throw invalid("HTTP 响应超过 256 KiB");
                    BoundedOutput output = new BoundedOutput(MAX_BODY);
                    InputStream input = entity.getContent();
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count=input.read(buffer))!=-1) {
                        if (System.nanoTime()>=deadline) throw timeout();
                        output.write(buffer,0,count);
                    }
                    byte[] bytes = output.toByteArray();
                    String contentType = Optional.ofNullable(entity.getContentType()).orElse("").split(";",2)[0].trim().toLowerCase(Locale.ROOT);
                    if (bytes.length>0 && (contentType.equals("application/json") || contentType.endsWith("+json"))) {
                        try { body = JSON.readValue(bytes, Object.class); checkJson(body,0,new int[]{200_000}); }
                        catch (RuntimeException error) { throw invalid("外部 HTTP 返回无效或过深的 JSON"); }
                    } else body = new String(bytes, StandardCharsets.UTF_8);
                }
                Map<String,Object> result = new LinkedHashMap<>();
                result.put("status", status); result.put("headers", headers); result.put("body", body);
                return result;
            } finally { response.close(CloseMode.IMMEDIATE); }
        }
    }

    private static void copyHeaders(Object raw, HttpUriRequestBase request) {
        if (raw == null) return;
        if (!(raw instanceof Map<?,?> headers) || headers.size()>64) throw invalid("HTTP headers 必须为最多 64 项的对象");
        int bytes = 0;
        Set<String> names = new HashSet<>();
        for (var entry : headers.entrySet()) {
            if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof String value)
                    || !name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")
                    || RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT)) || !names.add(name.toLowerCase(Locale.ROOT))
                    || value.chars().anyMatch(c -> c<32 || c>126)) throw invalid("HTTP 请求头名称或值不受支持");
            bytes += name.length()+value.length();
            if (bytes>MAX_HEADERS) throw invalid("HTTP 请求头超过 16 KiB");
            request.setHeader(name,value);
        }
    }
    private static String origin(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme==null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || host==null || uri.getRawUserInfo()!=null || uri.getRawFragment()!=null || uri.getPort()==0 || uri.getPort()>65535
                || uri.toString().contains("*")) throw new IllegalArgumentException();
        int port = uri.getPort()==-1 ? (scheme.equalsIgnoreCase("https")?443:80) : uri.getPort();
        return scheme.toLowerCase(Locale.ROOT)+"://"+host.toLowerCase(Locale.ROOT)+":"+port;
    }
    private static void checkJson(Object value, int depth, int[] nodes) {
        if (depth>16 || --nodes[0]<0) throw invalid("HTTP JSON 超过深度或复杂度限制");
        if (value==null || value instanceof Boolean) return;
        if (value instanceof String text) { if (text.length()>MAX_BODY) throw invalid("HTTP JSON 字符串过长"); return; }
        if (value instanceof Number number) {
            if (number.toString().length()>1000 || number instanceof Double d && !Double.isFinite(d) || number instanceof Float f && !Float.isFinite(f)) throw invalid("HTTP JSON 数字不受支持");
            return;
        }
        if (value instanceof Map<?,?> map) {
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String name) || name.length()>128) throw invalid("HTTP JSON 字段名不受支持");
                checkJson(entry.getValue(),depth+1,nodes);
            }
        } else if (value instanceof List<?> list) { for (Object item : list) checkJson(item,depth+1,nodes); }
        else throw invalid("HTTP body 仅允许 JSON 数据类型");
    }
    private static final class BoundedOutput extends ByteArrayOutputStream {
        private final int max;
        BoundedOutput(int max) { this.max=max; }
        @Override public synchronized void write(int value) { if (count>=max) throw invalid("HTTP 数据超过 256 KiB"); super.write(value); }
        @Override public synchronized void write(byte[] value,int offset,int length) { if (length>max-count) throw invalid("HTTP 数据超过 256 KiB"); super.write(value,offset,length); }
    }
    private static RuleException invalid(String message) { return failure(400, "EXTERNAL_HTTP_VALIDATION", message); }
    private static RuleException timeout() { return failure(504, "EXTERNAL_HTTP_TIMEOUT", "外部 HTTP 调用超过截止时间"); }
    private static RuleException failure(int status,String code,String message) { return new RuleException(status,message,"responseScript",null,null,null,code); }
    @Override public void close() {
        if (!closed.compareAndSet(false,true)) return;
        activeRequests.forEach(HttpUriRequestBase::cancel);
        activeTasks.forEach(task -> task.cancel(true));
        workers.shutdownNow();
        client.close(CloseMode.IMMEDIATE);
    }
}
