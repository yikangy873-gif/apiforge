package com.lingye.server.contract;

import com.lingye.server.RuleException;
import tools.jackson.databind.JsonNode;

/** 配置行版本（乐观锁）：写入必须带上读取时的 rowVersion，成功后递增；上限与前端安全整数一致。 */
final class RowVersions {
    private RowVersions() {}

    /** All configuration writers must use the editing version they originally loaded. */
    static void requireCurrent(JsonNode body, long currentVersion) {
        JsonNode primary = body == null ? null : body.get("rowVersion");
        JsonNode alias = body == null ? null : body.get("row_version");
        long expected = valid(primary == null ? alias : primary);
        if (primary != null && alias != null && valid(alias) != expected)
            throw RuleException.bad("rowVersion 与 row_version 不一致", "rowVersion");
        if (expected != currentVersion)
            throw RuleException.versionConflict("配置已被他人更新，请刷新后重试（rowVersion=" + currentVersion + "）", currentVersion);
    }

    static long valid(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || node.bigIntegerValue().signum() <= 0
                || node.bigIntegerValue().compareTo(java.math.BigInteger.valueOf(CatalogCodec.MAX_SAFE_REVISION)) > 0)
            throw RuleException.bad("rowVersion 必须是 1 到 9007199254740991 的整数", "rowVersion");
        return node.asLong();
    }

    static long next(long current) {
        if (current >= CatalogCodec.MAX_SAFE_REVISION) throw RuleException.bad("rowVersion 已达到最大值", "rowVersion");
        return current + 1;
    }

    /** JSON catalogs written before editing versions existed inherit their previous stable version. */
    static long stored(JsonNode node, long fallback) {
        JsonNode value = node.get("rowVersion");
        return value == null || value.isNull() ? Math.max(1L, fallback) : valid(value);
    }
}
