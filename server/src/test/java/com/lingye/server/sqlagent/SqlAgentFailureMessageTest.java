package com.lingye.server.sqlagent;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Agent 的具体失败原因只在点名本次所选表的真实列时才转给页面，其余仍用固定话术。 */
class SqlAgentFailureMessageTest {
    final JsonNode tables = new ObjectMapper().readTree("""
        [{"schema":"ids_busi","name":"bfm_staff","columns":[
          {"name":"staff_name","type":"character varying"},{"name":"updated_at","type":"timestamp with time zone"}]}]""");

    @Test void namedColumnReasonPassesThroughOnlyForSelectedColumns() {
        assertEquals("列 updated_at（类型 timestamp with time zone）暂不支持作为查询条件，请换一个字段后重新生成。你的输入已保留。",
                SqlAgentService.planFailure("列 updated_at（类型 timestamp with time zone）暂不支持作为查询条件，请换一个字段", tables));
        String generic = SqlAgentService.planFailure("计划必须完整映射响应行的全部字段，不得遗漏或新增", tables);
        assertTrue(generic.startsWith("生成的查询计划未通过校验"), generic);
        assertEquals(generic, SqlAgentService.planFailure("列 password（类型 text）暂不支持作为查询条件，请换一个字段", tables), "不在所选表里的列不透传");
        assertEquals(generic, SqlAgentService.planFailure("列 updated_at（类型 text）暂不支持作为查询条件，请换一个字段", tables), "类型也必须对得上");
        assertEquals(generic, SqlAgentService.planFailure(null, tables));
    }
}
