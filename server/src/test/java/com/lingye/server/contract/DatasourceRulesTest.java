package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DatasourceRulesTest {
    private static DatasourceRules.Draft draft(String password) {
        return new DatasourceRules.Draft("pg", "postgresql", "127.0.0.1", 5432, "db", "public", "u", password, "sslmode=disable");
    }

    @Test void optionsAcceptOnlyKnownKeys() {
        assertEquals(Map.of("sslmode", "require", "connectTimeout", "5"), DatasourceRules.parseOptions("sslmode=require; connectTimeout=5"));
        assertEquals(Map.of(), DatasourceRules.parseOptions(" "));
        assertThrows(RuleException.class, () -> DatasourceRules.parseOptions("password=x"));
        assertThrows(RuleException.class, () -> DatasourceRules.parseOptions("sslmode"));
    }

    @Test void fingerprintCoversPasswordButNotName() {
        assertEquals(DatasourceRules.fingerprint(draft("a")),
                DatasourceRules.fingerprint(new DatasourceRules.Draft("renamed", "postgresql", "127.0.0.1", 5432, "db", "public", "u", "a", "sslmode=disable")));
        assertNotEquals(DatasourceRules.fingerprint(draft("a")), DatasourceRules.fingerprint(draft("b")));
    }

    @Test void proofsOnlyCountForTheSameConfigurationAfterInvalidation() {
        ConnectionProofs proofs = new ConnectionProofs();
        Instant invalidated = Instant.parse("2026-10-21T00:00:00Z");
        proofs.record(draft("a"), invalidated.minusSeconds(10));
        assertNull(proofs.after(draft("a"), invalidated), "作废之前的证明不能恢复连接");
        proofs.record(draft("a"), invalidated.plusSeconds(10));
        assertNotNull(proofs.after(draft("a"), invalidated));
        assertNull(proofs.after(draft("b"), null), "口令不同即不同配置");

        Platform.Source source = new Platform.Source("s", draft("a"), "now");
        proofs.apply(source, draft("a"), ZoneId.of("Asia/Taipei"), DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        assertEquals("connected", source.status);
        assertEquals("2026-10-21T08:00:10+08:00", source.connectedAt);
        for (int i = 0; i < 300; i++) proofs.record(draft("x" + i), invalidated);
        assertNull(proofs.after(draft("a"), null), "最多保留 256 条，最早的被淘汰");
    }
}
