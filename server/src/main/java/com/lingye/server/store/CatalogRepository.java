package com.lingye.server.store;

import tools.jackson.databind.node.ObjectNode;
import java.util.Map;

/** Transactional catalog boundary. A session holds a consistent catalog until commit/close. */
public interface CatalogRepository extends AutoCloseable {
    Session begin();
    /** Detached authoritative source lookup; implementations must not take the full catalog lock. */
    default ObjectNode readSource(String id) { throw new UnsupportedOperationException("Detached source lookup is unavailable"); }
    /** Consistent read without participating in the configuration writer lock. */
    default Session beginRead() { return begin(); }
    default void retain() {}
    default void release() {}
    @Override default void close() {}
    interface Session extends AutoCloseable {
        ObjectNode read();
        /** Minimal catalog containing the route candidates for one invocation. */
        default ObjectNode readInvocation(String method, String requestPath) { return read(); }
        /** All route buckets for the administrative cache rebuild path. */
        default Map<String, ObjectNode> readInvocationBuckets() { return Map.of(); }
        void save(ObjectNode catalog);
        /** Coalesced full-rebuild intent, saved atomically with the catalog mutation. */
        default void enqueueRouteCacheSync(String token) { throw new UnsupportedOperationException("Persistent route cache sync is unavailable"); }
        default boolean routeCacheSyncPending() { throw new UnsupportedOperationException("Persistent route cache sync is unavailable"); }
        default void acknowledgeRouteCacheSync() { throw new UnsupportedOperationException("Persistent route cache sync is unavailable"); }
        void commit();
        @Override void close();
    }
}
