package com.lingye.server.metadata;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.PgConnections;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import tools.jackson.databind.ObjectMapper;

/** Only prepared PostgreSQL catalog queries; never executes SQL supplied by the user. */
final class PgMetadataLoader implements MetadataService.Loader {
    private static final int MAX_COLUMNS = 1600;
    private static final int MAX_FOREIGN_KEYS = 256;
    private static final int MAX_TEXT_BYTES = 8192;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String READABLE = "pg_catalog.has_schema_privilege(n.oid, 'USAGE') AND (pg_catalog.has_table_privilege(c.oid, 'SELECT') OR pg_catalog.has_any_column_privilege(c.oid, 'SELECT'))";
    private static final String USER_RELATION = "c.relkind IN ('r','p','v','m','f') AND n.nspname <> 'information_schema' AND n.nspname NOT LIKE 'pg\\_%'";

    static Properties connectionProperties(MetadataSource source) {
        Properties properties = new Properties();
        properties.putAll(source.options());
        properties.setProperty("user", source.username());
        properties.setProperty("password", source.password());
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("loginTimeout", "3");
        properties.setProperty("socketTimeout", "4");
        properties.setProperty("cancelSignalTimeout", "1");
        properties.setProperty("tcpKeepAlive", "true");
        properties.setProperty("ApplicationName", "lingye-metadata");
        properties.setProperty("readOnly", "true");
        properties.setProperty("readOnlyMode", "transaction");
        // Source options cannot disable the metadata transaction's limits or override credentials.
        properties.setProperty("options", "-c statement_timeout=2000 -c lock_timeout=500 -c idle_in_transaction_session_timeout=4000");
        return properties;
    }
    private Connection connect(MetadataSource source) throws SQLException {
        // All options are Properties, rather than URL parameters (which take precedence over Properties).
        Connection connection = DriverManager.getConnection(PgConnections.jdbcUrl(source.host(), source.port(), source.database(), Map.of()), connectionProperties(source));
        try {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (PreparedStatement statement = prepare(connection, "SELECT pg_catalog.set_config('search_path', ?, true)")) {
                statement.setString(1, quoteIdentifier(source.schema()));
                statement.executeQuery().close();
            }
            return connection;
        } catch (SQLException | RuntimeException e) { connection.close(); throw e; }
    }
    @Override public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) {
        String query = "SELECT n.nspname, c.relname, " + boundedText("coalesce(d.description, '')") + ", c.relkind FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace"
                + " LEFT JOIN pg_catalog.pg_description d ON d.objoid=c.oid AND d.classoid='pg_catalog.pg_class'::regclass AND d.objsubid=0 WHERE " + USER_RELATION + " AND " + READABLE
                + " AND (? = '' OR n.nspname = ?) AND (? = '' OR c.relname ILIKE ? ESCAPE '\\' OR c.oid IN"
                + " (SELECT matched.objoid FROM pg_catalog.pg_description matched WHERE matched.classoid='pg_catalog.pg_class'::regclass AND matched.objsubid=0 AND matched.description ILIKE ? ESCAPE '\\'))"
                + " ORDER BY n.nspname COLLATE \"C\", c.relname COLLATE \"C\" LIMIT ? OFFSET ?";
        try (Connection connection = connect(source); PreparedStatement statement = prepare(connection, query)) {
            String pattern = "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            statement.setString(1, schema); statement.setString(2, schema); statement.setString(3, search);
            statement.setString(4, pattern); statement.setString(5, pattern); statement.setInt(6, limit + 1); statement.setInt(7, offset);
            List<MetadataService.TableInfo> tables = new ArrayList<>();
            ResponseBudget budget = new ResponseBudget(new MetadataService.TablePage(List.of(), false));
            boolean more = false;
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    // The extra row only detects another page; its contents are not part of this response.
                    if (tables.size() == limit) { more = true; break; }
                    var table = new MetadataService.TableInfo(rows.getString(1), rows.getString(2), text(rows, 3), kind(rows.getString(4)));
                    budget.add(table, !tables.isEmpty());
                    tables.add(table);
                }
            }
            return new MetadataService.TablePage(tables, more);
        } catch (SQLException e) { throw failure(e); }
    }
    @Override public MetadataService.TableStructure tableStructure(MetadataSource source, String schema, String name) {
        // pg_table_is_visible resolves an unqualified relation using the configured connection's search_path.
        String query = "SELECT c.oid, n.nspname, c.relname, " + boundedText("coalesce(pg_catalog.obj_description(c.oid, 'pg_class'), '')") + " FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE " + USER_RELATION + " AND " + READABLE
                + " AND c.relname = ? AND ((? <> '' AND n.nspname = ?) OR (? = '' AND pg_catalog.pg_table_is_visible(c.oid)))";
        try (Connection connection = connect(source)) {
            long oid; String resolvedSchema; String resolvedName; String comment;
            try (PreparedStatement statement = prepare(connection, query)) {
                statement.setString(1, name); statement.setString(2, schema); statement.setString(3, schema); statement.setString(4, schema);
                try (ResultSet row = statement.executeQuery()) {
                    if (!row.next()) throw RuleException.notFound("数据表不存在或没有读取权限");
                    oid = row.getLong(1); resolvedSchema = row.getString(2); resolvedName = row.getString(3); comment = text(row, 4);
                }
            }
            String fetchedAt = Instant.now().toString();
            ResponseBudget budget = new ResponseBudget(new MetadataService.TableStructure(resolvedSchema, resolvedName, comment, List.of(), List.of(), fetchedAt));
            return new MetadataService.TableStructure(resolvedSchema, resolvedName, comment, columns(connection, oid, budget), foreignKeys(connection, oid, budget), fetchedAt);
        } catch (SQLException e) { throw failure(e); }
    }
    private List<MetadataService.ColumnInfo> columns(Connection connection, long oid, ResponseBudget budget) throws SQLException {
        String query = """
                SELECT a.attname, pg_catalog.left(pg_catalog.format_type(a.atttypid, a.atttypmod), %d), NOT a.attnotnull,
                    pg_catalog.left(pg_catalog.pg_get_expr(d.adbin, d.adrelid), %d), pg_catalog.left(coalesce(pg_catalog.col_description(a.attrelid,a.attnum), ''), %d),
                    EXISTS (SELECT 1 FROM pg_catalog.pg_constraint con WHERE con.conrelid=a.attrelid AND con.contype='p' AND a.attnum=ANY(con.conkey)),
                    EXISTS (SELECT 1 FROM pg_catalog.pg_constraint con WHERE con.conrelid=a.attrelid AND con.contype IN ('p','u') AND cardinality(con.conkey)=1 AND a.attnum=ANY(con.conkey))
                FROM pg_catalog.pg_attribute a LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum
                WHERE a.attrelid=?::oid AND a.attnum>0 AND NOT a.attisdropped AND pg_catalog.has_column_privilege(a.attrelid,a.attnum,'SELECT') ORDER BY a.attnum LIMIT ?
                """.formatted(MAX_TEXT_BYTES + 1, MAX_TEXT_BYTES + 1, MAX_TEXT_BYTES + 1);
        List<MetadataService.ColumnInfo> result = new ArrayList<>();
        try (PreparedStatement statement = prepare(connection, query)) {
            statement.setLong(1, oid);
            statement.setInt(2, MAX_COLUMNS + 1);
            try (ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    if (result.size() == MAX_COLUMNS) throw tooLarge("maxColumns", "数据表列数超过 " + MAX_COLUMNS + " 列上限");
                    var column = new MetadataService.ColumnInfo(row.getString(1), text(row, 2), row.getBoolean(3), text(row, 4), text(row, 5), row.getBoolean(6), row.getBoolean(7));
                    budget.add(column, !result.isEmpty());
                    result.add(column);
                }
            }
        }
        return result;
    }
    private List<MetadataService.ForeignKeyInfo> foreignKeys(Connection connection, long oid, ResponseBudget budget) throws SQLException {
        String query = """
                SELECT con.conname, array_agg(a.attname ORDER BY keys.position), n.nspname, c.relname, array_agg(ra.attname ORDER BY keys.position)
                FROM pg_catalog.pg_constraint con
                JOIN pg_catalog.pg_class c ON c.oid=con.confrelid JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
                CROSS JOIN LATERAL unnest(con.conkey, con.confkey) WITH ORDINALITY AS keys(local_num, ref_num, position)
                JOIN pg_catalog.pg_attribute a ON a.attrelid=con.conrelid AND a.attnum=keys.local_num
                JOIN pg_catalog.pg_attribute ra ON ra.attrelid=con.confrelid AND ra.attnum=keys.ref_num
                WHERE con.conrelid=?::oid AND con.contype='f' AND pg_catalog.has_schema_privilege(n.oid,'USAGE')
                GROUP BY con.oid, con.conname, n.nspname, c.relname
                HAVING bool_and(pg_catalog.has_column_privilege(con.conrelid, a.attnum, 'SELECT') AND pg_catalog.has_column_privilege(con.confrelid, ra.attnum, 'SELECT'))
                ORDER BY con.conname LIMIT ?
                """;
        List<MetadataService.ForeignKeyInfo> result = new ArrayList<>();
        try (PreparedStatement statement = prepare(connection, query)) {
            statement.setLong(1, oid);
            statement.setInt(2, MAX_FOREIGN_KEYS + 1);
            try (ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    if (result.size() == MAX_FOREIGN_KEYS) throw tooLarge("maxForeignKeys", "数据表外键超过 " + MAX_FOREIGN_KEYS + " 个上限");
                    var foreignKey = new MetadataService.ForeignKeyInfo(row.getString(1), stringArray(row, 2), row.getString(3), row.getString(4), stringArray(row, 5));
                    budget.add(foreignKey, !result.isEmpty());
                    result.add(foreignKey);
                }
            }
        }
        return result;
    }
    private static List<String> stringArray(ResultSet row, int index) throws SQLException {
        java.sql.Array array = row.getArray(index);
        try { return Arrays.stream((Object[]) array.getArray()).map(String::valueOf).toList(); } finally { array.free(); }
    }
    private static PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(2);
        // With autoCommit=false PostgreSQL uses a cursor, so an early budget rejection does not
        // first buffer every permitted row (and all of its bounded text fields) in the JVM.
        statement.setFetchSize(32);
        return statement;
    }
    private static String boundedText(String expression) {
        // PostgreSQL left() counts characters; maxBytes+1 characters retain enough evidence
        // to reject any UTF-8 overflow without transferring an arbitrarily large catalog value.
        return "pg_catalog.left(" + expression + ", " + (MAX_TEXT_BYTES + 1) + ")";
    }
    private static String text(ResultSet row, int index) throws SQLException {
        String value = row.getString(index);
        if (value != null && value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES)
            throw tooLarge("maxTextBytes", "元数据单段文本超过 " + MAX_TEXT_BYTES + " 字节上限");
        return value;
    }
    private static RuleException tooLarge(String limit, String message) {
        return new RuleException(422, message, null, limit, null, null, "METADATA_TOO_LARGE");
    }
    private static final class ResponseBudget {
        private int bytes;
        ResponseBudget(Object emptyResponse) { add(emptyResponse, false); }
        void add(Object item, boolean comma) {
            // Count actual UTF-8 JSON, including control-character escaping and record keys.
            bytes += JSON.writeValueAsBytes(item).length + (comma ? 1 : 0);
            if (bytes > MAX_RESPONSE_BYTES) throw tooLarge("maxResponseBytes", "元数据响应超过 256 KiB 上限");
        }
    }
    private static String quoteIdentifier(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }
    private static String kind(String relkind) { return switch (relkind) { case "v" -> "view"; case "m" -> "materialized_view"; case "f" -> "foreign_table"; default -> "table"; }; }
    private static RuleException failure(SQLException error) {
        if (error instanceof SQLTimeoutException || "57014".equals(error.getSQLState()) || "55P03".equals(error.getSQLState()) || causedByTimeout(error)) {
            return new RuleException(504, "读取表结构超时，请稍后重试", null, null, null, null, "METADATA_TIMEOUT");
        }
        return new RuleException(503, "无法读取数据表，请检查数据源连接与读取权限", null, null, null, null, "METADATA_UNAVAILABLE");
    }
    private static boolean causedByTimeout(Throwable error) {
        for (Throwable current=error; current!=null; current=current.getCause()) {
            if (current instanceof java.net.SocketTimeoutException || current instanceof java.util.concurrent.TimeoutException) return true;
            // The PostgreSQL driver's login deadline reports a PSQLException without a nested timeout cause.
            if (current instanceof SQLException sql && "08001".equals(sql.getSQLState())
                    && org.postgresql.util.GT.tr("Connection attempt timed out.").equals(sql.getMessage())) return true;
        }
        return false;
    }
}
