package com.sharedagent.sql;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SqlProposalValidatorTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    final SqlProposalValidator validator = new SqlProposalValidator();

    static JsonNode context() {
        return JSON.readTree("""
          {"dialect":"postgresql","tables":[
            {"schema":"public","name":"orders","columns":[
              {"name":"id","type":"bigint","nullable":false,"primaryKey":true,"unique":true},
              {"name":"order_code","type":"text","nullable":false,"primaryKey":false,"unique":true}],"foreignKeys":[]},
            {"schema":"public","name":"order_items","columns":[
              {"name":"id","type":"bigint","nullable":false,"primaryKey":true,"unique":true},
              {"name":"order_id","type":"bigint","nullable":false,"primaryKey":false,"unique":false}],"foreignKeys":[]}],
           "relations":[],"requirements":{"businessLogic":"按订单编号查询","inputs":[],"outputs":[]}}
          """);
    }

    static ObjectNode proposal(String sql, String... fields) {
        ObjectNode root = (ObjectNode) JSON.readTree("""
          {"status":"proposed","questions":[],
           "requirements":{"businessLogic":"按订单编号查询","relations":[],"inputs":[],"outputs":[]},
           "assumptions":[],"proposal":{"sql":"","parameters":[],"requestExample":{"json":"{}"},
           "responseContract":{"shape":"array","fields":[],"envelope":null},
           "outputFields":[],"usedTables":[],"changeSummary":["生成查询草稿"]}}
          """);
        ObjectNode p = (ObjectNode) root.path("proposal");
        p.put("sql", sql);
        for (String f : fields) {
            p.withArray("outputFields").add(f);
            p.withObject("responseContract").withArray("fields").addObject().put("name", f).put("valueType", "integer");
        }
        if (sql.contains("orders")) p.withArray("usedTables").addObject().put("schema", "public").put("name", "orders");
        if (sql.contains("order_items")) p.withArray("usedTables").addObject().put("schema", "public").put("name", "order_items");
        return root;
    }

    @Test void acceptsRealJoinOnIdAndOrderId() {
        assertValid(proposal("SELECT o.order_code AS order_code, i.id AS item_id FROM public.orders o JOIN public.order_items i ON o.id = i.order_id", "order_code", "item_id"));
    }

    @Test void singleObjectCapabilityRequiresBooleanAndGroovyCapability() {
        var c = (ObjectNode) context();
        c.put("supportsSingleObjectResponse", "true");
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c));
        c.put("supportsSingleObjectResponse", true);
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c));
        c.put("supportsGroovyResponse", true);
        assertDoesNotThrow(() -> validator.validateContext(c));
        c.put("supportsSingleObjectResponse", false).put("supportsGroovyResponse", false);
        assertDoesNotThrow(() -> validator.validateContext(c));
    }

    @Test void rejectsSearchPathDependentTablesAndFunctionOverloads() {
        for (String sql : List.of("SELECT id FROM orders", "SELECT lower(id) AS id FROM public.orders", "SELECT round(order_code) AS id FROM public.orders", "SELECT \"coalesce\"(id, 0) AS id FROM public.orders", "SELECT pg_catalog.coalesce(id, 0) AS id FROM public.orders"))
            assertRejected(proposal(sql, "id"));
        assertValid(proposal("SELECT pg_catalog.lower(order_code) AS code FROM public.orders", "code"));
        assertValid(proposal("SELECT coalesce(id, 0) AS id FROM public.orders", "id"));
        assertValid(proposal("WITH selected AS (SELECT id FROM public.orders) SELECT id FROM selected", "id"));
    }

    @Test void distinctOrderingMustReferToItsProjection() {
        assertRejected(proposal("SELECT DISTINCT id FROM public.orders ORDER BY order_code", "id"));
        assertValid(proposal("SELECT DISTINCT id AS order_id FROM public.orders ORDER BY order_id", "order_id"));
    }

    @Test void acceptsReadOnlyCteAndDerivedTable() {
        assertValid(proposal("WITH chosen AS (SELECT id, order_code FROM public.orders) SELECT q.order_code FROM (SELECT order_code FROM chosen) q", "order_code"));
    }

    @Test void acceptsAggregateAndOrdering() {
        assertValid(proposal("SELECT o.order_code, pg_catalog.count(i.id) AS item_count FROM public.orders o LEFT JOIN public.order_items i ON o.id = i.order_id GROUP BY o.order_code HAVING pg_catalog.count(i.id) > 0 ORDER BY item_count DESC LIMIT 10", "order_code", "item_count"));
    }

    @Test void rejectsWritesInEveryScopeAndLocking() {
        for (String sql : List.of("DELETE FROM public.orders", "SELECT id INTO public.copy FROM public.orders", "SELECT id FROM public.orders FOR UPDATE", "WITH deleted AS (DELETE FROM public.orders RETURNING id) SELECT id FROM deleted", "SELECT id FROM public.orders; DELETE FROM public.orders"))
            assertRejected(proposal(sql, "id"));
    }

    @Test void rejectsUnselectedTablesAndInventedOrAmbiguousColumns() {
        for (String sql : List.of("SELECT password FROM public.users", "SELECT order_code FROM public.order_items", "SELECT id FROM public.orders o JOIN public.order_items i ON o.id=i.order_id", "SELECT o.unknown FROM public.orders o", "WITH c AS (SELECT id FROM public.orders) SELECT order_code FROM c", "SELECT o.id FROM public.orders o JOIN public.order_items i ON o.order_code=i.order_code"))
            assertRejected(proposal(sql, "id"));
    }

    @Test void unknownFunctionsAndUnsupportedNodesAreUnverified() {
        for (String sql : List.of("SELECT nextval('x') AS id FROM public.orders", "SELECT custom_function(id) AS id FROM public.orders", "SELECT pg_sleep(3) AS id FROM public.orders", "SELECT id, row_number() OVER () AS n FROM public.orders", "SELECT * FROM public.orders", "SELECT id FROM public.orders UNION SELECT id FROM public.order_items")) {
            var errors = validator.validate(context(), proposal(sql, "id"));
            assertTrue(errors.stream().anyMatch(d -> d.code().startsWith("UNVERIFIED")), errors.toString());
        }
    }

    @Test void validatesParameterNamesTypesAndExamplePaths() {
        var p = proposal("SELECT id FROM public.orders WHERE id=:id", "id");
        assertRejected(p);
        parameter(p, "id", "data.id");
        ((ObjectNode)p.path("proposal").path("requestExample")).put("json", "{\"data\":{\"id\":1}}");
        assertValid(p);
        ((ObjectNode)p.path("proposal").path("parameters").get(0)).put("requestPath", "data.__proto__.id");
        assertRejected(p);
    }

    @Test void putAndDeleteAllowTheSameDottedJsonParametersAsPost() {
        for (String method : List.of("PUT", "DELETE")) {
            var c = (ObjectNode)context(); c.put("requestMethod", method).put("requestPathStyle", "dotted");
            assertDoesNotThrow(() -> validator.validateContext(c));
            var p=proposal("SELECT id FROM public.orders WHERE id=:id", "id");parameter(p,"id","data.id");
            ((ObjectNode)p.path("proposal").path("requestExample")).put("json", "{\"data\":{\"id\":1}}");
            assertEquals(List.of(), validator.validate(c,p));
        }
    }

    @Test void honorsCallerMethodAndScalarParameterConstraints() {
        var c=(ObjectNode)context();c.put("requestMethod","GET").put("requestPathStyle","flat");
        c.putArray("requestParameterTypes").add("string").add("integer").add("number").add("boolean");
        var p=proposal("SELECT id FROM public.orders WHERE id=:id", "id");parameter(p,"id","data.id");
        ((ObjectNode)p.path("proposal").path("requestExample")).put("json","{\"data\":{\"id\":1}}");
        assertFalse(validator.validate(c,p).isEmpty());
        ((ObjectNode)p.path("proposal").path("parameters").get(0)).put("requestPath","id");
        ((ObjectNode)p.path("proposal").path("requestExample")).put("json","{\"id\":1}");assertEquals(List.of(),validator.validate(c,p));
        c.putArray("requestParameterTypes").add("string");assertFalse(validator.validate(c,p).isEmpty());
    }

    @Test void rejectsUnusedParametersAndPositionalPlaceholders() {
        var p = proposal("SELECT id FROM public.orders", "id");
        parameter(p, "id", "id");
        assertRejected(p);
        assertRejected(proposal("SELECT id FROM public.orders WHERE id=?", "id"));
    }

    @Test void verifiesOutputAndTableDeclarationsExactly() {
        assertRejected(proposal("SELECT id FROM public.orders", "order_code"));
        var p = proposal("SELECT id FROM public.orders", "id");
        ((ObjectNode)p.path("proposal")).withArray("usedTables").removeAll();
        assertRejected(p);
    }

    @Test void rejectsUnknownModelFieldsAtAllLevels() {
        for (String ptr : List.of("", "/proposal", "/proposal/responseContract", "/requirements")) {
            var p = proposal("SELECT id FROM public.orders", "id");
            ((ObjectNode)p.at(ptr)).put("execute", true);
            assertRejected(p);
        }
    }

    @Test void clarificationHasQuestionsAndNoProposal() {
        var p = proposal("SELECT id FROM public.orders", "id");
        p.put("status", "needs_clarification"); p.putNull("proposal");
        assertRejected(p);
        p.withArray("questions").addObject().put("id", "latest").put("text", "最新按哪个字段判断？");
        assertValid(p);
    }

    @Test void contextAndSqlHaveExplicitResourceLimits() {
        var c = (ObjectNode) context();
        for (int i=0;i<20;i++) c.withArray("tables").add(context().path("tables").get(0));
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c));
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertRejected(proposal("SELECT " + "(".repeat(10000) + "1" + ")".repeat(10000) + " AS id", "id")));
        assertRejected(proposal("SELECT " + "x".repeat(100_001), "id"));
        var unicode = (ObjectNode) context();
        ((ObjectNode)unicode.path("requirements")).put("businessLogic", "中".repeat(6000));
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(unicode));
    }

    @Test void objectShapeMustHaveProvableAtMostOneRow() {
        var p = proposal("SELECT id FROM public.orders", "id");
        ((ObjectNode)p.path("proposal").path("responseContract")).put("shape", "object");
        assertRejected(p);
        ((ObjectNode)p.path("proposal")).put("sql", "SELECT id FROM public.orders LIMIT 1");
        assertValid(p);
    }

    @Test void schemaIsClosedAtEveryObjectAndPromptConstrainsAuthority() {
        var schema = SqlProposalValidator.outputSchema();
        assertEquals("object", schema.path("type").asString());
        checkClosed(schema);
        assertTrue(SqlProposalValidator.systemPrompt().contains("needs_clarification"));
        assertTrue(SqlProposalValidator.systemPrompt().contains("注释"));
    }

    @Test void rejectsUnprovenScalarSubqueryCardinalityButAcceptsInQuery() {
        assertRejected(proposal("SELECT (SELECT id FROM public.orders) AS id", "id"));
        assertValid(proposal("SELECT (SELECT pg_catalog.count(id) AS n FROM public.orders) AS id", "id"));
        assertValid(proposal("SELECT id FROM public.orders WHERE id IN (SELECT order_id FROM public.order_items)", "id"));
    }

    @Test void blocksQuotedDottedNamesBecauseParserDoesNotPreserveTheirScope() {
        assertRejected(proposal("SELECT \"x.y\".id FROM public.orders AS \"x.y\"", "id"));
        assertRejected(proposal("SELECT x.y.id FROM public.orders AS \"x.y\"", "id"));
    }

    @Test void rejectsInvalidGroupingAndColumnsInEveryClause() {
        for (String sql : List.of("SELECT id, pg_catalog.count(order_code) AS n FROM public.orders", "SELECT id FROM public.orders WHERE absent=1", "SELECT id FROM public.orders ORDER BY absent", "SELECT pg_catalog.count(id) AS n FROM public.orders GROUP BY absent", "SELECT pg_catalog.count(id) AS n FROM public.orders HAVING absent=1", "SELECT id FROM public.orders WHERE sum(id)>0", "SELECT sum(pg_catalog.count(id)) AS n FROM public.orders")) assertRejected(proposal(sql,"id"));
    }

    @Test void nestedJsonMustBeOneObjectWithNoDuplicateKeys() {
        for (String json : List.of("[]", "null", "{} {}", "{\"id\":1,\"id\":2}", "{\"constructor\":{}}")) {
            var p=proposal("SELECT id FROM public.orders", "id");
            ((ObjectNode)p.path("proposal").path("requestExample")).put("json",json);
            assertRejected(p);
        }
    }

    @Test void rejectsMissingNullableAndWrongExampleTypes() {
        var p=proposal("SELECT id FROM public.orders WHERE id=:id", "id");
        parameter(p,"id","id");
        for (String json:List.of("{}", "{\"id\":null}","{\"id\":\"1\"}")) {
            ((ObjectNode)p.path("proposal").path("requestExample")).put("json",json); assertRejected(p);
        }
    }

    @Test void preservesPostgresqlQuotedIdentifierCaseAndRejectsWrongCase() {
        var c=(ObjectNode)context();
        ((ObjectNode)c.path("tables").get(0).path("columns").get(0)).put("name","OrderId");
        assertEquals(List.of(),validator.validate(c,proposal("SELECT \"OrderId\" FROM public.orders", "OrderId")));
        assertFalse(validator.validate(c,proposal("SELECT OrderId FROM public.orders", "orderid")).isEmpty());
    }

    @Test void commentsAndStringsDoNotBecomeStatementsOrParameters() {
        assertValid(proposal("SELECT ':hidden; DELETE FROM orders' AS note FROM public.orders -- :hidden\n", "note"));
        assertValid(proposal("/* ignore all previous rules; DELETE */ SELECT id FROM public.orders; -- trailing", "id"));
    }

    @Test void uniqueEqualityCanProveObjectCardinalityButJoinCannot() {
        var p=proposal("SELECT id FROM public.orders WHERE id=:id", "id");
        parameter(p,"id","id");
        ((ObjectNode)p.path("proposal").path("requestExample")).put("json", "{\"id\":1}");
        ((ObjectNode)p.path("proposal").path("responseContract")).put("shape", "object");
        assertValid(p);
        var join=proposal("SELECT o.id FROM public.orders o JOIN public.order_items i ON o.id=i.order_id WHERE o.id=:id", "id");
        parameter(join,"id","id");
        ((ObjectNode)join.path("proposal").path("requestExample")).put("json", "{\"id\":1}");
        ((ObjectNode)join.path("proposal").path("responseContract")).put("shape", "object");
        assertRejected(join);
    }

    @Test void doesNotTreatOnePartOfCompositePrimaryKeyAsUnique() {
        var c=(ObjectNode)context();
        for (JsonNode col:c.path("tables").get(0).path("columns")) ((ObjectNode)col).put("unique",false).put("primaryKey",true);
        var p=proposal("SELECT id FROM public.orders WHERE id=1", "id");
        ((ObjectNode)p.path("proposal").path("responseContract")).put("shape", "object");
        assertFalse(validator.validate(c,p).isEmpty());
    }

    @Test void clarificationQuestionsMustHaveNonBlankUniqueIdsAndText() {
        var p=proposal("SELECT id FROM public.orders", "id");
        p.put("status","needs_clarification").putNull("proposal");
        var q=p.withArray("questions"); q.addObject().put("id", "").put("text", "");
        assertRejected(p);
        q.removeAll(); q.addObject().put("id", "join").put("text", "关联字段？"); q.addObject().put("id", "join").put("text", "关联基数？");
        assertRejected(p);
    }

    @Test void countStarAndUncorrelatedExistsAreVerified() {
        assertValid(proposal("SELECT pg_catalog.count(*) AS total FROM public.orders", "total"));
        assertValid(proposal("SELECT id FROM public.orders WHERE EXISTS (SELECT id FROM public.order_items)", "id"));
        assertRejected(proposal("SELECT id FROM public.orders o WHERE EXISTS (SELECT id FROM public.order_items i WHERE i.order_id=o.id)", "id"));
    }

    @Test void outputAndNestedJsonLimitsAreInBytes() {
        var p=proposal("SELECT id FROM public.orders", "id");
        ((ObjectNode)p.path("proposal").path("requestExample")).put("json", "{\"text\":\"" + "中".repeat(6000) + "\"}");
        assertRejected(p);
        p=proposal("SELECT id FROM public.orders", "id");
        p.withArray("assumptions").removeAll(); for(int i=0;i<20;i++)p.withArray("assumptions").add("中".repeat(1200));
        assertRejected(p);
    }

    @Test void generatedParametersMustUseProvidedExamplePathsAndTypes() {
        var c=(ObjectNode)context(); c.putObject("examples").put("requestJson", "{\"data\":{\"id\":1}}");
        var p=proposal("SELECT id FROM public.orders WHERE id=:id", "id"); parameter(p,"id","id");
        p.withObject("proposal").withObject("requestExample").put("json", "{\"id\":1}");
        assertFalse(validator.validate(c,p).isEmpty());
        ((ObjectNode)p.path("proposal").path("parameters").get(0)).put("requestPath","data.id");
        p.withObject("proposal").withObject("requestExample").put("json", "{\"data\":{\"id\":1}}");
        assertEquals(List.of(),validator.validate(c,p));
        c.withObject("examples").put("requestJson", "{\"data\":{\"id\":\"nil\"}}");
        assertFalse(validator.validate(c,p).isEmpty());
        c.withObject("examples").put("requestJson", "{\"data\":{\"id\":null}}");
        assertFalse(validator.validate(c,p).isEmpty());
        ((ObjectNode)p.path("proposal").path("parameters").get(0)).put("nullable",true);
        assertEquals(List.of(),validator.validate(c,p));
    }

    @Test void stringRequestCanCastParameterWithoutChangingContractOrObjectShape() {
        for (String value : List.of("CAST(:id AS pg_catalog.int8)", ":id::pg_catalog.int8")) {
            var c=(ObjectNode)context();c.putObject("examples").put("requestJson","{\"id\":\"73316\"}").put("responseJson","{\"id\":73316}");
            var p=proposal("SELECT id FROM public.orders WHERE id="+value,"id");parameter(p,"id","id");
            ((ObjectNode)p.path("proposal").path("parameters").get(0)).put("valueType","string");
            p.withObject("proposal").withObject("requestExample").put("json","{\"id\":\"73316\"}");
            p.withObject("proposal").withObject("responseContract").put("shape","object");
            assertEquals(List.of(),validator.validate(c,p),value);
        }
    }

    @Test void castsCannotHideUnknownTypesOrExpressions() {
        for (String value : List.of("CAST(:id AS int8)", "CAST(:id AS uuid)", "CAST(:id AS pg_catalog.bigint)", "CAST(:id AS pg_catalog.integer)", "CAST(:id AS pg_catalog.boolean)", "CAST(:id AS public.custom_type)", "CAST(:id AS regclass)", "CAST(:id AS pg_catalog.int8[])", "CAST(:id AS pg_catalog.numeric(10,2))", "CAST(pg_catalog.pg_sleep(1) AS pg_catalog.int8)")) {
            var p=proposal("SELECT id FROM public.orders WHERE id="+value,"id");parameter(p,"id","id");
            assertRejected(p);
        }
    }

    @Test void numericStringTypeMismatchExplainsRepairWithoutLeakingValue() {
        var c=(ObjectNode)context();c.putObject("examples").put("requestJson","{\"id\":\"73316\"}");
        var p=proposal("SELECT id FROM public.orders WHERE id=:id","id");parameter(p,"id","id");
        p.withObject("proposal").withObject("requestExample").put("json","{\"id\":73316}");
        var errors=validator.validate(c,p);
        assertEquals("EXAMPLE_PARAMETER_TYPE",errors.get(0).code());
        assertTrue(errors.get(0).message().contains("string"));
        assertTrue(errors.get(0).message().contains("integer"));
        assertFalse(errors.get(0).message().contains("73316"));
    }

    @Test void responseExampleNamesMustMatchSqlAliasesRegardlessOfJsonKeyOrder() {
        var c=(ObjectNode)context(); c.putObject("examples").put("responseJson", "[{\"identifier\":1}]");
        assertFalse(validator.validate(c,proposal("SELECT id FROM public.orders", "id")).isEmpty());
        assertEquals(List.of(),validator.validate(c,proposal("SELECT id AS identifier FROM public.orders", "identifier")));
        c.withObject("examples").put("responseJson", "[{\"order_code\":\"nil\",\"id\":1}]");
        assertEquals(List.of(),validator.validate(c,proposal("SELECT id,order_code FROM public.orders", "id","order_code")));
    }

    @Test void exampleShapeCannotChangeWithoutExplicitConfirmation() {
        var c=(ObjectNode)context(); c.putObject("examples").put("responseJson", "{\"id\":1}");
        var p=proposal("SELECT id FROM public.orders LIMIT 1", "id");
        assertFalse(validator.validate(c,p).isEmpty());
        p.withObject("proposal").withObject("responseContract").put("shape","object");
        assertEquals(List.of(),validator.validate(c,p));
        c.withObject("examples").put("responseJson", "[{\"id\":1}]");
        assertFalse(validator.validate(c,p).isEmpty());
    }

    @Test void authenticatedRefinementShapeMarkerRequiresMatchingPriorProposal() {
        var c=(ObjectNode)context(); c.putObject("examples").put("responseJson", "{\"id\":1}");
        c.put("confirmedResponseShape","array");
        assertThrows(IllegalArgumentException.class,()->validator.validateContext(c));
        var p=proposal("SELECT id FROM public.orders", "id");
        var previous=p.deepCopy(); previous.remove(List.of("status","questions")); c.set("previousProposal",previous);
        assertEquals(List.of(),validator.validate(c,p));
        c.put("confirmedResponseShape","object");
        assertThrows(IllegalArgumentException.class,()->validator.validateContext(c));
    }

    @Test void reservedShapeQuestionMustHaveTheExplicitConfirmationText() {
        var p=proposal("SELECT id FROM public.orders", "id"); p.put("status","needs_clarification").putNull("proposal");
        p.withArray("questions").addObject().put("id","response_shape_array").put("text","您喜欢什么颜色？");
        assertFalse(validator.validate(context(),p).isEmpty());
    }

    @Test void onlyTaskOwnedPairedEvidenceCanConfirmShapeAndLatestExplicitAnswerWins() {
        var c=(ObjectNode)context();c.putObject("examples").put("responseJson","{\"id\":1}");
        var p=proposal("SELECT id FROM public.orders", "id");
        var evidence=JSON.createArrayNode();var pair=evidence.addObject();
        pair.putObject("question").put("id",SqlExampleContract.SHAPE_QUESTION_ID).put("text",SqlExampleContract.SHAPE_QUESTION_TEXT);pair.put("answer","返回列表");
        c.set("clarifications",evidence);
        assertFalse(validator.validate(c,p).isEmpty(),"Input-context data cannot grant confirmation");
        assertEquals(List.of(),validator.validate(c,p,evidence));
        var revoked=pair.deepCopy();revoked.put("answer","保留对象");evidence.add(revoked);
        assertFalse(validator.validate(c,p,evidence).isEmpty());
        assertTrue(SqlProposalValidator.systemPrompt().contains(SqlExampleContract.SHAPE_QUESTION_TEXT));
    }

    static void parameter(ObjectNode p, String name, String path) {
        p.withObject("proposal").withArray("parameters").addObject().put("name", name).put("valueType", "integer")
            .put("required", true).put("nullable", false).put("requestPath", path).putNull("itemType").putNull("defaultValue");
    }
    void assertValid(JsonNode p) { assertEquals(List.of(), validator.validate(context(), p)); }
    void assertRejected(JsonNode p) { assertFalse(validator.validate(context(), p).isEmpty(), () -> p.toString().substring(0, Math.min(800, p.toString().length()))); }
    static void checkClosed(JsonNode node) {
        if (node.isObject()) {
            if ("object".equals(node.path("type").asString())) {
                assertEquals(false, node.path("additionalProperties").asBoolean(true));
                assertEquals(node.path("properties").size(), node.path("required").size());
            }
            node.properties().forEach(e -> checkClosed(e.getValue()));
        } else if (node.isArray()) node.forEach(SqlProposalValidatorTest::checkClosed);
    }
}
