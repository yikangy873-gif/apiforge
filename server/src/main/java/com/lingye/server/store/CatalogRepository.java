package com.lingye.server.store;

import tools.jackson.databind.node.ObjectNode;

/** Transactional catalog boundary. A session holds a consistent catalog until commit/close. */
public interface CatalogRepository {
    Session begin();
    interface Session extends AutoCloseable {
        ObjectNode read();
        void save(ObjectNode catalog);
        void commit();
        @Override void close();
    }
}
