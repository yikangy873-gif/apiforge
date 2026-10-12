package com.lingye.server.datasource;

import com.lingye.server.RuleException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/** 只记录本进程真正连上并完成只读查询的 PostgreSQL 主版本。 */
public final class VersionRegistry {
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Set<Integer> tested = new LinkedHashSet<>();

    public VersionRegistry(Path file) {
        this.file = file;
        load();
    }

    public synchronized void recordLive(int major) {
        if (major < 12) return;
        if (tested.add(major)) save();
    }

    public synchronized boolean compatible(int major) { return tested.contains(major); }

    public synchronized List<Integer> testedMajors() { return List.copyOf(tested); }

    public synchronized String explain(int major) {
        if (compatible(major)) return "已在本进程对 PostgreSQL " + major + " 完成连接和只读查询";
        return "未测试过的版本不能视为兼容";
    }

    private void load() {
        try {
            if (file == null || !Files.exists(file)) return;
            var node = mapper.readTree(Files.readString(file));
            if (node.isArray()) node.forEach(item -> { if (item.isInt()) tested.add(item.intValue()); });
        } catch (Exception e) {
            throw RuleException.bad("已测试版本记录无法读取");
        }
    }

    private void save() {
        try {
            if (file == null) return;
            Files.createDirectories(file.getParent());
            ArrayNode array = mapper.createArrayNode();
            tested.forEach(array::add);
            Files.writeString(file, mapper.writeValueAsString(array));
        } catch (Exception e) {
            throw RuleException.bad("已测试版本记录无法保存");
        }
    }
}
