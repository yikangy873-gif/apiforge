package com.sharedagent.model;

/** Immutable credentials and model settings for one call; never expose this type in an API response. */
public record ModelEndpoint(String protocol, String baseUrl, String modelId, String authMode, String apiKey,
                            String outputMode, int timeoutSec, int maxOutputTokens, String reasoningEffort) {
    @Override public String toString() { return "ModelEndpoint[configuration redacted]"; }
}
