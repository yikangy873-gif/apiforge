package com.sharedagent.model;

import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Protocol-only client. It has no tools, provider fallback, retry loop, or application-specific schema. */
public final class ModelClient {
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private static final int MAX_RESPONSE_BYTES = 128 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128)
                            .maxStringLength(MAX_RESPONSE_BYTES).maxNumberLength(1000).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private final Set<Origin> allowedOrigins;
    private final HttpClient http;

    /** An empty allowlist deliberately denies all outbound model requests. */
    public ModelClient(Set<String> allowedOrigins) {
        if (allowedOrigins == null) throw configurationError();
        Set<Origin> origins = new HashSet<>();
        for (String value : allowedOrigins) {
            URI uri = parseBaseUri(value);
            if (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) throw configurationError();
            origins.add(origin(uri));
        }
        this.allowedOrigins = Set.copyOf(origins);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public void validateEndpoint(ModelEndpoint endpoint) {
        if (endpoint == null
                || !("chat_completions".equals(endpoint.protocol()) || "responses".equals(endpoint.protocol()))
                || !("bearer".equals(endpoint.authMode()) || "none".equals(endpoint.authMode()))
                || !("json_schema".equals(endpoint.outputMode()) || "json_object".equals(endpoint.outputMode())
                     || "text".equals(endpoint.outputMode()))
                || endpoint.modelId() == null || endpoint.modelId().isBlank()
                || endpoint.modelId().length() > 512 || hasControlCharacter(endpoint.modelId())
                || endpoint.timeoutSec() < 5 || endpoint.timeoutSec() > 45
                || endpoint.maxOutputTokens() < 256 || endpoint.maxOutputTokens() > 16384) {
            throw configurationError();
        }
        String effort = endpoint.reasoningEffort();
        if (effort != null && !effort.isEmpty()
                && !("low".equals(effort) || "medium".equals(effort) || "high".equals(effort))) {
            throw configurationError();
        }
        if ("bearer".equals(endpoint.authMode()) && !validBearerCredential(endpoint.apiKey())) {
            throw configurationError();
        }
        URI uri = parseBaseUri(endpoint.baseUrl());
        if (!allowedOrigins.contains(origin(uri))) {
            throw new ModelException("MODEL_TARGET_NOT_ALLOWED", "Model destination is not allowed by this deployment.");
        }
    }

    /**
     * Returns one strictly parsed JSON object. Schema/semantic validation belongs to the calling capability.
     * Interruption cancels the pending HTTP exchange and is propagated so task cancellation is distinguishable.
     */
    public JsonNode generate(ModelEndpoint endpoint, String systemPrompt, String userPrompt,
                             JsonNode outputSchema, Instant deadline) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Model call interrupted.");
        validateEndpoint(endpoint);
        if (deadline == null || systemPrompt == null || userPrompt == null) throw configurationError();
        Duration remaining = Duration.between(Instant.now(), deadline);
        Duration configured = Duration.ofSeconds(endpoint.timeoutSec());
        Duration budget = remaining.compareTo(configured) < 0 ? remaining : configured;
        if (budget.isNegative() || budget.isZero()) throw timeoutError();
        long stopAt = System.nanoTime() + budget.toNanos();

        HttpRequest request;
        try {
            byte[] body = JSON.writeValueAsBytes(requestBody(endpoint, systemPrompt, userPrompt, outputSchema));
            String base = endpoint.baseUrl().replaceAll("/+$", "");
            String suffix = "responses".equals(endpoint.protocol()) ? "/responses" : "/chat/completions";
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + suffix))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "identity")
                    .timeout(Duration.ofNanos(remainingNanos(stopAt)))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            if ("bearer".equals(endpoint.authMode())) builder.header("Authorization", "Bearer " + endpoint.apiKey());
            request = builder.build();
        } catch (ModelException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw configurationError();
        }

        CompletableFuture<HttpResponse<byte[]>> pending;
        try {
            pending = http.sendAsync(request, ModelClient::boundedResponse);
        } catch (RuntimeException failure) {
            throw transportError();
        }
        try {
            HttpResponse<byte[]> response = pending.get(remainingNanos(stopAt), TimeUnit.NANOSECONDS);
            remainingNanos(stopAt);
            JsonNode envelope = parseObject(response.body(), "MODEL_RESPONSE_INVALID", "Model returned an invalid protocol response.");
            if (envelope.hasNonNull("error")) {
                throw new ModelException("MODEL_UPSTREAM_ERROR", "Model provider reported an error.");
            }
            String content = "responses".equals(endpoint.protocol()) ? responseText(envelope) : chatText(envelope);
            byte[] output = content.getBytes(StandardCharsets.UTF_8);
            if (output.length > MAX_OUTPUT_BYTES) {
                throw new ModelException("MODEL_OUTPUT_TOO_LARGE", "Model output exceeded the allowed size.");
            }
            String json = content.strip();
            int firstNewline = json.indexOf('\n');
            if (firstNewline >= 0 && json.endsWith("\n```")) {
                String opening = json.substring(0, firstNewline).stripTrailing();
                if (opening.equals("```json") || opening.equals("```"))
                    json = json.substring(firstNewline + 1, json.length() - 4);
            }
            JsonNode result;
            try {
                result = parseObject(json.getBytes(StandardCharsets.UTF_8), "MODEL_OUTPUT_INVALID", "Model output must be exactly one valid JSON object.");
            } catch (ModelException invalid) {
                throw new ModelException(invalid.code(), invalid.getMessage(), json);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Model call interrupted.");
            remainingNanos(stopAt);
            return result;
        } catch (InterruptedException failure) {
            pending.cancel(true);
            throw failure;
        } catch (TimeoutException failure) {
            pending.cancel(true);
            throw timeoutError();
        } catch (ExecutionException failure) {
            throw classifiedFailure(failure);
        } catch (ModelException failure) {
            pending.cancel(true);
            throw failure;
        } catch (RuntimeException failure) {
            pending.cancel(true);
            throw transportError();
        }
    }

    private static ObjectNode requestBody(ModelEndpoint endpoint, String system, String user, JsonNode schema) {
        ObjectNode body = JSON.createObjectNode().put("model", endpoint.modelId()).put("stream", false);
        ObjectNode format = JSON.createObjectNode().put("type", endpoint.outputMode());
        boolean responses = "responses".equals(endpoint.protocol());
        if ("json_schema".equals(endpoint.outputMode())) {
            if (schema == null || !schema.isObject()) throw configurationError();
            ObjectNode specification = JSON.createObjectNode().put("name", "agent_output").put("strict", true);
            specification.set("schema", schema);
            if (responses) format.setAll(specification);
            else format.set("json_schema", specification);
        }
        if (responses) {
            body.put("instructions", system).put("input", user).put("max_output_tokens", endpoint.maxOutputTokens());
            body.set("text", JSON.createObjectNode().set("format", format));
            if (endpoint.reasoningEffort() != null && !endpoint.reasoningEffort().isEmpty()) {
                body.set("reasoning", JSON.createObjectNode().put("effort", endpoint.reasoningEffort()));
            }
        } else {
            body.set("messages", JSON.createArrayNode()
                    .add(JSON.createObjectNode().put("role", "system").put("content", system))
                    .add(JSON.createObjectNode().put("role", "user").put("content", user)));
            body.put("max_completion_tokens", endpoint.maxOutputTokens());
            body.set("response_format", format);
            if (endpoint.reasoningEffort() != null && !endpoint.reasoningEffort().isEmpty()) {
                body.put("reasoning_effort", endpoint.reasoningEffort());
            }
        }
        return body;
    }

    private static HttpResponse.BodySubscriber<byte[]> boundedResponse(HttpResponse.ResponseInfo info) {
        if (info.statusCode() < 200 || info.statusCode() >= 300) {
            // Refuse redirects and error bodies at the headers; their contents never enter memory or diagnostics.
            return new BoundedBody(new ModelException("MODEL_UPSTREAM_ERROR", "Model provider returned HTTP " + info.statusCode() + "."));
        }
        try {
            if (info.headers().firstValueAsLong("Content-Length").orElse(0) > MAX_RESPONSE_BYTES) {
                return new BoundedBody(responseTooLarge());
            }
        } catch (NumberFormatException failure) {
            return new BoundedBody(invalidResponse());
        }
        if (!"identity".equalsIgnoreCase(info.headers().firstValue("Content-Encoding").orElse("identity"))) {
            return new BoundedBody(invalidResponse());
        }
        return new BoundedBody(null);
    }

    private static String chatText(JsonNode envelope) {
        JsonNode choices = envelope.path("choices");
        if (!choices.isArray() || choices.size() != 1) throw invalidResponse();
        JsonNode choice = choices.get(0);
        JsonNode message = choice.path("message");
        if (message.has("role") && !"assistant".equals(message.path("role").asText())) throw invalidResponse();
        if (message.hasNonNull("refusal")) throw refused();
        String finish = choice.path("finish_reason").asText();
        if ("content_filter".equals(finish)) throw refused();
        if (!"stop".equals(finish)) throw incomplete();
        if (message.hasNonNull("tool_calls") || message.hasNonNull("function_call")) throw invalidResponse();
        JsonNode content = message.path("content");
        if (!content.isTextual()) throw invalidResponse();
        return content.asText();
    }

    private static String responseText(JsonNode envelope) {
        if (!"completed".equals(envelope.path("status").asText()) || envelope.hasNonNull("incomplete_details")) {
            throw incomplete();
        }
        JsonNode outputs = envelope.path("output");
        if (!outputs.isArray() || outputs.isEmpty()) throw invalidResponse();
        StringBuilder content = new StringBuilder();
        for (JsonNode item : outputs) {
            String type = item.path("type").asText();
            if ("reasoning".equals(type)) {
                if (item.hasNonNull("status") && !"completed".equals(item.path("status").asText())) throw incomplete();
                continue;
            }
            if (!"message".equals(type) || !"assistant".equals(item.path("role").asText())) throw invalidResponse();
            if (!"completed".equals(item.path("status").asText())) throw incomplete();
            JsonNode parts = item.path("content");
            if (!parts.isArray() || parts.isEmpty()) throw invalidResponse();
            for (JsonNode part : parts) {
                String partType = part.path("type").asText();
                if ("refusal".equals(partType)) throw refused();
                if (!"output_text".equals(partType) || !part.path("text").isTextual()) throw invalidResponse();
                content.append(part.path("text").asText());
            }
        }
        return content.toString();
    }

    private static JsonNode parseObject(byte[] value, String code, String message) {
        try {
            JsonNode result = JSON.readTree(value);
            if (result == null || !result.isObject()) throw new ModelException(code, message + " JSON_OBJECT_REQUIRED");
            return result;
        } catch (ModelException failure) {
            throw failure;
        } catch (tools.jackson.core.JacksonException failure) {
            // Only numeric coordinates survive; never retain exception text, field paths, source or cause.
            var location = failure.getLocation();
            String coordinates = location == null ? "" : " line=" + location.getLineNr() + " column=" + location.getColumnNr();
            String original = failure.getOriginalMessage();
            String kind = original != null && (original.startsWith("Duplicate field") || original.startsWith("Duplicate Object property")) ? "DUPLICATE_KEY"
                    : original != null && original.startsWith("Trailing token") ? "TRAILING_CONTENT"
                    : original != null && original.startsWith("Unexpected character ('`'") ? "MARKDOWN_FENCE"
                    : original != null && original.contains("end-of-input") ? "UNEXPECTED_END"
                    : "INVALID_JSON";
            throw new ModelException(code, message + " JSON_SYNTAX reason=" + kind + coordinates);
        } catch (RuntimeException failure) {
            // Jackson exceptions can contain model-generated text. Never retain or expose them as a cause.
            throw new ModelException(code, message);
        }
    }

    private static URI parseBaseUri(String value) {
        if (value == null || value.isBlank() || value.length() > 2048 || !value.equals(value.strip())) throw configurationError();
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getRawPath().contains("\\") || !uri.normalize().equals(uri)) throw configurationError();
            String path = uri.getPath();
            if (path.contains("\\") || path.contains("\r") || path.contains("\n")) throw configurationError();
            for (String segment : path.split("/")) {
                if ("..".equals(segment) || ".".equals(segment)) throw configurationError();
            }
            return uri;
        } catch (URISyntaxException failure) {
            throw configurationError();
        }
    }

    private static Origin origin(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
        return new Origin(scheme, uri.getHost().toLowerCase(Locale.ROOT), port);
    }

    private static boolean validBearerCredential(String value) {
        if (value == null || value.isBlank() || value.length() > 8192) return false;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) <= 0x20 || value.charAt(i) >= 0x7f) return false;
        return true;
    }

    private static boolean hasControlCharacter(String value) {
        return value.chars().anyMatch(c -> Character.isISOControl(c));
    }

    private static long remainingNanos(long stopAt) {
        long value = stopAt - System.nanoTime();
        if (value <= 0) throw timeoutError();
        return value;
    }

    private static ModelException classifiedFailure(Throwable failure) {
        for (int depth = 0; failure != null && depth < 12; depth++, failure = failure.getCause()) {
            if (failure instanceof ModelException modelFailure) return modelFailure;
            if (failure instanceof HttpTimeoutException) return timeoutError();
        }
        return transportError();
    }

    private static ModelException configurationError() {
        return new ModelException("MODEL_CONFIGURATION_INVALID", "Model connection configuration is invalid.");
    }
    private static ModelException timeoutError() {
        return new ModelException("MODEL_TIMEOUT", "Model request exceeded its time budget.");
    }
    private static ModelException transportError() {
        return new ModelException("MODEL_TRANSPORT_ERROR", "Model provider could not be reached or the connection was interrupted.");
    }
    private static ModelException responseTooLarge() {
        return new ModelException("MODEL_RESPONSE_TOO_LARGE", "Model provider response exceeded the allowed size.");
    }
    private static ModelException invalidResponse() {
        return new ModelException("MODEL_RESPONSE_INVALID", "Model returned an invalid protocol response.");
    }
    private static ModelException refused() {
        return new ModelException("MODEL_REFUSED", "Model provider refused the request.");
    }
    private static ModelException incomplete() {
        return new ModelException("MODEL_INCOMPLETE", "Model provider did not complete the requested output.");
    }

    private record Origin(String scheme, String host, int port) { }

    /** Demand-driven subscription bounds actual bytes even when Content-Length is absent or dishonest. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> completed = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        BoundedBody(ModelException rejection) {
            if (rejection != null) completed.completeExceptionally(rejection);
        }

        @Override public CompletionStage<byte[]> getBody() { return completed; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null || completed.isDone()) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            if (completed.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    completed.completeExceptionally(responseTooLarge());
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable failure) {
            completed.completeExceptionally(transportError());
        }

        @Override public void onComplete() {
            completed.complete(bytes.toByteArray());
        }
    }
}
