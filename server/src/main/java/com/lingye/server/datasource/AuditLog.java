package com.lingye.server.datasource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class AuditLog {
    private final List<String> lines = Collections.synchronizedList(new ArrayList<>());

    public void add(String line) { lines.add(line); }

    public List<String> lines() { return List.copyOf(lines); }
}
