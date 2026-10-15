package com.lingye.server.sql;

import java.util.List;

public interface SqlSession extends AutoCloseable {
    default void setResponseEncoding(String encoding) {}

    /** Set once before begin; implementations may enforce subsecond remaining budgets. */
    default void setDeadlineNanos(long deadlineNanos) {}

    void begin(int timeoutSeconds);

    QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows);

    void commit();

    /** @return false when rollback itself fails and the outcome cannot be confirmed */
    boolean rollback();

    @Override
    void close();

    record ColumnMetadata(String name, String dbType, String jsonType, Boolean nullable) {}

    record QueryResult(List<String> columns, List<List<Object>> rows, int affected, boolean hasResultSet,
                       List<ColumnMetadata> metadata) {
        public QueryResult(List<String> columns, List<List<Object>> rows, int affected, boolean hasResultSet) {
            this(columns, rows, affected, hasResultSet,
                    columns.stream().map(name -> new ColumnMetadata(name, "unknown", "unknown", null)).toList());
        }
    }
}
