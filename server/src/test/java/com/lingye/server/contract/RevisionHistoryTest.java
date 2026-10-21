package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class RevisionHistoryTest {
    private final ObjectMapper json = new ObjectMapper();

    private static Platform.Endpoint endpoint() {
        Platform.Endpoint endpoint = new Platform.Endpoint("e", "a", "e", "/e", "POST", "application/json", null, "",
                List.of(), "", 5, 1000, 1, "2026-10-21T00:00:00+08:00");
        endpoint.revisionHistory = new ArrayList<>();
        return endpoint;
    }

    private static Platform.PublishedSnapshot snap(String revisionId, Long number) {
        Platform.PublishedSnapshot snap = new Platform.PublishedSnapshot(revisionId, "stamp", "POST", "/e", "application/json", null, "",
                List.of(), 5, 1000, 1, "rows", "", "0000", "成功", "9999", "失败", "", "legacy");
        snap.revisionNumber = number;
        return snap;
    }

    @Test void archivesEachRevisionOnceAndKeepsTheNewestFifty() {
        Platform.Endpoint endpoint = endpoint();
        AtomicInteger built = new AtomicInteger();
        RevisionHistory.remember(endpoint, "r1", () -> { built.incrementAndGet(); return snap("r1", 1L); });
        RevisionHistory.remember(endpoint, "r1", () -> { built.incrementAndGet(); return snap("r1", 1L); });
        assertEquals(1, endpoint.revisionHistory.size());
        assertEquals(1, built.get(), "已归档的修订不再生成快照");
        for (int i = 2; i <= 60; i++) { String id = "r" + i; RevisionHistory.remember(endpoint, id, () -> snap(id, null)); }
        assertEquals(RevisionHistory.CAP, endpoint.revisionHistory.size());
        assertEquals("r11", endpoint.revisionHistory.get(0).revisionId);
        assertNotNull(RevisionHistory.find(endpoint, "r60"));
        assertNull(RevisionHistory.find(endpoint, "r1"));
    }

    @Test void numbersKeepValidOnesFillGapsAndAllocateAfterTheMaximum() throws Exception {
        Platform.Endpoint endpoint = endpoint();
        endpoint.revisionHistory.add(snap("a", 2L));
        endpoint.revisionHistory.add(snap("b", 2L));
        endpoint.revisionHistory.add(snap("c", null));
        endpoint.revisionId = "c";
        endpoint.lastTest = "{\"revisionId\":\"b\",\"testedRevisionId\":\"c\"}";
        RevisionHistory.assignNumbers(endpoint);
        assertEquals(List.of(2L, 1L, 3L), endpoint.revisionHistory.stream().map(s -> s.revisionNumber).toList(), "重复号让给先出现者，其余补最小空号");
        assertEquals(3L, endpoint.revisionNumber);
        assertEquals(1, json.readTree(endpoint.lastTest).path("revisionNumber").asInt());
        assertEquals(4L, RevisionHistory.allocateNext(endpoint));
        assertEquals(4L, endpoint.revisionSeq);
    }

    @Test void rowVersionsRejectStaleAndInvalidValues() throws Exception {
        RowVersions.requireCurrent(json.readTree("{\"rowVersion\":3}"), 3);
        RuleException stale = assertThrows(RuleException.class, () -> RowVersions.requireCurrent(json.readTree("{\"rowVersion\":2}"), 3));
        assertEquals(409, stale.status);
        assertThrows(RuleException.class, () -> RowVersions.requireCurrent(json.readTree("{\"rowVersion\":3,\"row_version\":2}"), 3));
        assertThrows(RuleException.class, () -> RowVersions.requireCurrent(json.readTree("{\"rowVersion\":0}"), 3));
        assertEquals(4L, RowVersions.next(3));
        assertThrows(RuleException.class, () -> RowVersions.next(CatalogCodec.MAX_SAFE_REVISION));
        assertEquals(7L, RowVersions.stored(json.readTree("{}"), 7));
    }
}
