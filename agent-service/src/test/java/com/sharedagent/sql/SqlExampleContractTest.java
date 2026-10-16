package com.sharedagent.sql;

import static org.junit.jupiter.api.Assertions.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class SqlExampleContractTest {
    final SqlProposalValidator validator = new SqlProposalValidator();
    ObjectNode context(String field, String json) {
        var context = (ObjectNode) SqlProposalValidatorTest.context();
        context.putObject("examples").put(field, json);
        return context;
    }
    @Test void derivedRequestContractUsesLatestScalarTypesWithoutValues() {
        var c=context("requestJson","{\"data\":{\"id\":17,\"code\":\"private-example\",\"rate\":0.25,\"active\":false,\"optional\":null}}");
        String guidance=SqlExampleContract.requestTypeGuidance(c);
        assertTrue(guidance.contains("\"requestPath\":\"data.id\",\"valueType\":\"integer\""));
        assertTrue(guidance.contains("\"requestPath\":\"data.code\",\"valueType\":\"string\""));
        assertTrue(guidance.contains("\"requestPath\":\"data.rate\",\"valueType\":\"number\""));
        assertTrue(guidance.contains("\"requestPath\":\"data.active\",\"valueType\":\"boolean\""));
        assertTrue(guidance.contains("\"requestPath\":\"data.optional\",\"jsonType\":\"null\",\"requiresNullable\":true"));
        assertFalse(guidance.contains("private-example"));
        c.withObject("examples").put("requestJson","{\"data\":{\"id\":\"17\"}}");
        assertTrue(SqlExampleContract.requestTypeGuidance(c).contains("\"requestPath\":\"data.id\",\"valueType\":\"string\""));
        assertEquals("",SqlExampleContract.requestTypeGuidance(SqlProposalValidatorTest.context()));
    }
    @Test void rejectsInvalidRequestExamplesBeforeScheduling() {
        for (String json : List.of("", "[]", "null", "{} {}", "{\"id\":1,\"id\":2}",
                "{\"items\":[1]}", "{\"data\":{\"constructor\":1}}", "{\"data.id\":1}")) {
            var c = context("requestJson", json);
            assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c), json);
        }
    }
    @Test void rejectsUnsupportedResponseStructuresBeforeScheduling() {
        for (String json : List.of("[]", "[1]", "[{} ,1]", "[{\"id\":1},{\"name\":\"x\"}]",
                "[{\"id\":1},{\"id\":\"1\"}]",
                "{\"__proto__\":1}", "{} {}", "{\"id\":1,\"id\":2}")) {
            var c = context("responseJson", json);
            assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c), json);
        }
    }
    @Test void acceptsNestedResponseExamples() {
        for(String raw: List.of("{\"data\":{\"id\":1}}", "{\"data\":[1]}", "{\"data\":{\"orders\":[{\"taches\":[]}]}}"))
            assertDoesNotThrow(() -> validator.validateContext(context("responseJson",raw)));
    }
    @Test void boundsUtf8BytesAndNestingDepth() {
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(context("requestJson", "{\"id\":\"" + "中".repeat(5500) + "\"}")));
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(context("requestJson", "{\"a\":".repeat(17) + "1" + "}".repeat(17))));
        assertDoesNotThrow(() -> validator.validateContext(context("requestJson", "{\"a\":".repeat(16) + "1" + "}".repeat(16))));
    }
    @Test void rejectsUnknownFieldsAndNestedHistory() {
        for (String value : List.of("null", "{\"extra\":1}", "{\"requestJson\":null}")) {
            var c = (ObjectNode) SqlProposalValidatorTest.context();
            c.set("examples", SqlProposalValidator.JSON.readTree(value));
            assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c));
        }
        var prior = SqlProposalValidatorTest.proposal("SELECT id FROM public.orders", "id");
        prior.remove(List.of("status", "questions"));
        var c = (ObjectNode) SqlProposalValidatorTest.context(); c.set("previousProposal", prior);
        assertDoesNotThrow(() -> validator.validateContext(c));
        prior.set("previousProposal", prior.deepCopy());
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c));
        prior.remove("previousProposal"); prior.withObject("proposal").put("execute", true);
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(c));
    }
    @Test void depthCountsEmptyObjectContainers() {
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(context("requestJson", "{\"a\":".repeat(16) + "{}" + "}".repeat(16))));
        assertDoesNotThrow(() -> validator.validateContext(context("requestJson", "{\"a\":".repeat(15) + "{}" + "}".repeat(15))));
    }
    @Test void rejectsDeleteControlInResponseNames() {
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(context("responseJson", "{\"bad" + (char)127 + "\":1}")));
    }
    @Test void byteBoundaryIsInclusiveAndStringTypesAreNotGuessed() {
        assertDoesNotThrow(() -> validator.validateContext(context("requestJson", "{\"x\":\"" + "a".repeat(16_376) + "\"}")));
        assertThrows(IllegalArgumentException.class, () -> validator.validateContext(context("requestJson", "{\"x\":\"" + "a".repeat(16_377) + "\"}")));
        for(String raw:List.of("{\"x\":\"true\"}","{\"x\":\"123\"}","{\"x\":\"nil\"}"))
            assertTrue(SqlExampleContract.parse(context("requestJson",raw)).request().path("x").isString());
    }
    @Test void keepsLargeIntegersDecimalsAndNilStringExact() {
        String raw = "{\"data\":{\"id\":90071992547409931234567890,\"amount\":0.12345678901234567890123456789,\"name\":\"nil\"}}";
        var c = context("requestJson", raw);
        var parsed = SqlExampleContract.parse(c).request().path("data");
        assertEquals(new BigInteger("90071992547409931234567890"), parsed.path("id").bigIntegerValue());
        assertEquals(0, new BigDecimal("0.12345678901234567890123456789").compareTo(parsed.path("amount").decimalValue()));
        assertTrue(parsed.path("name").isString()); assertEquals("nil", parsed.path("name").asString());
        assertEquals(raw, c.path("examples").path("requestJson").asString());
    }
    @Test void acceptsNestedScalarsAndHomogeneousResponseObjects() {
        assertDoesNotThrow(() -> validator.validateContext(context("requestJson", "{\"data\":{\"id\":9007199254740993,\"nil\":\"nil\",\"flag\":true,\"nullable\":null}}")));
        assertDoesNotThrow(() -> validator.validateContext(context("responseJson", "[{\"id\":1,\"name\":\"nil\"},{\"name\":\"other\",\"id\":2}]")));
    }
}
