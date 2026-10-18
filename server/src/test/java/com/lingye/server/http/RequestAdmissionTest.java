package com.lingye.server.http;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import static com.lingye.server.http.RequestAdmission.Lane.*;
import static org.junit.jupiter.api.Assertions.*;

class RequestAdmissionTest {
    @Test void everySqlExecutionPathHasItsOwnBudgetAndCustomRoutesSharePublishedBudget() {
        for (String path : List.of("/api/apps/a/endpoints/e/test", "/api/apps/a/endpoints/e/revisions/r/test",
                "/api/apps/a/sql-assets/s/test", "/api/datasources/test-connection")) {
            assertEquals(EXECUTION, RequestAdmission.lane("POST", path), path);
        }
        for (String path : List.of("/api/apps", "/api/apps/a/endpoints/e", "/api/apps/a/endpoints/e/publish",
                "/api/datasources/d", "/api/admin/call-logs", "/api/admin/infra/info", "/actuator/health", "/api/sql/analyze")) {
            assertEquals(MANAGEMENT, RequestAdmission.lane("POST", path), path);
        }
        for (String path : List.of("/api/sql/tables", "/api/datasources/d/tables", "/api/datasources/d/table-structure")) {
            assertEquals(METADATA, RequestAdmission.lane("GET", path), path);
        }
        for (String path : List.of("/api/open/app/endpoint", "/partner/order", "/api/partner/order", "/api/apps-other", "/", "/missing")) {
            assertEquals(PUBLISHED, RequestAdmission.lane("POST", path), path);
            assertEquals(PUBLISHED, RequestAdmission.lane("GET", path), path);
        }
    }

    @Test void independentPermitsReleaseOnlyOnceAndStopRejectsAllNewWork() {
        var admission = new RequestAdmission(new RequestAdmission.Limits(1, 1, 1, 1, Duration.ZERO));
        var live = admission.tryAcquire(PUBLISHED);
        assertNotNull(live);
        assertNull(admission.tryAcquire(PUBLISHED));
        try (var test = admission.tryAcquire(EXECUTION); var admin = admission.tryAcquire(MANAGEMENT); var metadata = admission.tryAcquire(METADATA)) {
            assertNotNull(test); assertNotNull(admin); assertNotNull(metadata);
            assertNull(admission.tryAcquire(EXECUTION));
            assertNull(admission.tryAcquire(MANAGEMENT));
            assertNull(admission.tryAcquire(METADATA));
        }
        assertFalse(admission.awaitDrained(Duration.ZERO));
        live.close(); live.close();
        assertTrue(admission.awaitDrained(Duration.ZERO));
        try (var next = admission.tryAcquire(PUBLISHED)) {
            assertNotNull(next);
            assertNull(admission.tryAcquire(PUBLISHED), "double close must not create extra capacity");
            admission.stopAccepting();
            for (var lane : RequestAdmission.Lane.values()) assertNull(admission.tryAcquire(lane));
            assertFalse(admission.awaitDrained(Duration.ofMillis(5)));
        }
        assertTrue(admission.awaitDrained(Duration.ZERO));
    }

    @Test void invalidLimitsFailAtStartupAndSystemConfigurationIsApplied() {
        assertThrows(IllegalArgumentException.class, () -> new RequestAdmission.Limits(0, 1, 1, 1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new RequestAdmission.Limits(1, 1, 1, 1, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> new RequestAdmission.Limits(1, 1, 1, 1, Duration.ofSeconds(301)));
        String key = "lingye.http.publishedLimit";
        String prior = System.getProperty(key);
        try {
            System.setProperty(key, "3");
            assertEquals(3, RequestAdmission.Limits.configured().published());
        } finally { if (prior == null) System.clearProperty(key); else System.setProperty(key, prior); }
    }

    @Test void publishedRouteCacheManagementEndpointsDoNotEnterPublishedLane() {
        assertTrue(RequestAdmission.management("/api/cache/published/status"));
        assertTrue(RequestAdmission.management("/api/cache/published/refresh-all"));
        assertTrue(RequestAdmission.management("/api/apps/app-1/endpoints/ep-1/cache/refresh"));
    }
}
