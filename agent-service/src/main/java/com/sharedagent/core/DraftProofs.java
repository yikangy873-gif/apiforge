package com.sharedagent.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Draft test proofs: an unsaved model configuration that passed a probe is remembered here, so saving
 * exactly that configuration records it as tested ("test first, then save"). In-memory only (the service
 * is single-instance), expires after 15 minutes, and holds key digests rather than keys.
 */
@Component
public class DraftProofs {
    static final Duration TTL = Duration.ofMinutes(15);
    static final int MAX_ENTRIES = 200;
    private final Clock clock;
    private final Map<String, Map<String, Instant>> proofs = new LinkedHashMap<>();

    public DraftProofs() { this(Clock.systemUTC()); }
    DraftProofs(Clock clock) { this.clock = clock; }

    /** Probed configuration identity: every field the probe depends on, plus a digest of the effective API key. */
    public static String fingerprint(JsonNode config, String apiKey, java.util.function.UnaryOperator<String> digest) {
        var parts = Json.MAPPER.createArrayNode()
                .add(config.path("protocol").asString("")).add(config.path("baseUrl").asString(""))
                .add(config.path("modelId").asString("")).add(config.path("authMode").asString(""))
                .add(config.path("outputMode").asString("")).add(config.path("timeoutSec").asInt())
                .add(config.path("maxOutputTokens").asInt()).add(config.path("reasoningEffort").asString(""))
                .add(digest.apply(apiKey == null ? "" : apiKey));
        return digest.apply(parts.toString());
    }

    /** scope is the profile id, or null for a connection that has not been created yet. */
    public synchronized void record(String scope, String fingerprint, String kind) {
        prune();
        proofs.computeIfAbsent(key(scope, fingerprint), k -> new HashMap<>()).put(kind, clock.instant());
        while (proofs.size() > MAX_ENTRIES) proofs.remove(proofs.keySet().iterator().next());
    }

    /** Both the connection and the output probe passed for this exact configuration within the TTL. */
    public synchronized boolean passedBoth(String scope, String fingerprint) {
        prune();
        var kinds = proofs.get(key(scope, fingerprint));
        return kinds != null && kinds.containsKey("connection") && kinds.containsKey("output");
    }

    public synchronized void forget(String scope, String fingerprint) { proofs.remove(key(scope, fingerprint)); }

    private static String key(String scope, String fingerprint) { return (scope == null ? "new" : "id:" + scope) + "\0" + fingerprint; }

    private void prune() {
        Instant oldest = clock.instant().minus(TTL);
        proofs.values().forEach(kinds -> kinds.values().removeIf(at -> at.isBefore(oldest)));
        proofs.values().removeIf(Map::isEmpty);
    }
}
