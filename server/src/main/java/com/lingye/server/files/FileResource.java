package com.lingye.server.files;

/** Public metadata returned after upload; file bytes never appear in this object. */
public record FileResource(
        String id,
        String filename,
        String contentType,
        long size,
        String sha256,
        String createdAt,
        String downloadUrl) {}
