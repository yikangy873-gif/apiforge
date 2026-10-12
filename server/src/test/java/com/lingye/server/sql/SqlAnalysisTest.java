package com.lingye.server.sql;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SqlAnalysisTest {
    @Test void doesNotInventUnaliasedExpressionLabels() {
        var analysis=SqlAnalysis.analyze("SELECT 1, upper('x'), (2 * 3)","GET");
        assertEquals("valid",analysis.status());
        assertNull(analysis.statements().get(0).predictedColumns());
    }
    @Test void nestedCommentsCannotIntroduceParametersOrStatements() {
        String sql="SELECT :real::int AS n /* outer /* inner */ :hidden ; SELECT * FROM x */";
        assertEquals(List.of("real"),SqlText.bind(sql).names());
        assertEquals(1,SqlText.split(sql).size());
        var analysis=SqlAnalysis.analyze(sql,"POST");
        assertEquals("valid",analysis.status());
        assertEquals(List.of("real"),analysis.parameters());
    }
    @Test void writingCteWithOuterWriteCannotUseOuterCount() {
        String sql="WITH c AS (UPDATE a SET n=1 WHERE id>0 RETURNING id) UPDATE b SET n=2 WHERE id=1 RETURNING id";
        assertEquals(ScriptPolicy.AffectedCountMode.UNRELIABLE,ScriptPolicy.prepare(sql,"POST",null).statements().get(0).affectedCountMode());
        var analysis=SqlAnalysis.analyze(sql,"POST");
        assertEquals("invalid",analysis.status());
        assertTrue(analysis.diagnostics().stream().anyMatch(item->item.code().equals("AFFECTED_ROWS_UNRELIABLE")));
    }
}
