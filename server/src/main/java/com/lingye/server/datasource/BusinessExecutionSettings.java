package com.lingye.server.datasource;

/** Read once by the Platform owner; credentials and published source snapshots are unaffected. */
public record BusinessExecutionSettings(SourceAdmission.Limits admission, int maximumPoolSize, int minimumIdle,
                                        int connectionWaitMs, int sourceRevisionCapacity) {
    public BusinessExecutionSettings {
        if (admission == null || maximumPoolSize < admission.total() || minimumIdle < 0 || minimumIdle > maximumPoolSize
                || connectionWaitMs < 1 || connectionWaitMs > 30_000
                || (long) sourceRevisionCapacity < (long) maximumPoolSize + admission.test())
            throw new IllegalArgumentException("Invalid business execution settings or insufficient connection pool capacity");
    }

    public int testPoolSize() { return admission.test(); }
    public int testRevisionCapacity() { return sourceRevisionCapacity - maximumPoolSize; }

    public static BusinessExecutionSettings configured() {
        return new BusinessExecutionSettings(SourceAdmission.Limits.configured(), setting("poolMax", "POOL_MAX", 8),
                setting("poolMinIdle", "POOL_MIN_IDLE", 0), setting("connectionWaitMs", "CONNECTION_WAIT_MS", 1000),
                setting("sourceRevisionCapacity", "SOURCE_REVISION_CAPACITY", 16));
    }

    static int setting(String property, String environment, int fallback) {
        String value = System.getProperty("lingye.business." + property);
        if (value == null || value.isBlank()) value = System.getenv("LINGYE_BUSINESS_" + environment);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
    }
}
