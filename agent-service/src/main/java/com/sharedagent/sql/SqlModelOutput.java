package com.sharedagent.sql;

import com.sharedagent.model.ModelException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import static com.sharedagent.sql.SqlProposalValidator.*;

/** Model-only representation; the public proposal remains sql.generate.v1. */
public final class SqlModelOutput {
    private SqlModelOutput() {}
    public static JsonNode schema() {
        var schema=(ObjectNode)SqlOutputContract.schema();
        var response=(ObjectNode)schema.path("properties").path("proposal").path("anyOf").get(0)
            .path("properties").path("responseContract").path("properties");
        var descriptor=JSON.createObjectNode().put("type","object").put("additionalProperties",false);
        descriptor.putArray("required").add("version").add("script");
        var fields=descriptor.putObject("properties");
        fields.putObject("version").put("type","string").putArray("enum").add("groovy-response.v1");
        fields.putObject("script").put("type","string").put("maxLength",16384);
        response.putObject("envelope").putArray("anyOf").add(descriptor).addObject().put("type","null");
        return schema;
    }
    public static JsonNode decode(JsonNode raw) {
        try { SqlOutputContract.check(raw,schema()); }
        catch (ValidationFailure failure) {
            throw new ModelException("MODEL_OUTPUT_INVALID","MODEL_SCHEMA: output must follow the provided JSON Schema, including native envelope version/script fields.");
        }
        var result=raw.deepCopy();
        var envelope=result.path("proposal").path("responseContract").path("envelope");
        if(envelope.isObject()) {
            ((ObjectNode)result.path("proposal").path("responseContract")).putObject("envelope").put("json",envelope.toString());
        }
        return result;
    }
}
