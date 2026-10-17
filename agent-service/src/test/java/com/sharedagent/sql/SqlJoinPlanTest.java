package com.sharedagent.sql;

import com.sharedagent.capability.AgentRegistry;
import com.sharedagent.model.ModelException;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import static com.sharedagent.sql.SqlProposalValidator.JSON;
import static org.junit.jupiter.api.Assertions.*;

class SqlJoinPlanTest {
    static ObjectNode context() {
        var c = SqlQueryPlanTest.context();
        var staff = (ObjectNode) c.path("tables").get(0);
        ((ObjectNode) staff.path("columns").get(0)).put("type", "numeric(9,0)");
        var tables = c.withArray("tables");
        tables.add(table("bfm_staff_org", "staff_id", "numeric(9,0)", false, "org_id", "numeric(9,0)", false));
        var org = table("bfm_org", "org_id", "numeric(9,0)", true, "org_name", "character varying", false);
        tables.add(org);
        c.withObject("requirements").put("businessLogic", "按 phone 精确查询员工并关联所属机构，返回所有匹配的员工机构关系");
        c.withArray("relations").add("bfm_staff.staff_id 关联 bfm_staff_org.staff_id，bfm_staff_org.org_id 关联 bfm_org.org_id");
        c.withObject("examples").put("responseJson", "{\"code\":200,\"success\":true,\"data\":{\"resultCode\":\"0\",\"resultMessage\":\"处理成功\",\"info\":[{\"staffName\":\"样例姓名\",\"staffCode\":\"SAMPLE\",\"orgName\":\"样例机构\",\"staffId\":42,\"orgId\":7}]},\"msg\":\"操作成功\"}");
        return c;
    }

    static ObjectNode table(String name, String first, String firstType, boolean firstPrimary, String second, String secondType, boolean secondPrimary) {
        var t = JSON.createObjectNode().put("schema", "ids_busi").put("name", name);
        var columns = t.putArray("columns");
        columns.addObject().put("name", first).put("type", firstType).put("nullable", false).put("primaryKey", firstPrimary).put("unique", false);
        columns.addObject().put("name", second).put("type", secondType).put("nullable", false).put("primaryKey", secondPrimary).put("unique", false);
        t.putArray("foreignKeys");
        return t;
    }

    static ObjectNode plan() {
        return (ObjectNode) JSON.readTree("""
            {"status":"planned","questions":[],"table":"ids_busi.bfm_staff",
             "joins":[{"left":"ids_busi.bfm_staff.staff_id","right":"ids_busi.bfm_staff_org.staff_id"},
                      {"left":"ids_busi.bfm_staff_org.org_id","right":"ids_busi.bfm_org.org_id"}],
             "fields":[{"source":"ids_busi.bfm_staff.staff_name","outputField":"staffName"},
                       {"source":"ids_busi.bfm_staff.staff_code","outputField":"staffCode"},
                       {"source":"ids_busi.bfm_org.org_name","outputField":"orgName"},
                       {"source":"ids_busi.bfm_staff.staff_id","outputField":"staffId"},
                       {"source":"ids_busi.bfm_org.org_id","outputField":"orgId"}],
             "filters":[{"source":"ids_busi.bfm_staff.phone","requestPath":"phone"}]}
            """);
    }

    static JsonNode compile(JsonNode c, JsonNode p) { return new AgentRegistry().get("sql-interface").decodeModelOutput(c, p); }

