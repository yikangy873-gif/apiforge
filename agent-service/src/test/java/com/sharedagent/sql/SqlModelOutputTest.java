package com.sharedagent.sql;

import com.sharedagent.model.ModelException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;
import static com.sharedagent.sql.SqlProposalValidatorTest.*;

class SqlModelOutputTest {
    @Test void encodesNativeDescriptorWithoutChangingScriptOrPublicContract() {
        var raw=proposal("SELECT id FROM public.orders", "id");
        String script="def label = '示例';\nreturn [data:rows.collect { [id:it.id, label:label] }]";
        raw.withObject("proposal").withObject("responseContract").putObject("envelope")
            .put("version","groovy-response.v1").put("script",script);
        var result=SqlModelOutput.decode(raw);
        assertEquals(script,JSON.readTree(result.path("proposal").path("responseContract").path("envelope").path("json").asString()).path("script").asString());
        assertTrue(raw.path("proposal").path("responseContract").path("envelope").has("script"));
        var ctx=(ObjectNode)context();ctx.put("supportsGroovyResponse",true);
        assertTrue(new SqlProposalValidator().validate(ctx,result).isEmpty());
    }
    @Test void rejectsUnknownDescriptorFieldsInsteadOfDiscardingThem() {
        var raw=proposal("SELECT id FROM public.orders", "id");
        raw.withObject("proposal").withObject("responseContract").putObject("envelope")
            .put("version","groovy-response.v1").put("script","return rows").put("private","secret");
        var error=assertThrows(ModelException.class,()->SqlModelOutput.decode(raw));
        assertFalse(error.toString().contains("secret"));
        assertNull(error.getCause());
    }
    @Test void modelSchemaUsesNativeScriptAndPlainQueriesStillPass() {
        var envelope=SqlModelOutput.schema().path("properties").path("proposal").path("anyOf").get(0)
            .path("properties").path("responseContract").path("properties").path("envelope").path("anyOf").get(0);
        assertTrue(envelope.path("properties").has("script"));
        assertFalse(envelope.path("properties").has("json"));
        var raw=proposal("SELECT id FROM public.orders", "id");
        assertEquals(raw,SqlModelOutput.decode(raw));
    }
}
