package com.lingye.server.metadata;

import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class PgMetadataPayloadTest {
    @TempDir static Path dir;
    private static IsolatedPostgres pg;
    private final PgMetadataLoader loader = new PgMetadataLoader();

    @BeforeAll static void startDatabase() throws Exception { pg = new IsolatedPostgres(dir); }
    @AfterAll static void stopDatabase() throws Exception { if (pg != null) pg.close(); }

    @Test
    void rejectsOversizedTableCommentsWithoutReturningTruncatedMetadata() throws Exception {
        execute("CREATE TABLE huge_comment(id integer); COMMENT ON TABLE huge_comment IS " + literal("x".repeat(8193)));
        assertTooLarge(() -> loader.listTables(source(), "public", "huge_comment", 50, 0), "maxTextBytes");
        assertTooLarge(() -> loader.tableStructure(source(), "public", "huge_comment"), "maxTextBytes");
        execute("COMMENT ON TABLE huge_comment IS 'repaired'");
        assertEquals("repaired", loader.tableStructure(source(), "public", "huge_comment").comment());
    }

    @Test
    void measuresTextInUtf8BytesAndPreservesTheExactAllowedValue() throws Exception {
        String allowed = "汉".repeat(2730) + "ab";
        execute("CREATE TABLE byte_comment(id numeric(12,2)); COMMENT ON TABLE byte_comment IS " + literal(allowed));
        var result = loader.tableStructure(source(), "public", "byte_comment");
        assertEquals(allowed, result.comment());
        assertEquals("numeric(12,2)", result.columns().getFirst().type());
        execute("COMMENT ON TABLE byte_comment IS " + literal(allowed + "c"));
        assertTooLarge(() -> loader.tableStructure(source(), "public", "byte_comment"), "maxTextBytes");
    }

    @Test
    void rejectsOversizedColumnDefaultsAndComments() throws Exception {
        execute("CREATE TABLE huge_column(value text DEFAULT " + literal("x".repeat(8193)) + ")");
        assertTooLarge(() -> loader.tableStructure(source(), "public", "huge_column"), "maxTextBytes");
        execute("ALTER TABLE huge_column ALTER COLUMN value DROP DEFAULT; COMMENT ON COLUMN huge_column.value IS " + literal("x".repeat(8193)));
        assertTooLarge(() -> loader.tableStructure(source(), "public", "huge_column"), "maxTextBytes");
        execute("COMMENT ON COLUMN huge_column.value IS 'complete'");
        assertEquals("complete", loader.tableStructure(source(), "public", "huge_column").columns().getFirst().comment());
    }

    @Test
    void rejectsCombinedStructureSizeEvenWhenEveryTextValueFits() throws Exception {
        execute("CREATE TABLE large_structure(" + integerColumns(128) + "); DO $$ BEGIN FOR n IN 1..128 LOOP "
                + "EXECUTE format('COMMENT ON COLUMN large_structure.c%s IS %L', n, repeat('x', 2048)); END LOOP; END $$");
        assertTooLarge(() -> loader.tableStructure(source(), "public", "large_structure"), "maxResponseBytes");
    }

    @Test
    void budgetsJsonEscapesAsWellAsPlainTextBytes() throws Exception {
        execute("CREATE TABLE escaped_structure(" + integerColumns(80) + "); DO $$ BEGIN FOR n IN 1..80 LOOP "
                + "EXECUTE format('COMMENT ON COLUMN escaped_structure.c%s IS %L', n, repeat(chr(1), 1024)); END LOOP; END $$");
        assertTooLarge(() -> loader.tableStructure(source(), "public", "escaped_structure"), "maxResponseBytes");
    }

    @Test
    void rejectsCombinedTableListSizeAndDoesNotValidateThePaginationSentinel() throws Exception {
        execute("CREATE SCHEMA list_budget; DO $$ BEGIN FOR n IN 1..64 LOOP "
                + "EXECUTE format('CREATE TABLE list_budget.t%s(id integer)', n); "
                + "EXECUTE format('COMMENT ON TABLE list_budget.t%s IS %L', n, repeat('x', 4096)); END LOOP; END $$; "
                + "CREATE TABLE list_budget.zz_sentinel(id integer); COMMENT ON TABLE list_budget.zz_sentinel IS " + literal("x".repeat(8193)));
        assertTooLarge(() -> loader.listTables(source(), "list_budget", "t", 100, 0), "maxResponseBytes");
        var firstPage = loader.listTables(source(), "list_budget", "", 60, 4);
        assertEquals(60, firstPage.tables().size());
        assertTrue(firstPage.hasMore());
        assertTrue(new ObjectMapper().writeValueAsBytes(firstPage).length <= 256 * 1024);
    }

    @Test
    void rejectsExcessForeignKeysAndReturnsAllKeysAtTheLimit() throws Exception {
        execute("CREATE TABLE fk_parent(id integer PRIMARY KEY); CREATE TABLE fk_many(id integer); "
                + "DO $$ BEGIN FOR n IN 1..257 LOOP EXECUTE format('ALTER TABLE fk_many ADD CONSTRAINT fk_%s FOREIGN KEY(id) REFERENCES fk_parent(id)', n); END LOOP; END $$");
        assertTooLarge(() -> loader.tableStructure(source(), "public", "fk_many"), "maxForeignKeys");
        execute("ALTER TABLE fk_many DROP CONSTRAINT fk_257");
        assertEquals(256, loader.tableStructure(source(), "public", "fk_many").foreignKeys().size());
    }

    @Test
    void acceptsPostgresMaximumColumnCountWhenTheResponseFits() throws Exception {
        execute("CREATE TABLE widest_table(" + integerColumns(1600) + ")");
        var result = loader.tableStructure(source(), "public", "widest_table");
        assertEquals(1600, result.columns().size());
        assertEquals("c1600", result.columns().getLast().name());
        assertTrue(new ObjectMapper().writeValueAsBytes(result).length <= 256 * 1024);
    }

    @Test
    void invisibleColumnsDoNotConsumeTheResponseBudget() throws Exception {
        execute("CREATE TABLE filtered_columns(visible integer, secret text DEFAULT " + literal("x".repeat(8193)) + "); "
                + "CREATE ROLE limited_reader LOGIN; GRANT USAGE ON SCHEMA public TO limited_reader; GRANT SELECT(visible) ON filtered_columns TO limited_reader");
        var reader = new MetadataSource("s", 1, "127.0.0.1", pg.port, "postgres", "public", "limited_reader", "fixture-password", Map.of());
        assertEquals(List.of("visible"), loader.tableStructure(reader, "public", "filtered_columns").columns().stream().map(MetadataService.ColumnInfo::name).toList());
    }

    private static void assertTooLarge(Runnable operation, String limit) {
        RuleException failure = assertThrows(RuleException.class, operation::run);
        assertEquals(422, failure.status);
        assertEquals("METADATA_TOO_LARGE", failure.resolvedCode());
        assertEquals(limit, failure.limit);
        assertTrue(failure.getMessage().contains("上限"));
    }
    private static String integerColumns(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(n -> "c" + n + " integer").collect(Collectors.joining(","));
    }
    private static String literal(String value) { return "'" + value.replace("'", "''") + "'"; }
    private static void execute(String sql) throws Exception {
        try (Connection connection = pg.connection(); var statement = connection.createStatement()) { statement.execute(sql); }
    }
    private static MetadataSource source() {
        return new MetadataSource("s", 1, "127.0.0.1", pg.port, "postgres", "public", "lingye", "fixture-password", Map.of());
    }
}