    @Test void latestRequirementsCompileThreeTableDraftUsingNewExamplesAndRootResponse() {
        for (String requirement : List.of("根据最新的出入参要求，输出sql", "按最新需求调整", "根据最新入参示例和最新响应示例生成 SQL")) {
            var c = context();
            SqlQueryPlanTest.latestExamples(c, requirement, "{\"staffName\":\"synthetic\",\"staffCode\":\"SYNTHETIC\",\"orgName\":\"synthetic org\",\"staffId\":42,\"orgId\":7}");
            var frozen = c.deepCopy(); var p = plan();
            ((ObjectNode) p.path("filters").get(0)).put("requestPath", "data.phone");
            var result = compile(c, p);
            assertEquals("proposed", result.path("status").asString(), requirement);
            var proposal = result.path("proposal"); var parameter = proposal.path("parameters").get(0);
            assertEquals(1, proposal.path("parameters").size());
            assertEquals("data_phone", parameter.path("name").asString());
            assertEquals("data.phone", parameter.path("requestPath").asString());
            assertEquals("string", parameter.path("valueType").asString());
            assertTrue(proposal.path("sql").asString().endsWith("WHERE t0.\"phone\" = :data_phone"));
            assertEquals(3, proposal.path("usedTables").size());
            assertEquals("{\"data\":{\"phone\":\"synthetic\"}}", proposal.path("requestExample").path("json").asString());
            assertEquals(List.of("staffName", "staffCode", "orgName", "staffId", "orgId"), SqlProposalValidator.strings(proposal.path("outputFields")));
            String script = JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString()).path("script").asString();
            assertEquals("def row = rows.singleOrNull()\nreturn row == null ? null : ['staffName':row['staffName'], 'staffCode':row['staffCode'], 'orgName':row['orgName'], 'staffId':row['staffId'], 'orgId':row['orgId']]", script);
            assertEquals(List.of(), new SqlProposalValidator().validate(c, result));
            assertEquals(frozen, c, "historical reference configuration must remain unchanged");
        }
    }

    @Test void latestArtifactReferencesDoNotAuthorizeLatestRecordsOrOtherUnsupportedQueries() {
        for (String requirement : List.of("根据最新要求取最新一条员工记录", "最新记录", "根据最新的出入参要求，查询最新记录", "按最新需求调整，按 org_id 排序", "按最新需求调整，分页", "根据最新要求取最早记录", "按最新配置查询员工", "按最新版本查询员工")) {
            var c = context(); c.withObject("requirements").put("businessLogic", requirement);
            var result = compile(c, plan());
            assertEquals("needs_clarification", result.path("status").asString(), requirement);
            assertTrue(result.path("proposal").isNull(), requirement);
        }
    }

    @Test void compilesEmployeeOrgTreeAndCompleteConfigurationWithValidatedSql() {
        var c = context();
        var output = compile(c, plan());
        var p = output.path("proposal");
        assertEquals("proposed", output.path("status").asString());
        assertEquals("SELECT t0.\"staff_name\" AS \"staffName\", t0.\"staff_code\" AS \"staffCode\", t2.\"org_name\" AS \"orgName\", t0.\"staff_id\" AS \"staffId\", t2.\"org_id\" AS \"orgId\" FROM \"ids_busi\".\"bfm_staff\" AS t0 INNER JOIN \"ids_busi\".\"bfm_staff_org\" AS t1 ON t0.\"staff_id\" = t1.\"staff_id\" INNER JOIN \"ids_busi\".\"bfm_org\" AS t2 ON t1.\"org_id\" = t2.\"org_id\" WHERE t0.\"phone\" = :phone", p.path("sql").asString());
        assertEquals(List.of("staffName", "staffCode", "orgName", "staffId", "orgId"), SqlProposalValidator.strings(p.path("outputFields")));
        assertEquals("string", p.path("parameters").get(0).path("valueType").asString());
        assertEquals("integer", p.path("responseContract").path("fields").get(3).path("valueType").asString());
        assertEquals("{\"phone\":\"001234\"}", p.path("requestExample").path("json").asString());
        assertEquals(List.of(), new SqlProposalValidator().validate(c, output));
        var script = JSON.readTree(p.path("responseContract").path("envelope").path("json").asString()).path("script").asString();
        assertTrue(script.contains("'orgName':row['orgName']"));
        assertFalse(script.contains("SAMPLE"));
        assertFalse(script.contains("样例"));
        assertEquals(3, p.path("usedTables").size());
    }

    @Test void schemaUsesClosedSourceEnumsAndUniqueRequestOwnerAsMainTable() {
        var schema = new AgentRegistry().get("sql-interface").outputSchema(context());
        assertEquals(List.of("ids_busi.bfm_staff"), SqlProposalValidator.strings(schema.path("properties").path("table").path("enum")));
        assertFalse(schema.path("additionalProperties").asBoolean());
        assertTrue(schema.path("properties").has("joins"));
        var field = schema.path("properties").path("fields").path("items");
        assertTrue(field.path("properties").has("source"));
        assertFalse(field.path("properties").has("column"));
        assertTrue(field.path("properties").path("source").path("enum").toString().contains("ids_busi.bfm_org.org_name"));
        assertFalse(schema.toString().contains("001234"));
    }

    @Test void contextAndPlanReorderingAndReversedJoinDirectionDoNotChangeOutput() {
        var c = context(); var p = plan(); var expected = compile(c, p);
        rotate(c.withArray("tables")); rotate(c.withArray("tables"));
        rotate(p.withArray("joins")); rotate(p.withArray("fields"));
        for (var join : p.path("joins")) {
            String left = join.path("left").asString();
            ((ObjectNode) join).put("left", join.path("right").asString()).put("right", left);
        }
        assertEquals(expected, compile(c, p));
    }

    @Test void duplicateJoinAndDisconnectedSelectedTableAreRejected() {
        var p = plan(); p.withArray("joins").set(1, p.path("joins").get(0).deepCopy());
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
        p = plan(); p.withArray("joins").remove(1);
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
    }

    @Test void cyclesAreRejectedEvenWhenAllTablesAppear() {
        var c = context();
        var org = (ObjectNode) c.path("tables").get(2);
        org.withArray("columns").addObject().put("name", "staff_id").put("type", "numeric(9,0)").put("primaryKey", false).put("unique", false).put("nullable", false);
        var p = plan();
        p.withArray("joins").addObject().put("left", "ids_busi.bfm_staff.staff_id").put("right", "ids_busi.bfm_org.staff_id");
        assertInvalid(c, p, "QUERY_PLAN_INVALID");
    }

    @Test void selfJoinAndCrossSemanticKeysAreRejected() {
        var p = plan();
        ((ObjectNode) p.path("joins").get(0)).put("right", "ids_busi.bfm_staff.staff_id");
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
        p = plan();
        ((ObjectNode) p.path("joins").get(0)).put("right", "ids_busi.bfm_staff_org.org_id");
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
    }

    @Test void incompatibleTypesAndNonUniqueRelationEndsAreRejected() {
        var c = context();
        ((ObjectNode) c.path("tables").get(1).path("columns").get(0)).put("type", "text");
        assertInvalid(c, plan(), "QUERY_PLAN_INVALID");
        c = context();
        ((ObjectNode) c.path("tables").get(0).path("columns").get(0)).put("primaryKey", false).put("unique", false);
        assertInvalid(c, plan(), "QUERY_PLAN_INVALID");
    }

    @Test void compositePrimaryKeyDoesNotMakeAnIndividualColumnUnique() {
        var c = context();
        ((ObjectNode) c.path("tables").get(0).path("columns").get(0)).put("unique", false);
        ((ObjectNode) c.path("tables").get(0).path("columns").get(1)).put("primaryKey", true);
        assertInvalid(c, plan(), "QUERY_PLAN_INVALID");
    }

    @Test void supportedNumericAndTextFamiliesCanJoinWithoutModelCasts() {
        var c = context();
        ((ObjectNode) c.path("tables").get(1).path("columns").get(0)).put("type", "bigint");
        assertEquals(List.of(), new SqlProposalValidator().validate(c, compile(c, plan())));
        ((ObjectNode) c.path("tables").get(1).path("columns").get(1)).put("type", "varchar(30)");
        ((ObjectNode) c.path("tables").get(2).path("columns").get(0)).put("type", "text");
        c.withObject("examples").put("responseJson", "[{\"staffName\":\"x\",\"staffCode\":\"x\",\"orgName\":\"x\",\"staffId\":1,\"orgId\":\"o1\"}]");
        assertEquals(List.of(), new SqlProposalValidator().validate(c, compile(c, plan())));
    }

    @Test void sourceTokensMustExistAndCannotCarrySqlOrExpressions() {
        for (String source : List.of("ids_busi.bfm_staff.password", "other.bfm_staff.phone", "ids_busi.bfm_staff.phone OR 1=1", "pg_catalog.lower(ids_busi.bfm_staff.phone)")) {
            var p = plan(); ((ObjectNode) p.path("filters").get(0)).put("source", source);
            assertInvalid(context(), p, "MODEL_OUTPUT_INVALID");
        }
    }

    @Test void outputStaffIdCannotUseOrgIdEvenWhenStaffIdAppearsInTwoTables() {
        var p = plan(); ((ObjectNode) p.path("fields").get(3)).put("source", "ids_busi.bfm_org.org_id");
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
    }

    @Test void filtersCannotCrossKnownNamesOrOmitAnyInput() {
        var p = plan(); ((ObjectNode) p.path("filters").get(0)).put("source", "ids_busi.bfm_staff.staff_name");
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
        p = plan(); p.putArray("filters");
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
        var c = context(); c.withObject("examples").put("requestJson", "{\"phone\":\"001234\",\"staffCode\":\"S001\"}");
        assertInvalid(c, plan(), "QUERY_PLAN_INVALID");
    }

    @Test void cannotOmitOrDuplicateAnOutputField() {
        var p = plan(); p.withArray("fields").remove(0);
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
        p = plan(); p.withArray("fields").add(p.path("fields").get(0).deepCopy());
        assertInvalid(context(), p, "QUERY_PLAN_INVALID");
    }

    @Test void unknownFieldsJoinKindsAndFreeExecutableTextAreSchemaErrors() {
        for (String key : List.of("sql", "script", "joinType", "aliases")) {
            var p = plan(); p.put(key, "LEFT JOIN");
            assertInvalid(context(), p, "MODEL_OUTPUT_INVALID");
        }
        var p = plan(); ((ObjectNode) p.path("joins").get(0)).put("joinType", "LEFT");
        assertInvalid(context(), p, "MODEL_OUTPUT_INVALID");
    }

    @Test void unsupportedBusinessSemanticsAskInsteadOfSilentlyBecomingInnerJoin() {
        for (String requirement : List.of("左连接保留无机构员工", "LEFT OUTER JOIN", "查询员工分页", "按机构聚合统计员工", "phone 模糊匹配", "phone 可选", "按 org_id 倒序")) {
            var c = context(); c.withObject("requirements").put("businessLogic", requirement);
            assertEquals("needs_clarification", compile(c, plan()).path("status").asString(), requirement);
        }
    }

    @Test void nestedPathAndNumericStringCastAreProgramOwnedAndExamplesStayExact() {
        var c = context(); c.withObject("examples").put("requestJson", "{\"data\":{\"staffId\":\"9007199254740993\"}}");
        var p = plan(); p.putArray("filters").addObject().put("source", "ids_busi.bfm_staff.staff_id").put("requestPath", "data.staffId");
        var output = compile(c, p); var proposal = output.path("proposal");
        assertTrue(proposal.path("sql").asString().contains("t0.\"staff_id\" = CAST(:data_staffId AS pg_catalog.numeric)"));
        assertEquals("string", proposal.path("parameters").get(0).path("valueType").asString());
        assertEquals("data.staffId", proposal.path("parameters").get(0).path("requestPath").asString());
        assertTrue(proposal.path("requestExample").path("json").asString().contains("9007199254740993"));
        assertEquals(List.of(), new SqlProposalValidator().validate(c, output));
    }

    @Test void mainTableMustOwnAFilterEvenWhenRequestNameHasNoUniqueTable() {
        var c = context(); c.withObject("examples").put("requestJson", "{\"lookup\":\"001234\"}");
        var p = plan(); p.put("table", "ids_busi.bfm_org");
        ((ObjectNode) p.path("filters").get(0)).put("requestPath", "lookup");
        assertInvalid(c, p, "QUERY_PLAN_INVALID");
    }

    @Test void twoTableJoinAndSingleTableLegacyContractBothWork() {
        var c = context(); c.withArray("tables").remove(2);
        c.withObject("examples").put("responseJson", "[{\"staffId\":1,\"orgId\":2}]");
        var p = plan(); p.withArray("joins").remove(1);
        var fields = p.putArray("fields");
        fields.addObject().put("source", "ids_busi.bfm_staff.staff_id").put("outputField", "staffId");
        fields.addObject().put("source", "ids_busi.bfm_staff_org.org_id").put("outputField", "orgId");
        assertEquals(List.of(), new SqlProposalValidator().validate(c, compile(c, p)));
        var single = SqlQueryPlanTest.context();
        assertFalse(SqlQueryPlan.schema(single).path("properties").has("joins"));
        assertEquals(List.of(), new SqlProposalValidator().validate(single, compile(single, SqlQueryPlanTest.plan())));
    }

    @Test void moreThanThreeTablesNeedClarification() {
        var c = context(); c.withArray("tables").add(table("extra", "id", "bigint", true, "name", "text", false));
        assertEquals("needs_clarification", compile(c, plan()).path("status").asString());
    }

    @Test void clarificationHasNoPartialJoinPlanOrProposal() {
        var p = plan(); p.put("status", "needs_clarification");
        p.putArray("questions").addObject().put("id", "relation").put("text", "请明确员工机构对应关系");
        p.putArray("joins"); p.putArray("fields"); p.putArray("filters");
        var c = context(); var output = compile(c, p);
        assertEquals("needs_clarification", output.path("status").asString());
        assertTrue(output.path("proposal").isNull());
        assertEquals(List.of(), new SqlProposalValidator().validate(c, output));
        p.withArray("joins").add(plan().path("joins").get(0));
        assertInvalid(c, p, "QUERY_PLAN_INVALID");
    }

    @Test void flatSingleObjectRequiresRuntimeCapabilityAndKeepsItsCardinalityContract() {
        var c = context();
        c.withObject("examples").put("responseJson", "{\"staffName\":\"样例\",\"staffCode\":\"S1\",\"orgName\":\"机构\",\"staffId\":42,\"orgId\":7}");
        assertEquals("needs_clarification", compile(c, plan()).path("status").asString());
        c.put("supportsSingleObjectResponse", true);
        var output = compile(c, plan());
        assertEquals("proposed", output.path("status").asString());
        var proposal = output.path("proposal");
        String script = JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString()).path("script").asString();
        assertTrue(script.contains("rows.singleOrNull()"));
        assertTrue(proposal.path("changeSummary").toString().contains("多行"));
        assertTrue(proposal.path("changeSummary").toString().contains("null"));
        assertEquals(List.of(), new SqlProposalValidator().validate(c, output));
    }

    @Test void flatMissingOrgColumnsAsksBeforeImpossiblePlanSchemaCanFail() {
        var c = SqlQueryPlanTest.context(); c.put("supportsSingleObjectResponse", true);
        c.withObject("examples").put("responseJson", "{\"staffName\":\"样例\",\"staffCode\":\"S1\",\"orgName\":\"机构\",\"staffId\":42,\"orgId\":7}");
        var output = SqlQueryPlan.preflight(c);
        assertEquals("needs_clarification", output.path("status").asString());
        assertTrue(output.path("questions").toString().contains("补选"));
        assertTrue(output.path("proposal").isNull());
    }

    @Test void flatObjectTypeConflictAlsoUsesTheSampleRecord() {
        var c = context(); c.put("supportsSingleObjectResponse", true);
        c.withObject("examples").put("responseJson", "{\"staffName\":\"样例\",\"staffCode\":\"S1\",\"orgName\":\"机构\",\"staffId\":\"42\",\"orgId\":7}");
        assertEquals("needs_clarification", compile(c, plan()).path("status").asString());
    }

    @Test void returningOneObjectDoesNotAuthorizeTakingAnArbitraryFirstRow() {
        for (boolean joined : List.of(false, true)) {
            var c = joined ? context() : SqlQueryPlanTest.context();
            c.put("supportsSingleObjectResponse", true);
            c.withObject("examples").put("responseJson", joined
                ? "{\"staffName\":\"例\",\"staffCode\":\"S1\",\"orgName\":\"机构\",\"staffId\":42,\"orgId\":7}"
                : "{\"staffName\":\"例\",\"staffCode\":\"S1\",\"staffId\":42}");
            c.withObject("requirements").put("businessLogic", "按 phone 精确查询，最终返回一条对象");
            var p = joined ? plan() : SqlQueryPlanTest.plan();
            assertEquals("proposed", compile(c, p).path("status").asString());
            c.withObject("requirements").put("businessLogic", "按 phone 查询，任取第一条对象");
            assertEquals("needs_clarification", compile(c, p).path("status").asString());
        }
    }

    private static void rotate(ArrayNode array) { array.add(array.remove(0)); }

    private static void assertInvalid(JsonNode c, JsonNode p, String code) {
        var failure = assertThrows(ModelException.class, () -> compile(c, p));
        assertEquals(code, failure.code(), failure.getMessage());
    }
}
