package com.lingye.server.datasource;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BusinessExecutionSettingsTest {
    @Test void sourceLimitsPreservePublishedAndTestReservations() {
        assertThrows(IllegalArgumentException.class, () -> new SourceAdmission.Limits(6, 5, 5, 2, Duration.ofMillis(200)));
        assertThrows(IllegalArgumentException.class, () -> new SourceAdmission.Limits(6, 6, 2, 2, Duration.ofMillis(200)));
        assertThrows(IllegalArgumentException.class, () -> new SourceAdmission.Limits(6, 4, 2, -1, Duration.ofMillis(200)));
        assertThrows(IllegalArgumentException.class, () -> new SourceAdmission.Limits(6, 4, 2, 2, Duration.ofHours(1)));
        var limits = new SourceAdmission.Limits(6, 4, 2, 2, Duration.ofMillis(200));
        assertDoesNotThrow(() -> limits.validatePublishedCapacity(16));
        assertThrows(IllegalArgumentException.class, () -> limits.validatePublishedCapacity(6));
    }

    @Test void poolConfigurationCannotEraseReservedExecutionCapacity() {
        var limits = new SourceAdmission.Limits(6, 4, 2, 2, Duration.ofMillis(200));
        assertThrows(IllegalArgumentException.class, () -> new BusinessExecutionSettings(limits, 4, 0, 1000, 16));
        assertThrows(IllegalArgumentException.class, () -> new BusinessExecutionSettings(limits, 8, 0, 0, 16));
        assertThrows(IllegalArgumentException.class, () -> new BusinessExecutionSettings(limits, 8, 0, 1000, 4));
        assertThrows(IllegalArgumentException.class, () -> new BusinessExecutionSettings(limits, 8, 0, 1000, 8));
        assertThrows(IllegalArgumentException.class, () -> new BusinessExecutionSettings(limits, 8, 0, 1000, 9));
        assertDoesNotThrow(() -> new BusinessExecutionSettings(limits, 8, 0, 1000, 10));
        assertDoesNotThrow(() -> new BusinessExecutionSettings(limits, 8, 0, 1000, 16));
    }
}
