package com.lingye.server.contract;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 连接测试证明：记录某份连接配置（按指纹）最近一次测试成功的时刻。保存数据源时，只有在作废时刻之后
 * 测试通过的同一配置才能直接置为已连接。最多保留 256 条；调用方负责加锁。
 */
final class ConnectionProofs {
    private static final int LIMIT = 256;

    record Proof(String fingerprint, Instant at) {}

    private final List<Proof> proofs = new ArrayList<>();

    void record(DatasourceRules.Draft draft, Instant at) {
        proofs.add(new Proof(DatasourceRules.fingerprint(draft), at));
        while (proofs.size() > LIMIT) proofs.remove(0);
    }

    /** 同一配置在 after 之后的最近一次证明；after 为 null 时不限时刻。 */
    Proof after(DatasourceRules.Draft draft, Instant after) {
        String fingerprint = DatasourceRules.fingerprint(draft);
        Proof found = null;
        for (Proof proof : proofs) {
            if (!proof.fingerprint().equals(fingerprint)) continue;
            if (after != null && !proof.at().isAfter(after)) continue;
            found = proof;
        }
        return found;
    }

    /** 新建数据源：有有效证明则已连接，否则未测试。 */
    void apply(Platform.Source source, DatasourceRules.Draft draft, ZoneId zone, DateTimeFormatter format) {
        Proof proof = after(draft, source.invalidatedAt);
        if (proof == null) source.status = "untested";
        else {
            source.status = "connected";
            source.connectedAt = format.format(proof.at().atZone(zone));
            source.forceStale = false;
        }
    }
}
