package com.lingye.server.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestAdmissionTest {
    @Test
    void publishedRouteCacheManagementEndpointsDoNotEnterPublishedLane() {
        assertTrue(RequestAdmission.management("/api/cache/published/status"));
        assertTrue(RequestAdmission.management("/api/cache/published/refresh-all"));
        assertTrue(RequestAdmission.management("/api/apps/app-1/endpoints/ep-1/cache/refresh"));
    }
}
