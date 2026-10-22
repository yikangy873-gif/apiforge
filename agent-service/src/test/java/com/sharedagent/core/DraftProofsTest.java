package com.sharedagent.core;

import com.sharedagent.security.Secrets;
import java.time.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class DraftProofsTest {
    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-10-22T06:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }
    final Secrets secrets = new Secrets(java.util.Base64.getEncoder().encodeToString(new byte[32]));

    ObjectNode config(String model) {
        return Json.object().put("protocol", "chat_completions").put("baseUrl", "http://127.0.0.1:3065/v1").put("modelId", model)
                .put("authMode", "bearer").put("outputMode", "json_schema").put("timeoutSec", 45).put("maxOutputTokens", 8192).put("reasoningEffort", "");
    }
    String print(ObjectNode config, String key) { return DraftProofs.fingerprint(config, key, secrets::hash); }

    @Test void savingRequiresBothProbesForTheSameConfigurationAndScope() {
        var proofs = new DraftProofs(new MutableClock());
        String qwen = print(config("Qwen3.8-Flash"), "k1");
        proofs.record("p1", qwen, "connection");
        assertFalse(proofs.passedBoth("p1", qwen), "只过了连接测试");
        proofs.record("p1", qwen, "output");
        assertTrue(proofs.passedBoth("p1", qwen));
        assertFalse(proofs.passedBoth("p2", qwen), "证明不能挪给别的连接");
        assertFalse(proofs.passedBoth(null, qwen), "也不能挪给新建连接");
        assertFalse(proofs.passedBoth("p1", print(config("deepseek"), "k1")), "改了模型就要重新测");
        assertFalse(proofs.passedBoth("p1", print(config("Qwen3.8-Flash"), "k2")), "换了密钥也要重新测");
        proofs.forget("p1", qwen);
        assertFalse(proofs.passedBoth("p1", qwen), "保存后证明作废");
    }

    @Test void fingerprintCoversEveryProbedField() {
        String base = print(config("m"), "k");
        assertEquals(base, print(config("m").put("name", "改名不影响"), "k"));
        assertEquals(base, print(config("m").put("enabled", true), "k"));
        for (var change : java.util.List.<java.util.function.Consumer<ObjectNode>>of(
                c -> c.put("protocol", "responses"), c -> c.put("baseUrl", "http://127.0.0.1:3066/v1"),
                c -> c.put("authMode", "none"), c -> c.put("outputMode", "json_object"), c -> c.put("timeoutSec", 30),
                c -> c.put("maxOutputTokens", 4096), c -> c.put("reasoningEffort", "low"))) {
            ObjectNode changed = config("m");
            change.accept(changed);
            assertNotEquals(base, print(changed, "k"), changed.toString());
        }
        assertFalse(print(config("m"), "sk-secret").contains("sk-secret"), "指纹里不能出现密钥原文");
    }

    @Test void proofsExpire() {
        var clock = new MutableClock();
        var proofs = new DraftProofs(clock);
        String print = print(config("m"), "k");
        proofs.record(null, print, "connection");
        proofs.record(null, print, "output");
        assertTrue(proofs.passedBoth(null, print));
        clock.now = clock.now.plus(DraftProofs.TTL).plusSeconds(1);
        assertFalse(proofs.passedBoth(null, print));
    }

    @Test void entriesAreBounded() {
        var proofs = new DraftProofs(new MutableClock());
        for (int i = 0; i <= DraftProofs.MAX_ENTRIES; i++) proofs.record("p" + i, "f", "connection");
        proofs.record("p0", "f", "output");
        assertFalse(proofs.passedBoth("p0", "f"), "最早的一条已被淘汰，只剩刚记的输出测试");
    }
}
