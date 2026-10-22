package com.lingye.server.contract;

import com.lingye.server.http.InvocationChannel;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** V9 之后，PostgreSQL 目录按发布快照保存协议，旧 JSON 缺字段仍是 https。 */
class TransportPostgresTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void v9StoresTransportAndOldJsonDefaultsToHttps(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("db"))) {
            assertNotEquals(16332, pg.port);
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            String app;
            String httpsId;
            String httpId;
            try (Platform platform = Platform.openPostgres(dir.resolve("catalog"), url, "lingye", "fixture-password")) {
                try (Connection connection = pg.connection(); Statement statement = connection.createStatement()) {
                    try (ResultSet versions = statement.executeQuery("SELECT version FROM flyway_schema_history ORDER BY installed_rank")) {
                        StringBuilder seen = new StringBuilder();
                        while (versions.next()) seen.append(versions.getString(1)).append(',');
                        assertTrue(seen.toString().contains("9,"), seen.toString());
                    }
                    assertColumn(statement, "ly_endpoint_revision");
                    assertColumn(statement, "ly_endpoint_draft_state");
                }
                app = (String) platform.createApp(json.valueToTree(Map.of("name", "pg", "code", "pgapp"))).get("id");
                httpsId = publish(platform, app, "https-one", "/https", null);
                httpId = publish(platform, app, "http-one", "/http", "http");
                assertEquals("https", platform.getEndpoint(app, httpsId).get("transport"));
                assertEquals("http", json.valueToTree(platform.getEndpoint(app, httpId).get("publishedContract")).path("transport").asString());
                try (Connection connection = pg.connection(); Statement statement = connection.createStatement()) {
                    assertEquals("https", column(statement, "ly_endpoint_draft_state", httpsId));
                    assertEquals("https", column(statement, "ly_endpoint_revision", httpsId));
                    assertEquals("http", column(statement, "ly_endpoint_draft_state", httpId));
                    assertEquals("http", column(statement, "ly_endpoint_revision", httpId));
                    assertSqlState(connection, "UPDATE ly_endpoint_revision SET transport='ftp' WHERE endpoint_id='" + httpsId + "'", "23514");
                    assertEquals("https", column(statement, "ly_endpoint_revision", httpsId));
                    assertEquals(1, statement.executeUpdate("UPDATE ly_endpoint SET runtime_json=(runtime_json - 'transport') #- '{publishedSnapshot,transport}' #- '{revisionHistory}' WHERE id='" + httpsId + "'"));
                    assertEquals(1, statement.executeUpdate("UPDATE ly_endpoint_revision SET runtime_json=runtime_json - 'transport' WHERE endpoint_id='" + httpsId + "'"));
                    assertEquals(1, statement.executeUpdate("UPDATE ly_endpoint_draft_state SET runtime_json=runtime_json - 'transport' WHERE endpoint_id='" + httpsId + "'"));
                }
            }
            try (Platform reloaded = Platform.openPostgres(dir.resolve("catalog"), url, "lingye", "fixture-password")) {
                assertEquals("https", reloaded.getEndpoint(app, httpsId).get("transport"));
                assertEquals("https", json.valueToTree(reloaded.getEndpoint(app, httpsId).get("publishedContract")).path("transport").asString());
                assertEquals(false, reloaded.getEndpoint(app, httpsId).get("draftDiffersFromPublished"));
                assertEquals("http", reloaded.getEndpoint(app, httpId).get("transport"));
                var allowed = reloaded.openHttp(InvocationChannel.PUBLIC_HTTPS, "POST", "/api/open/pgapp/https", "{}", null, Map.of(), "127.0.0.1", "pg-https");
                assertEquals(200, allowed.status(), String.valueOf(allowed.body()));
                var hidden = reloaded.openHttp(InvocationChannel.PUBLIC_HTTP, "POST", "/api/open/pgapp/https", "{}", null, Map.of(), "127.0.0.1", "pg-http");
                assertEquals(404, hidden.status(), String.valueOf(hidden.body()));
                assertEquals("没有这个接口", json.valueToTree(hidden.body()).path("message").asString());
                var httpCall = reloaded.openHttp(InvocationChannel.PUBLIC_HTTP, "POST", "/api/open/pgapp/http", "{}", null, Map.of(), "127.0.0.1", "pg-only-http");
                assertEquals(200, httpCall.status(), String.valueOf(httpCall.body()));
            }
        }
    }

    private String publish(Platform platform, String app, String name, String path, String transport) {
        ObjectNode body = json.createObjectNode().put("name", name).put("path", path).put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]");
        if (transport != null) body.put("transport", transport);
        String id = (String) platform.createEndpoint(app, body).get("id");
        assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
        assertEquals(Boolean.TRUE, platform.publish(app, id).get("ok"));
        return id;
    }

    private static void assertColumn(Statement statement, String table) throws SQLException {
        try (ResultSet row = statement.executeQuery("""
                SELECT is_nullable, character_maximum_length, column_default,
                       col_description(c.oid, a.attnum)
                  FROM information_schema.columns cols
                  JOIN pg_class c ON c.relname=cols.table_name
                  JOIN pg_attribute a ON a.attrelid=c.oid AND a.attname=cols.column_name
                 WHERE cols.table_schema='public' AND cols.table_name='%s' AND cols.column_name='transport'
                """.formatted(table))) {
            assertTrue(row.next(), table);
            assertEquals("NO", row.getString(1));
            assertEquals(8, row.getInt(2));
            assertTrue(row.getString(3).contains("https"), row.getString(3));
            assertTrue(row.getString(4) != null && row.getString(4).contains("https"), row.getString(4));
        }
    }

    private static String column(Statement statement, String table, String endpoint) throws SQLException {
        try (ResultSet row = statement.executeQuery("SELECT transport FROM " + table + " WHERE endpoint_id='" + endpoint + "'")) {
            assertTrue(row.next(), table);
            return row.getString(1);
        }
    }

    private static void assertSqlState(Connection connection, String sql, String state) {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
            fail(sql + " should fail with " + state);
        } catch (SQLException error) {
            assertEquals(state, error.getSQLState(), error.getMessage());
        }
    }
}
