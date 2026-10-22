package com.sharedagent.sql;

import com.sharedagent.capability.AgentRegistry;
import com.sharedagent.model.ModelException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static com.sharedagent.sql.SqlProposalValidatorTest.JSON;
import static org.junit.jupiter.api.Assertions.*;

class SqlQueryPlanTest {
    static ObjectNode context() {
        var c=(ObjectNode)JSON.readTree("""
          {"generationMode":"query-plan.v1","dialect":"postgresql","supportsGroovyResponse":true,
           "requestMethod":"POST","requestPathStyle":"dotted","requestParameterTypes":["string","integer","number","boolean"],
           "tables":[{"schema":"ids_busi","name":"bfm_staff","columns":[
             {"name":"staff_id","type":"bigint","nullable":false,"primaryKey":true,"unique":true},
             {"name":"staff_name","type":"character varying","nullable":true,"primaryKey":false,"unique":false},
             {"name":"staff_code","type":"text","nullable":false,"primaryKey":false,"unique":false},
             {"name":"phone","type":"character varying","nullable":true,"primaryKey":false,"unique":false}],"foreignKeys":[]}],
           "relations":[],"requirements":{"businessLogic":"按 phone 查询所有匹配员工，按返回示例返回","inputs":[],"outputs":[]}}
          """);
        c.putObject("examples").put("requestJson","{\"phone\":\"001234\"}")
            .put("responseJson","{\"code\":200,\"success\":true,\"data\":{\"resultCode\":\"0\",\"resultMessage\":\"处理成功\",\"info\":[{\"staffName\":\"示例\",\"staffCode\":\"DEMO\",\"staffId\":42}]},\"msg\":\"操作成功\"}");
        return c;
    }
    static ObjectNode plan() { return (ObjectNode)JSON.readTree("""
      {"status":"planned","questions":[],"table":"ids_busi.bfm_staff",
       "fields":[{"column":"staff_name","outputField":"staffName"},{"column":"staff_code","outputField":"staffCode"},{"column":"staff_id","outputField":"staffId"}],
       "filters":[{"column":"phone","requestPath":"phone"}]}
      """); }
    static JsonNode compile(JsonNode c,JsonNode p){return new AgentRegistry().get("sql-interface").decodeModelOutput(c,p);}
    static void latestExamples(ObjectNode c,String requirement,String responseJson) {
        c.put("supportsSingleObjectResponse",true);
        c.withObject("requirements").put("businessLogic",requirement);
        c.withObject("examples").put("requestJson","{\"data\":{\"phone\":\"synthetic\"}}")
            .put("responseJson",responseJson);
        c.put("currentSql","SELECT staff_id AS legacyId FROM ids_busi.bfm_staff WHERE staff_id = :legacy_id");
        c.putArray("currentParameters").addObject().put("name","legacy_id").put("requestPath","legacy.id").put("valueType","integer");
        c.putObject("currentResponse").put("jsonExample","{\"legacy\":{\"id\":42}}")
            .put("responseShape","array").put("responseEncoding","groovy-response.v1")
            .put("responseTemplate","{\"data\":[]}").put("responseScript","return [legacyId:rows.singleOrNull(),orgName:'old']");
    }
    @Test void latestRequirementsUseNewNestedInputAndRootResponseInsteadOfStaleDraft() {
        for(String requirement:java.util.List.of("根据最新的出入参要求，输出sql","按最新需求调整","根据最新入参示例和最新响应示例生成 SQL")) {
            var c=context();latestExamples(c,requirement,"{\"staffName\":\"synthetic\",\"staffCode\":\"SYNTHETIC\",\"staffId\":42}");
            var frozen=c.deepCopy();var p=plan();((ObjectNode)p.path("filters").get(0)).put("requestPath","data.phone");
            var result=compile(c,p);assertEquals("proposed",result.path("status").asString(),requirement);
            var proposal=result.path("proposal");var parameter=proposal.path("parameters").get(0);
            assertEquals(1,proposal.path("parameters").size());
            assertEquals("data_phone",parameter.path("name").asString());
            assertEquals("data.phone",parameter.path("requestPath").asString());
            assertEquals("string",parameter.path("valueType").asString());
            assertTrue(proposal.path("sql").asString().endsWith("WHERE \"phone\" = :data_phone"));
            assertEquals("{\"data\":{\"phone\":\"synthetic\"}}",proposal.path("requestExample").path("json").asString());
            assertEquals(java.util.List.of("staffName","staffCode","staffId"),SqlProposalValidator.strings(proposal.path("outputFields")));
            String script=JSON.readTree(proposal.path("responseContract").path("envelope").path("json").asString()).path("script").asString();
            assertEquals("def row = rows.singleOrNull()\nreturn row == null ? null : ['staffName':row['staffName'], 'staffCode':row['staffCode'], 'staffId':row['staffId']]",script);
            assertEquals(java.util.List.of(),new SqlProposalValidator().validate(c,result));
            assertEquals(frozen,c,"historical reference configuration must remain unchanged");
        }
    }
    @Test void latestArtifactReferencesDoNotHideRealUnsupportedQuerySemantics() {
        for(String requirement:java.util.List.of("根据最新要求取最新一条员工记录","最新记录","根据最新的出入参要求，查询最新记录","按最新需求调整，按 staff_id 排序","按最新需求调整，分页","根据最新要求取最早记录","按最新配置查询员工","按最新版本查询员工")) {
            var c=context();c.withObject("requirements").put("businessLogic",requirement);
            var result=compile(c,plan());
            assertEquals("needs_clarification",result.path("status").asString(),requirement);
            assertTrue(result.path("proposal").isNull(),requirement);
        }
    }
    @Test void explicitFlatAliasCanBeInterpretedWithoutSameNamedDatabaseColumn() {
        var c=context();c.put("supportsSingleObjectResponse",true);
        c.withObject("requirements").put("businessLogic","按 phone 精确查询，employeeName 对应 staff_name");
        c.withObject("examples").put("responseJson","{\"employeeName\":\"示例\"}");
        assertNull(SqlQueryPlan.preflight(c));
        var p=plan();p.putArray("fields").addObject().put("column","staff_name").put("outputField","employeeName");
        assertEquals("proposed",compile(c,p).path("status").asString());
    }
    @Test void compilesEmployeeQueryAndCompleteConfigurationWithoutModelCode() {
        var c=context();var result=compile(c,plan());var p=result.path("proposal");
        assertEquals("SELECT \"staff_name\" AS \"staffName\", \"staff_code\" AS \"staffCode\", \"staff_id\" AS \"staffId\" FROM \"ids_busi\".\"bfm_staff\" WHERE \"phone\" = :phone",p.path("sql").asString());
        assertEquals("string",p.path("parameters").get(0).path("valueType").asString());
        assertEquals("integer",p.path("responseContract").path("fields").get(2).path("valueType").asString());
        assertEquals("{\"phone\":\"001234\"}",p.path("requestExample").path("json").asString());
        assertEquals(java.util.List.of(),new SqlProposalValidator().validate(c,result));
        var script=JSON.readTree(p.path("responseContract").path("envelope").path("json").asString()).path("script").asString();
        assertTrue(script.contains("rows"));assertFalse(script.contains("DEMO"));assertFalse(script.contains("示例"));
        assertFalse(p.path("sql").asString().contains("LIMIT"));
    }
    @Test void schemaContainsOnlyPlanFieldsAndFrozenEnums() {
        var schema=new AgentRegistry().get("sql-interface").outputSchema(context());
        assertTrue(schema.path("properties").has("filters"));
        assertFalse(schema.path("properties").has("proposal"));
        assertTrue(schema.toString().contains("staff_name"));assertFalse(schema.toString().contains("001234"));
    }
    @Test void rejectsDirectSqlAndInventedNamesRatherThanFallingBack() {
        var p=plan();p.put("sql","SELECT 1");assertThrows(ModelException.class,()->compile(context(),p));
        p.remove("sql");p.put("table","public.users");assertThrows(ModelException.class,()->compile(context(),p));
        p.put("table","ids_busi.bfm_staff");((ObjectNode)p.path("fields").get(0)).put("column","password");assertThrows(ModelException.class,()->compile(context(),p));
    }
    @Test void rejectsSwappedKnownFieldMappingsAndMissingRequestFilters() {
        var p=plan();((ObjectNode)p.path("fields").get(0)).put("column","staff_code");assertThrows(ModelException.class,()->compile(context(),p));
        var p2=plan();p2.putArray("filters");assertThrows(ModelException.class,()->compile(context(),p2));
    }
    @Test void neverEmbedsParameterExampleInSql() {
        var c=context();c.withObject("examples").put("requestJson","{\"phone\":\"x' OR 1=1 --\"}");
        var p=compile(c,plan()).path("proposal");assertFalse(p.path("sql").asString().contains("OR 1=1"));
        assertEquals("x' OR 1=1 --",JSON.readTree(p.path("requestExample").path("json").asString()).path("phone").asString());
    }
    @Test void ordersFieldsByResponseExampleRegardlessOfPlanOrder() {
        var p=plan();var fs=p.withArray("fields");var first=fs.remove(0);fs.add(first);
        assertEquals(compile(context(),plan()),compile(context(),p));
    }
    @Test void unsupportedComplexRequirementsAndNullableInputsAskInsteadOfGuessing() {
        var c=context();c.withObject("requirements").put("businessLogic","按 phone 查询，按创建时间倒序只取最新一条");
        assertEquals("needs_clarification",compile(c,plan()).path("status").asString());
        c=context();c.withObject("examples").put("requestJson","{\"phone\":null}");
        assertEquals("needs_clarification",compile(c,plan()).path("status").asString());
    }
    @Test void structuredRequirementsCannotBeSilentlyDropped() {
        for(String section:java.util.List.of("inputs","outputs")){
            var c=context();c.withObject("requirements").withArray(section).add(section.equals("inputs")?"phone 可选，不传时返回全部员工":"按 staff_id 倒序返回");
            assertEquals("needs_clarification",compile(c,plan()).path("status").asString());
        }
    }
    @Test void responseSampleTypeConflictMustBeClarifiedInsteadOfChangingContract() {
        var c=context();c.withObject("examples").put("responseJson","{\"data\":{\"info\":[{\"staffName\":\"示例\",\"staffCode\":\"DEMO\",\"staffId\":\"42\"}]}}");
        assertEquals("needs_clarification",compile(c,plan()).path("status").asString());
    }
    @Test void incompleteBusinessIntentCanBeClarified() {
        var p=plan();p.put("status","needs_clarification");p.putArray("questions").addObject().put("id","phone_rule").put("text","手机号需要精确匹配还是模糊匹配？");p.putArray("fields");p.putArray("filters");
        var result=compile(context(),p);assertEquals("needs_clarification",result.path("status").asString());assertTrue(result.path("proposal").isNull());
        assertTrue(new SqlProposalValidator().validate(context(),result).isEmpty());
    }
    @Test void stringToBuiltinNumericColumnCastIsProgramOwnedAndTypePreserved() {
        var c=context();c.withObject("examples").put("requestJson","{\"staff_id\":\"9007199254740993\"}");var p=plan();p.putArray("filters").addObject().put("column","staff_id").put("requestPath","staff_id");
        var out=compile(c,p);assertTrue(out.path("proposal").path("sql").asString().contains("CAST(:staff_id AS pg_catalog.int8)"));
        assertEquals("string",out.path("proposal").path("parameters").get(0).path("valueType").asString());
        assertTrue(new SqlProposalValidator().validate(c,out).isEmpty());
    }
    static ObjectNode withUnsupportedColumn() {
        var c=context();
        ((ObjectNode)c.path("tables").get(0)).withArray("columns").addObject().put("name","updated_at").put("type","timestamp with time zone")
            .put("nullable",true).put("primaryKey",false).put("unique",false);
        c.withObject("examples").put("responseJson","{\"code\":200,\"success\":true,\"data\":{\"resultCode\":\"0\",\"resultMessage\":\"处理成功\",\"info\":[{\"staffName\":\"示例\",\"staffCode\":\"DEMO\",\"staffId\":42,\"updatedAt\":\"2026-10-22 10:00:00+08\"}]},\"msg\":\"操作成功\"}");
        return c;
    }
    @Test void unsupportedColumnTypesAreReturnedAsTextInsteadOfFailingTheQuery() {
        var c=withUnsupportedColumn();var p=plan();p.withArray("fields").addObject().put("column","updated_at").put("outputField","updatedAt");
        var result=compile(c,p);assertEquals("proposed",result.path("status").asString());
        var proposal=result.path("proposal");
        assertTrue(proposal.path("sql").asString().contains("CAST(\"updated_at\" AS pg_catalog.text) AS \"updatedAt\""),proposal.path("sql").asString());
        assertTrue(proposal.path("sql").asString().contains("\"staff_name\" AS \"staffName\""),"支持的类型不加转换");
        assertEquals("string",proposal.path("responseContract").path("fields").get(3).path("valueType").asString());
        assertEquals(java.util.List.of(),new SqlProposalValidator().validate(c,result),"文本输出要能通过 SQL 静态校验");
    }
    @Test void unsupportedColumnUsedAsFilterNamesTheColumnAndType() {
        var c=withUnsupportedColumn();c.withObject("examples").put("requestJson","{\"updatedAt\":\"2026-10-22\"}");
        var p=plan();p.withArray("fields").addObject().put("column","updated_at").put("outputField","updatedAt");
        p.putArray("filters").addObject().put("column","updated_at").put("requestPath","updatedAt");
        var error=assertThrows(ModelException.class,()->compile(c,p));
        assertEquals("QUERY_PLAN_INVALID",error.code());
        assertEquals("列 updated_at（类型 timestamp with time zone）暂不支持作为查询条件，请换一个字段",error.getMessage());
    }
    @Test void onlyWholeColumnToTextCastIsAllowedInOutput() {
        var c=context();
        assertDoesNotThrow(()->new SqlAstValidator(c).validate("SELECT CAST(\"phone\" AS pg_catalog.text) AS \"p\" FROM \"ids_busi\".\"bfm_staff\" WHERE \"staff_id\" = :id"));
        for(String sql:java.util.List.of(
                "SELECT CAST(\"phone\" AS pg_catalog.int8) AS \"p\" FROM \"ids_busi\".\"bfm_staff\" WHERE \"staff_id\" = :id",
                "SELECT \"phone\" AS \"p\" FROM \"ids_busi\".\"bfm_staff\" WHERE CAST(\"phone\" AS pg_catalog.text) = :id"))
            assertThrows(RuntimeException.class,()->new SqlAstValidator(c).validate(sql),sql);
    }
    @Test void timestampWithPrecisionIsAPreciseDatetimeColumn() {
        assertEquals("datetime",SqlQueryPlan.type("timestamp(6) without time zone").valueType());
        assertEquals("timestamp",SqlQueryPlan.type("timestamp(3)").cast());
        assertEquals("string",SqlQueryPlan.outputType("timestamp(6) with time zone").valueType(),"带时区的仍按文本输出");
    }
}
