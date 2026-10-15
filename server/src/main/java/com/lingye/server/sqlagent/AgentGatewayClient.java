package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import tools.jackson.databind.JsonNode;
import static com.lingye.server.sqlagent.AgentJson.*;

/** Bounded asynchronous HTTP; the three-second deadline includes response body consumption. */
final class AgentGatewayClient implements AutoCloseable {
    private static final int RESPONSE_LIMIT = 192 * 1024;
    private final SqlAgentSettings settings;
    private final Semaphore permits = new Semaphore(2);
    private final Set<CompletableFuture<?>> active = ConcurrentHashMap.newKeySet();
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3)).build();
    AgentGatewayClient(SqlAgentSettings settings) { this.settings = settings; }
    JsonNode create(String key, JsonNode body) { return call("POST", "", key, body, body.path("resourceRef").asString()); }
    JsonNode get(String id, String resource) { return call("GET", "/" + id, null, null, resource); }
    void cancel(String id, String resource) { call("POST", "/" + id + "/cancel", null, null, resource); }
    private JsonNode call(String method, String path, String key, JsonNode body, String resource) {
        if (!permits.tryAcquire()) throw busy();
        CompletableFuture<HttpResponse<byte[]>> future = null;
        try {
            String base = settings.baseUrl.toString().replaceAll("/+$", "");
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + "/v1/agents/sql-interface/tasks" + path))
                    .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer " + settings.credential)
                    .header("X-Agent-Tenant", settings.tenant).header("X-Agent-Actor", "local-developer")
                    .header("X-Agent-Resource", resource).header("Accept", "application/json");
            if (key != null) builder.header("Idempotency-Key", key);
            byte[] bytes = body == null ? new byte[0] : JSON.writeValueAsBytes(body);
            require(bytes.length <= REQUEST_LIMIT, "任务请求不能超过 144 KiB");
            if (body != null) builder.header("Content-Type", "application/json");
            builder.method(method, bytes.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
            future = client.sendAsync(builder.build(), ignored -> new LimitedBody()); active.add(future);
            HttpResponse<byte[]> response = future.get(3, TimeUnit.SECONDS);
            int status = response.statusCode();
            if (status == 204 && path.endsWith("/cancel")) return object();
            if (status < 200 || status >= 300) {
                throw switch (status) {
                    case 400 -> RuleException.bad("Agent 拒绝当前请求，请核对输入与合同");
                    case 404, 410 -> RuleException.notFound("任务不存在或已过期，请重新生成");
                    case 409 -> RuleException.conflict("Agent 上下文或任务状态已变化，请重新生成");
                    case 413 -> preAdmissionRejection(method, path, response.body());
                    case 429 -> busy();
                    default -> unavailable();
                };
            }
            try { return parse(response.body()); } catch (RuntimeException error) { throw unavailable(); }
        } catch (RuleException error) { throw error; }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (ExecutionException | TimeoutException | RuntimeException error) { throw unavailable(); }
        finally { if (future != null) { active.remove(future); if (!future.isDone()) future.cancel(true); } permits.release(); }
    }
    private static RuleException preAdmissionRejection(String method, String path, byte[] response) {
        // Only this documented create rejection proves that no task or idempotency record was written.
        if ("POST".equals(method) && path.isEmpty()) {
            try {
                if ("CLARIFICATION_HISTORY_LIMIT".equals(parse(response).path("code").asString()))
                    return new RuleException(413, "澄清历史和任务上下文过大，请缩短本轮回答后重试，或整理需求后新建任务；上一轮仍可查看。",
                            null, null, null, null, "CLARIFICATION_HISTORY_LIMIT");
            } catch (RuntimeException ignored) { /* An ambiguous response cannot release a frozen request. */ }
        }
        return unavailable();
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return result; }
        public void onSubscribe(Flow.Subscription subscription) { this.subscription = subscription; subscription.request(1); }
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer buffer : items) {
                if (buffer.remaining() > RESPONSE_LIMIT - bytes.size()) { subscription.cancel(); result.completeExceptionally(new IllegalArgumentException("response limit")); return; }
                byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        public void onError(Throwable error) { result.completeExceptionally(error); }
        public void onComplete() { result.complete(bytes.toByteArray()); }
    }
    public void close() { active.forEach(f -> f.cancel(true)); client.shutdownNow(); }
}
