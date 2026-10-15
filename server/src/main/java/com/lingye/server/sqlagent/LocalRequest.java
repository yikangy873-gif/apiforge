package com.lingye.server.sqlagent;

/** Socket peer and original headers only. Forwarded headers are deliberately not accepted. */
public record LocalRequest(String remoteAddress, String host, String origin, String csrfToken) {}
