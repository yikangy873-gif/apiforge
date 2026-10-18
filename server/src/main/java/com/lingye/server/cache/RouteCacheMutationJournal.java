package com.lingye.server.cache;

import java.util.LinkedHashSet;
import java.util.Set;

/** Per-catalog-operation route changes applied only after the database commit. */
public final class RouteCacheMutationJournal {
    private final Set<String> refresh = new LinkedHashSet<>();
    private final Set<String> invalidate = new LinkedHashSet<>();
    public void refresh(String path) { if (path != null && !path.isBlank()) { refresh.add(path); invalidate.remove(path); } }
    public void invalidate(String path) { if (path != null && !path.isBlank() && !refresh.contains(path)) invalidate.add(path); }
    public Set<String> refreshPaths() { return Set.copyOf(refresh); }
    public Set<String> invalidatePaths() { return Set.copyOf(invalidate); }
    public boolean isEmpty() { return refresh.isEmpty() && invalidate.isEmpty(); }
    public void clear() { refresh.clear(); invalidate.clear(); }
}
