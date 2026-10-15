package com.lingye.server.store;

import tools.jackson.databind.node.ObjectNode;

/** Transactional catalog boundary. A session holds a consistent catalog until commit/close. */
public interface CatalogRepository {
    Session begin();
    /** Detached authoritative source lookup; implementations must not take the full catalog lock. */
    default ObjectNode readSource(String id) { throw new UnsupportedOperationException("Detached source lookup is unavailable"); }
    interface Session extends AutoCloseable {
        ObjectNode read();
        void save(ObjectNode catalog);
        void commit();
        @Override void close();
    }
}
