package com.lingye.server.metadata;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SqlTableReferencesTest {
    @Test void findsAllSixWorkbenchTablesIncludingScalarSubquery() {
        String sql = """
                SELECT io.order_code AS orderCode, co.change_content_name AS changeContentName,
                       (SELECT p.name FROM pb_base_data p WHERE p.code=co.break_type_code) AS breakTypeName,
                       icpvr.plan_docx_data::jsonb AS planDocxData
                FROM ids_order io
                LEFT JOIN co_order co ON co.co_order_id=io.order_id
                LEFT JOIN co_order_group cog ON cog.co_order_id=co.co_order_id
                LEFT JOIN ids_work_order iwoh ON iwoh.base_order_id=co.co_order_id
                  AND iwoh.tache_code='RO_CZSSHD'
                LEFT JOIN ids_change_plan_verification_result icpvr ON io.order_id=icpvr.order_id
                WHERE io.order_state NOT IN ('1DR', '10D') AND io.order_code=:order_code
                """;
        var result = SqlTableReferences.analyze(sql);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("ids_order", "co_order", "co_order_group", "ids_work_order",
                "ids_change_plan_verification_result", "pb_base_data"), names(result));
        assertEquals(List.of("io"), find(result, "ids_order").aliases());
        assertEquals(List.of("read"), find(result, "pb_base_data").roles());
    }

    @Test void excludesCtesAndPreservesTheirRealSources() {
        var result = SqlTableReferences.analyze("""
                WITH chosen AS (SELECT id FROM app.orders), next AS (SELECT id FROM chosen)
                SELECT id FROM next UNION ALL SELECT id FROM archive.orders
                """);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("app.orders", "archive.orders"), qualifiedNames(result));
    }

    @Test void innerCteNamesDoNotHideRealTablesOutsideTheirScope() {
        var result = SqlTableReferences.analyze("""
                SELECT s.id FROM (WITH orders AS (SELECT id FROM inner_source) SELECT id FROM orders) s
                JOIN orders real_order ON real_order.id=s.id
                """);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("inner_source", "orders"), names(result));
        assertEquals(List.of("real_order"), find(result, "orders").aliases());
    }

    @Test void nonrecursiveCteCanReadRealTableOfSameName() {
        var result = SqlTableReferences.analyze("WITH orders AS (SELECT id FROM orders) SELECT id FROM orders");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("orders"), names(result));
    }

    @Test void recursiveCteCanReferenceItselfAndOtherCtes() {
        var result = SqlTableReferences.analyze("""
                WITH RECURSIVE walk AS (SELECT id FROM nodes UNION ALL SELECT n.id FROM nodes n JOIN walk w ON n.id=w.id)
                SELECT id FROM walk
                """);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("nodes"), names(result));
    }

    @Test void quotedNamesAreCaseSensitiveAndDoubleQuotesAreDecoded() {
        var result = SqlTableReferences.analyze("""
                WITH "Orders" AS (SELECT id FROM seed)
                SELECT o.id FROM orders o JOIN "Orders" c ON o.id=c.id
                  JOIN "Sales"."Order""History" "H" ON "H".id=o.id
                """);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("seed", "orders", "Sales.Order\"History"), qualifiedNames(result));
        assertEquals(List.of("H"), find(result, "Order\"History").aliases());
    }

    @Test void schemaQualifiedTablesAreNotMistakenForCtes() {
        var result = SqlTableReferences.analyze("WITH orders AS (SELECT id FROM seed) SELECT o.id FROM public.orders o JOIN orders c ON c.id=o.id");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("seed", "public.orders"), qualifiedNames(result));
    }

    @Test void deduplicatesTablesAndCollectsAliasesAcrossStatements() {
        var result = SqlTableReferences.analyze("SELECT a.id FROM Orders a JOIN orders b ON a.id=b.id; SELECT c.id FROM orders c");
        assertEquals("valid", result.status(), result.message());
        assertEquals(1, result.tables().size());
        assertEquals(List.of("a", "b", "c"), result.tables().getFirst().aliases());
    }

    @Test void findsWriteTargetsAndReadSourcesIncludingCtesAndReturning() {
        var result = SqlTableReferences.analyze("""
                WITH src AS (SELECT id FROM staging)
                INSERT INTO target(id) SELECT id FROM src;
                UPDATE target t SET id=(SELECT id FROM new_ids) FROM mapping m WHERE t.id=m.id
                  RETURNING (SELECT count(*) FROM audit) AS audit_count;
                DELETE FROM target t USING expired e WHERE t.id=e.id;
                SELECT id FROM target
                """);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("staging", "target", "new_ids", "mapping", "audit", "expired"), names(result));
        assertEquals(Set.of("write", "read"), Set.copyOf(find(result, "target").roles()));
        assertEquals(List.of("read"), find(result, "expired").roles());
    }

    @Test void writingCteIsTraversedWithoutExposingCteName() {
        var result = SqlTableReferences.analyze("WITH changed AS (UPDATE target SET n=1 WHERE id=:id RETURNING id) SELECT id FROM changed");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("target"), names(result));
        assertEquals(List.of("write"), find(result, "target").roles());
    }

    @Test void commentsAndStringLiteralsCannotIntroduceTablesOrParameters() {
        var result = SqlTableReferences.analyze("SELECT ':bad FROM ghost' AS txt FROM real_table /* outer /* FROM ghost */ :hidden */ WHERE id=:id::bigint");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("real_table"), names(result));
    }

    @Test void incompleteSqlReturnsUnverifiedRatherThanThrowingOrInventingTables() {
        var result = SqlTableReferences.analyze("SELECT id FROM orders LEFT JOIN");
        assertEquals("unverified", result.status());
        assertFalse(result.message().isBlank());
        assertTrue(result.tables().isEmpty());
        assertEquals("unverified", SqlTableReferences.analyze("SELECT 'unfinished").status());
    }

    @Test void unsupportedStatementsAreExplicitlyUnverified() {
        assertEquals("unverified", SqlTableReferences.analyze("CREATE TABLE generated(id int)").status());
    }

    @Test void emptySqlHasNoTablesAndOversizedSqlIsRejectedBeforeParsing() {
        assertEquals("valid", SqlTableReferences.analyze("").status());
        assertTrue(SqlTableReferences.analyze(null).tables().isEmpty());
        assertEquals("valid", SqlTableReferences.analyze("-- only a comment").status());
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            assertEquals("invalid", SqlTableReferences.analyze("SELECT " + " ".repeat(200_001)).status());
        });
    }

    @Test void valuesWithCteReadsRealSourcesWithoutExposingCteNames() {
        var result = SqlTableReferences.analyze("WITH choice AS (SELECT id FROM source_table) VALUES ((SELECT id FROM choice))");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("source_table"), names(result));
    }

    @Test void findsScalarQueriesInWindowOrderByGroupingAndJoinConditions() {
        var result = SqlTableReferences.analyze("""
                SELECT row_number() OVER (ORDER BY (SELECT id FROM window_source)) AS rn
                FROM main_table m JOIN joined_table j ON j.id=(SELECT id FROM join_source)
                GROUP BY (SELECT id FROM grouping_source)
                ORDER BY (SELECT id FROM ordering_source)
                """);
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("main_table", "joined_table", "window_source", "join_source", "grouping_source", "ordering_source"), names(result));
    }

    @Test void conflictUpdateSubqueriesAreReadSources() {
        var result = SqlTableReferences.analyze("INSERT INTO target(id) VALUES (:id) ON CONFLICT (id) DO UPDATE SET id=(SELECT id FROM recovery) WHERE EXISTS (SELECT 1 FROM allowed)");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("target", "recovery", "allowed"), names(result));
        assertEquals(List.of("write"), find(result, "target").roles());
    }

    @Test void unsupportedPostgresTableSyntaxDoesNotPretendToHaveCompleteReferences() {
        var result = SqlTableReferences.analyze("WITH choice AS (SELECT id FROM source_table) TABLE choice");
        assertEquals("unverified", result.status());
        assertTrue(result.tables().isEmpty());
    }

    @Test void namedWindowAndSingleWindowFrameStillTraverseTheirSources() {
        var result = SqlTableReferences.analyze("SELECT sum(id) OVER w FROM orders WINDOW w AS (ORDER BY (SELECT id FROM rank_source) ROWS UNBOUNDED PRECEDING)");
        assertEquals("valid", result.status(), result.message());
        assertEquals(Set.of("orders", "rank_source"), names(result));
    }

    @Test void databaseQualifiedReferencesAreNotSilentlyMappedToCurrentDatabase() {
        var result = SqlTableReferences.analyze("SELECT id FROM other_database.public.orders");
        assertEquals("unverified", result.status());
        assertTrue(result.tables().isEmpty());
    }

    @Test void dottedQuotedIdentifiersRemainDistinctFromQualifiedIdentifiers() {
        var result = SqlTableReferences.analyze("SELECT a.id FROM \"public.orders\" a JOIN public.orders b ON a.id=b.id");
        assertEquals("valid", result.status(), result.message());
        assertEquals(2, result.tables().size());
        assertTrue(result.tables().stream().anyMatch(t -> t.schema().isEmpty() && t.name().equals("public.orders")));
        assertTrue(result.tables().stream().anyMatch(t -> t.schema().equals("public") && t.name().equals("orders")));
    }

    private static Set<String> names(SqlTableReferences.Analysis result) {
        return result.tables().stream().map(SqlTableReferences.TableReference::name).collect(Collectors.toSet());
    }
    private static Set<String> qualifiedNames(SqlTableReferences.Analysis result) {
        return result.tables().stream().map(t -> t.schema().isEmpty() ? t.name() : t.schema()+"."+t.name()).collect(Collectors.toSet());
    }
    private static SqlTableReferences.TableReference find(SqlTableReferences.Analysis result, String name) {
        return result.tables().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }
}
