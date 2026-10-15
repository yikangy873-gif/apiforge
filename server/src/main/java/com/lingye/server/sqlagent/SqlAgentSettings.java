package com.lingye.server.sqlagent;

import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Deployment-only settings. Never serialize this object, which contains the service credential. */
public final class SqlAgentSettings {
    final boolean enabled;
    final URI baseUrl;
    final String credential, tenant, consoleUrl;
    final Set<String> origins;
    private SqlAgentSettings(boolean enabled, URI baseUrl, String credential, String tenant, String consoleUrl, Set<String> origins) {
        this.enabled = enabled; this.baseUrl = baseUrl; this.credential = credential; this.tenant = tenant; this.consoleUrl = consoleUrl; this.origins = origins;
    }
    public static SqlAgentSettings configured() { return from(System.getenv()); }
    public static SqlAgentSettings from(Map<String, String> environment) {
        URI base = safeUrl(environment.get("LINGYE_AGENT_URL"));
        String credential = environment.getOrDefault("LINGYE_AGENT_CREDENTIAL", "");
        String tenant = environment.getOrDefault("LINGYE_AGENT_TENANT", "local");
        URI console = safeUrl(environment.get("LINGYE_AGENT_CONSOLE_URL"));
        Set<String> origins = Arrays.stream(environment.getOrDefault("LINGYE_SQL_AGENT_ORIGINS", "").split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).filter(s -> {
                    URI uri = safeUrl(s); return uri != null && (uri.getRawPath() == null || uri.getRawPath().isEmpty());
                }).collect(Collectors.toUnmodifiableSet());
        boolean enabled = "local-single-user".equals(environment.get("LINGYE_SQL_AGENT_MODE")) && base != null
                && !credential.isBlank() && credential.length() <= 4096 && credential.chars().noneMatch(c -> c < 32 || c == 127)
                && !tenant.isBlank() && tenant.length() <= 128 && tenant.chars().noneMatch(c -> c < 32 || c == 127);
        return new SqlAgentSettings(enabled, base, credential, tenant, console == null ? null : console.toString(), origins);
    }
    private static URI safeUrl(String value) {
        if (value == null || value.isBlank() || value.length() > 2048) return null;
        try {
            URI uri = URI.create(value);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) return null;
            return uri;
        } catch (IllegalArgumentException error) { return null; }
    }
    @Override public String toString() { return "SqlAgentSettings[enabled=" + enabled + "]"; }
}
