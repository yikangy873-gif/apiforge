package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 一份目录状态：应用、数据源、接口，以及目录根节点中未单独建模的部分（如 SQL 资产），保存时原样写回。
 * 主实例持有一份（文件模式的唯一状态；元库模式下每次写事务重新加载）；每个请求视图从快照加载自己的一份。
 * 不做加锁，由所属 Platform 实例负责。
 */
final class CatalogState {
    final List<App> apps = new ArrayList<>();
    final List<Source> sources = new ArrayList<>();
    final List<Endpoint> endpoints = new ArrayList<>();
    ObjectNode extras;

    void clear() { apps.clear(); sources.clear(); endpoints.clear(); }

    App requireApp(String id) {
        return apps.stream().filter(app -> app.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("应用不存在"));
    }

    Source requireSource(String id) {
        return sources.stream().filter(source -> source.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("数据源不存在"));
    }

    /** SQL 资产保存在目录根节点的 sqlAssets 数组中；缺失时补一个空数组。 */
    ArrayNode sqlAssets() {
        if (extras == null) extras = JsonNodeFactory.instance.objectNode();
        if (!extras.path("sqlAssets").isArray()) extras.putArray("sqlAssets");
        return (ArrayNode) extras.get("sqlAssets");
    }
}
