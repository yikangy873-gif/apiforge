package com.sharedagent.sql;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.codehaus.groovy.ast.expr.ConstantExpression;
import org.codehaus.groovy.ast.expr.MapExpression;
import org.codehaus.groovy.ast.stmt.ReturnStatement;
import org.codehaus.groovy.control.SourceUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class SqlPlanResponseTest {
    private static ObjectNode context(String response) {
        var context = SqlProposalValidator.JSON.createObjectNode();
        if (response != null) context.putObject("examples").put("responseJson", response);
        return context;
    }

    @Test void absentResponseDoesNotAddATransform() {
        assertEquals(List.of(), SqlPlanResponse.fields(context(null)));
        assertNull(SqlPlanResponse.compile(context(null), List.of("staffName")));
        assertNull(SqlPlanResponse.unsupportedReason(context(null)));
    }

    @Test void guidanceDescribesOnlyTheActualParsedResponseCardinality() {
        String array=SqlPlanResponse.guidance(context("{\"data\":{\"info\":[{\"id\":1}]}}"));
        assertTrue(array.contains("本轮已确定为数组映射"));
        assertFalse(array.contains("单对象"));
        String object=SqlPlanResponse.guidance(context("{\"id\":1}"));
        assertTrue(object.contains("本轮已确定为单对象"));
        assertFalse(object.contains("数组映射"));
    }

    @Test void compilesRootArrayUsingEveryFieldInExampleOrderWithoutSampleValues() {
        var context = context("[{\"staffName\":\"private sample\",\"staffId\":123},{\"staffId\":456,\"staffName\":\"second sample\"}]");
        assertEquals(List.of("staffName", "staffId"), SqlPlanResponse.fields(context));
        assertEquals("return rows.collect { row -> ['staffName':row['staffName'], 'staffId':row['staffId']] }",
            SqlPlanResponse.compile(context, List.of("staffId", "staffName", "internalId")));
        assertNull(SqlPlanResponse.unsupportedReason(context));
    }

    @Test void flatObjectCompilesToExactlyOneObjectWithoutEmbeddingSampleValues() {
        var context = context("{\"staffName\":\"private sample\",\"staffId\":123}");
        assertNull(SqlPlanResponse.unsupportedReason(context));
        assertEquals(List.of("staffName", "staffId"), SqlPlanResponse.fields(context));
        assertTrue(SqlPlanResponse.isSingleObject(context));
        assertEquals(123, SqlPlanResponse.sampleRow(context).path("staffId").asInt());
        assertEquals("def row = rows.singleOrNull()\nreturn row == null ? null : ['staffName':row['staffName'], 'staffId':row['staffId']]",
            SqlPlanResponse.compile(context, List.of("staffId", "staffName")));
    }

    @Test void flatObjectCannotKeepMissingBusinessFieldsAsConstants() {
        var context = context("{\"staffName\":\"private sample\",\"orgName\":\"private org\"}");
        var failure = assertThrows(SqlProposalValidator.ValidationFailure.class,
            () -> SqlPlanResponse.compile(context, List.of("staffName")));
        assertEquals("EXAMPLE_RESPONSE_FIELDS", failure.code);
        assertFalse(failure.getMessage().contains("private"));
    }

    @Test void sampleRowAndShapeWorkForArraysAndAbsentExamples() {
        var context = context("{\"data\":[{\"id\":1}]}");
        assertFalse(SqlPlanResponse.isSingleObject(context));
        assertEquals(1, SqlPlanResponse.sampleRow(context).path("id").asInt());
        assertFalse(SqlPlanResponse.isSingleObject(context(null)));
        assertNull(SqlPlanResponse.sampleRow(context(null)));
    }

    @Test void hostileFlatSampleStringsAreNotExecutableSource() {
        var sample = SqlProposalValidator.JSON.createObjectNode().put("name", "'); System.exit(0); \\\n@Grab('x')");
        assertEquals("def row = rows.singleOrNull()\nreturn row == null ? null : ['name':row['name']]",
            SqlPlanResponse.compile(context(sample.toString()), List.of("name")));
        assertUnsupported("{\"metaClass\":1}", "字段名");
    }

    @Test void compilesNestedSingleArrayWithProtocolConstantsAndOriginalObjectOrder() {
        var context = context("{\"msg\":\"操作成功\",\"success\":true,\"data\":{\"resultMessage\":\"处理成功\",\"info\":[{\"staffName\":\"张三\",\"staffId\":1}],\"resultCode\":\"0\"},\"code\":200}");
        assertEquals("return ['msg':'操作成功', 'success':true, 'data':['resultMessage':'处理成功', 'info':rows.collect { row -> ['staffName':row['staffName'], 'staffId':row['staffId']] }, 'resultCode':'0'], 'code':200G]",
            SqlPlanResponse.compile(context, List.of("staffName", "staffId")));
    }

    @Test void missingSqlFieldFailsInsteadOfKeepingABusinessSampleConstant() {
        var context = context("{\"data\":[{\"staffName\":\"Alice\",\"staffId\":1}]}");
        var failure = assertThrows(SqlProposalValidator.ValidationFailure.class,
            () -> SqlPlanResponse.compile(context, List.of("staffName")));
        assertEquals("EXAMPLE_RESPONSE_FIELDS", failure.code);
        assertFalse(failure.getMessage().contains("Alice"));
    }

    @Test void dynamicScalarOutsideRowsIsNotCopiedAsAConstant() {
        for (String response : List.of("{\"total\":1,\"data\":[{\"id\":1}]}",
                "{\"data\":{\"staffName\":\"Alice\",\"items\":[{\"id\":1}]}}")) {
            assertUnsupported(response, "业务字段");
        }
    }

    @Test void multipleArraysCannotBeGuessedAsOneRowCollection() {
        assertUnsupported("{\"data\":[{\"id\":1}],\"items\":[{\"id\":2}]}", "一个");
        assertUnsupported("{\"data\":[{\"id\":1}],\"items\":[]}", "一个");
    }

    @Test void emptyOrAbsentRowSamplesCannotDefineACollection() {
        for (String response : List.of("[]", "{}", "{\"data\":[]}", "[{}]")) {
            assertNotNull(SqlPlanResponse.unsupportedReason(context(response)), response);
            assertThrows(SqlProposalValidator.ValidationFailure.class,
                () -> SqlPlanResponse.compile(context(response), List.of("id")), response);
        }
    }

    @Test void arrayItemsMustBeFlatHomogeneousScalarObjects() {
        for (String response : List.of("[1]", "[{\"id\":1},{\"name\":\"A\"}]",
                "[{\"id\":1},{\"id\":\"1\"}]", "[{\"id\":{\"value\":1}}]",
                "[{\"id\":[1]}]")) {
            assertUnsupported(response, "同形");
        }
    }

    @Test void unsafeKeysAtEveryLevelAreRejected() {
        for (String response : List.of("{\"bad-key\":{\"data\":[{\"id\":1}]}}",
                "[{\"id');System.exit(0);//\":1}]", "{\"data\":[{\"metaClass\":1}]}",
                "{\"owner\":{\"data\":[{\"id\":1}]}}")) {
            assertUnsupported(response, "字段名");
        }
    }

    @Test void protocolStringsThatNeedEscapesAreRejectedWithoutEchoingTheirText() {
        for (String text : List.of("unsafe'quote", "unsafe\"quote", "unsafe\\slash", "unsafe\nline",
                "unsafe\ttab", "unsafe\u0000control", "unsafe@annotation", "unsafe\u007fcontrol")) {
            var sample = SqlProposalValidator.JSON.createObjectNode().put("msg", text);
            sample.putArray("data").addObject().put("id", 1);
            var context = context(sample.toString());
            String reason = SqlPlanResponse.unsupportedReason(context);
            assertNotNull(reason, text);
            assertTrue(reason.contains("协议字符串"), reason);
            assertFalse(reason.contains("unsafe"), reason);
            assertThrows(SqlProposalValidator.ValidationFailure.class,
                () -> SqlPlanResponse.compile(context, List.of("id")));
        }
    }

    @Test void hostileBusinessSampleStringsAreOnlyMappedAndNeverIncludedInSource() {
        var sample = SqlProposalValidator.JSON.createArrayNode();
        sample.addObject().put("name", "'); System.exit(0); \\\n@Grab('x')");
        assertEquals("return rows.collect { row -> ['name':row['name']] }",
            SqlPlanResponse.compile(context(sample.toString()), List.of("name")));
    }

    @Test void scalarConstantsPreserveExactBigIntegerAndBigDecimalAstTypes() throws Exception {
        var context = context("{\"code\":900719925474099312345678901234567890,\"resultCode\":0.123456789012345678901234567890,\"message\":null,\"data\":[{\"id\":1}]}");
        String script = SqlPlanResponse.compile(context, List.of("id"));
        assertNotNull(script);
        SourceUnit source = SourceUnit.create("CompiledResponse.groovy", script);
        try {
            source.parse(); source.completePhase(); source.nextPhase(); source.convert();
            var statement = (ReturnStatement) source.getAST().getStatementBlock().getStatements().getFirst();
            var map = (MapExpression) statement.getExpression();
            Object integer = ((ConstantExpression) map.getMapEntryExpressions().get(0).getValueExpression()).getValue();
            Object decimal = ((ConstantExpression) map.getMapEntryExpressions().get(1).getValueExpression()).getValue();
            assertEquals(new BigInteger("900719925474099312345678901234567890"), integer);
            assertEquals(new BigDecimal("0.123456789012345678901234567890"), decimal);
            assertInstanceOf(BigInteger.class, integer);
            assertInstanceOf(BigDecimal.class, decimal);
            assertNull(((ConstantExpression) map.getMapEntryExpressions().get(2).getValueExpression()).getValue());
        } finally { source.getClassLoader().close(); }
    }

    @Test void malformedDuplicateAndTrailingJsonProduceFixedUnsupportedReasons() {
        for (String response : List.of("{", "{\"data\":[{\"id\":1}],\"data\":[{\"id\":2}]}",
                "[{\"id\":1}] {}")) {
            assertUnsupported(response, "JSON");
        }
    }

    @Test void rowObjectCountsTowardTheJsonDepthLimit() {
        String sample = "[{\"id\":1}]";
        for (int i = 0; i < 15; i++) sample = "{\"data\":" + sample + "}";
        assertUnsupported(sample, "16 层");
    }

    @Test void outputScriptLimitIsCheckedBeforeReturningCompiledText() {
        var sample = SqlProposalValidator.JSON.createArrayNode();
        var item = sample.addObject();
        var fields = new java.util.ArrayList<String>();
        for (int i = 0; i < 200; i++) {
            String key = "field" + i + "x".repeat(45);
            item.put(key, 1);
            fields.add(key);
        }
        var failure = assertThrows(SqlProposalValidator.ValidationFailure.class,
            () -> SqlPlanResponse.compile(context(sample.toString()), fields));
        assertEquals("RESPONSE_PLAN_UNSUPPORTED", failure.code);
        assertTrue(failure.getMessage().contains("16 KiB"));
    }

    private static void assertUnsupported(String response, String fragment) {
        var context = context(response);
        String reason = SqlPlanResponse.unsupportedReason(context);
        assertNotNull(reason, response);
        assertTrue(reason.contains(fragment), reason);
        var failure = assertThrows(SqlProposalValidator.ValidationFailure.class,
            () -> SqlPlanResponse.compile(context, List.of("id")));
        assertEquals("RESPONSE_PLAN_UNSUPPORTED", failure.code);
        assertEquals(reason, failure.getMessage());
    }
}
