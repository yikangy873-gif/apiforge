package com.lingye.server.sql;

import com.lingye.server.RuleException;
import com.lingye.server.engine.ParamBinder.TypedValue;
import org.postgresql.util.PGobject;
import tools.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 一个连接、一个事务。平台设置 search_path 和 statement_timeout，不把它们写进业务脚本。 */
public final class JdbcSqlSession implements SqlSession {
    private final Connection connection;
    private final String schema;
    private boolean finished;
    private boolean structured;
    private long deadlineNanos;
    private boolean deadlineSet;
    // Allow the server's cancellation response to arrive before closing the socket.
    private static final int NETWORK_GRACE_MS = 1000;
    private static final int ROLLBACK_TIMEOUT_MS = 2000;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override public void setResponseEncoding(String encoding) { structured = "structured".equals(encoding); }

    @Override public void setDeadlineNanos(long deadlineNanos) { this.deadlineNanos = deadlineNanos; deadlineSet = true; }

    public JdbcSqlSession(Connection connection, String schema) {
        this.connection = connection;
        this.schema = schema;
    }

    @Override
    public void begin(int timeoutSeconds) {
        if (!deadlineSet) setDeadlineNanos(ExecutionDeadline.afterSeconds(timeoutSeconds));
        try {
            boundNetworkWait();
            connection.setAutoCommit(false);
            configureOperation();
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(ExecutionDeadline.remainingSeconds(deadlineNanos));
                if (schema != null && !schema.isBlank()) {
                    if (!schema.matches("[A-Za-z_][A-Za-z0-9_]*")) throw RuleException.bad("Schema 不合法");
                    statement.execute("SET LOCAL search_path TO \"" + schema + "\"");
                }
            }
        } catch (RuleException e) {
            throw e;
        } catch (SQLException e) {
            throw map(e, false);
        }
    }

    @Override
    public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
        List<java.sql.Array> boundArrays = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setMaxRows(maxRows + 1);
            for (int i = 0; i < params.size(); i++) bind(statement, i + 1, params.get(i), boundArrays);
            configureOperation();
            statement.setQueryTimeout(ExecutionDeadline.remainingSeconds(deadlineNanos));
            boolean hasResult = statement.execute();
            ExecutionDeadline.remainingMillis(deadlineNanos);
            List<String> columns = List.of();
            List<List<Object>> rows = List.of();
            List<ColumnMetadata> metadata = new ArrayList<>();
            if (hasResult) {
                try (ResultSet rs = statement.getResultSet()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int count = meta.getColumnCount();
                    List<String> names = new ArrayList<>();
                    for (int c = 1; c <= count; c++) {
                        String name = meta.getColumnLabel(c);
                        if (names.contains(name)) throw new SqlFault(SqlFault.Kind.STATEMENT, "数据库返回列名重复，请为每一列设置唯一别名");
                        names.add(name);
                        int nullable = meta.isNullable(c);
                        metadata.add(new ColumnMetadata(name, meta.getColumnTypeName(c), structured && meta.getColumnType(c) == Types.ARRAY ? "array" : structured && java.util.Set.of("json", "jsonb").contains(meta.getColumnTypeName(c)) ? "unknown" : jsonType(meta.getColumnType(c)),
                                nullable == ResultSetMetaData.columnNullableUnknown ? null : nullable == ResultSetMetaData.columnNullable));
                    }
                    List<List<Object>> body = new ArrayList<>();
                    while (rs.next() && body.size() <= maxRows) {
                        ExecutionDeadline.remainingMillis(deadlineNanos);
                        List<Object> row = new ArrayList<>();
                        for (int c = 1; c <= count; c++) row.add(cell(rs.getObject(c)));
                        body.add(Collections.unmodifiableList(new ArrayList<>(row)));
                    }
                    if (structured) {
                        for (int c = 0; c < count; c++) {
                            ColumnMetadata column = metadata.get(c);
                            if (!java.util.Set.of("json", "jsonb").contains(column.dbType())) continue;
                            java.util.Set<String> kinds = new java.util.HashSet<>();
                            for (List<Object> row : body) if (row.get(c) != null) kinds.add(valueType(row.get(c)));
                            if (kinds.size() == 1) metadata.set(c, new ColumnMetadata(column.name(), column.dbType(), kinds.iterator().next(), column.nullable()));
                        }
                    }
                    columns = List.copyOf(names);
                    rows = body;
                }
            }
            int affected = statement.getUpdateCount();
            return new QueryResult(columns, rows, affected, hasResult, List.copyOf(metadata));
        } catch (SQLException e) {
            throw map(e, false);
        } finally {
            for (java.sql.Array array : boundArrays) try { array.free(); } catch (SQLException ignored) {}
        }
    }

    @Override
    public void commit() {
        try {
            configureOperation();
        } catch (SQLException e) {
            // No COMMIT was sent; the transaction can still be rolled back.
            throw map(e, false);
        }
        ExecutionDeadline.remainingMillis(deadlineNanos);
        try {
            // COMMIT can run deferred triggers. Waiting beyond this point is ambiguous, so
            // bound the socket to the remaining budget without statement-cancellation grace.
            connection.setNetworkTimeout(Runnable::run, ExecutionDeadline.remainingMillis(deadlineNanos));
            connection.commit();
            finished = true;
        } catch (SQLException e) {
            throw new SqlFault(SqlFault.Kind.COMMIT_UNCONFIRMED, "结果未知");
        }
    }

    @Override
    public boolean rollback() {
        if (finished) return true;
        try {
            connection.setNetworkTimeout(Runnable::run, ROLLBACK_TIMEOUT_MS);
            connection.rollback();
            finished = true;
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 不再打开第二条连接重试
        }
    }

    private void boundNetworkWait() throws SQLException {
        int remaining = ExecutionDeadline.remainingMillis(deadlineNanos);
        connection.setNetworkTimeout(Runnable::run, (int) Math.min(Integer.MAX_VALUE, (long) remaining + NETWORK_GRACE_MS));
    }

    private void configureOperation() throws SQLException {
        boundNetworkWait();
        int remaining = ExecutionDeadline.remainingMillis(deadlineNanos);
        try (Statement settings = connection.createStatement()) {
            settings.setQueryTimeout(ExecutionDeadline.remainingSeconds(deadlineNanos));
            settings.execute("SET LOCAL statement_timeout = '" + remaining + "ms'; SET LOCAL lock_timeout = '" + remaining + "ms'");
        }
        ExecutionDeadline.remainingMillis(deadlineNanos);
    }

    private static void bind(PreparedStatement statement, int index, Object value, List<java.sql.Array> boundArrays) throws SQLException {
        if (value instanceof TypedValue typed) {
            if (java.util.Set.of("json", "jsonb").contains(typed.pgType())) {
                PGobject object = new PGobject();
                object.setType(typed.pgType());
                object.setValue(typed.value() == null ? null : JSON.writeValueAsString(typed.value()));
                statement.setObject(index, object);
            } else if (typed.value() == null) {
                statement.setNull(index, Types.ARRAY, "_" + typed.pgType());
            } else {
                java.sql.Array array = statement.getConnection().createArrayOf(typed.pgType(), ((List<?>) typed.value()).toArray());
                boundArrays.add(array);
                statement.setArray(index, array);
            }
            return;
        }
        if (value instanceof java.util.Map || value instanceof java.util.List) {
            throw RuleException.bad("嵌套对象或数组不能直接当作 SQL 片段执行");
        }
        if (value == null) statement.setNull(index, Types.NULL);
        else if (value instanceof Integer || value instanceof Long || value instanceof Short) statement.setLong(index, ((Number) value).longValue());
        else if (value instanceof Number number) statement.setBigDecimal(index, new java.math.BigDecimal(number.toString()));
        else if (value instanceof Boolean bool) statement.setBoolean(index, bool);
        else if (value instanceof String text) statement.setString(index, text);
        else statement.setObject(index, value.toString());
    }

    private Object cell(Object value) throws SQLException {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Number) return value;
        if (structured && value instanceof PGobject pg && java.util.Set.of("json", "jsonb").contains(pg.getType())) {
            return pg.getValue() == null ? null : JSON.convertValue(JSON.readTree(pg.getValue()), Object.class);
        }
        if (structured && value instanceof java.sql.Array array) {
            try { return arrayValues(array.getArray()); } finally { array.free(); }
        }
        return String.valueOf(value);
    }

    private Object arrayValues(Object array) throws SQLException {
        if (array == null) return null;
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < java.lang.reflect.Array.getLength(array); i++) {
            Object value = java.lang.reflect.Array.get(array, i);
            values.add(value != null && value.getClass().isArray() ? arrayValues(value) : cell(value));
        }
        return values;
    }

    private static String valueType(Object value) {
        if (value instanceof java.util.Map) return "object";
        if (value instanceof List) return "array";
        if (value instanceof Number) return "number";
        if (value instanceof Boolean) return "boolean";
        if (value instanceof String) return "string";
        return value == null ? "null" : "unknown";
    }

    private static String jsonType(int type) {
        return switch (type) {
            case Types.BOOLEAN, Types.BIT -> "boolean";
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.FLOAT,
                    Types.REAL, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL -> "number";
            case Types.NULL -> "null";
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR,
                    Types.LONGNVARCHAR, Types.DATE, Types.TIME, Types.TIMESTAMP,
                    Types.TIME_WITH_TIMEZONE, Types.TIMESTAMP_WITH_TIMEZONE, Types.OTHER, Types.ARRAY -> "string";
            default -> "unknown";
        };
    }

    static SqlFault map(SQLException error, boolean commit) {
        if (commit) return new SqlFault(SqlFault.Kind.COMMIT_UNCONFIRMED, "结果未知");
        String state = error.getSQLState() == null ? "" : error.getSQLState();
        String message = error.getMessage() == null ? "" : error.getMessage();
        if (error instanceof SQLTimeoutException || message.toLowerCase().contains("timeout") || message.toLowerCase().contains("timed out") || "57014".equals(state)) {
            return new SqlFault(SqlFault.Kind.TIMEOUT, "超过执行超时");
        }
        if (state.startsWith("08") || "57P01".equals(state) || message.toLowerCase().contains("connection")) {
            return new SqlFault(SqlFault.Kind.DISCONNECT, "连接中断");
        }
        return new SqlFault(SqlFault.Kind.STATEMENT, statementMessage(error));
    }

    static String statementMessage(SQLException error) {
        String raw = error.getMessage() == null ? "" : error.getMessage();
        String message = raw.replace('\r', ' ').replace('\n', ' ').replaceAll(" +", " ").trim();
        if (message.length() > 180) message = message.substring(0, 180).trim();
        if (message.isBlank()) return "语句执行失败";
        return "语句执行失败：" + message;
    }
}

