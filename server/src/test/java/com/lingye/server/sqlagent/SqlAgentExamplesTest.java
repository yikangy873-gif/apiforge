package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static com.lingye.server.sqlagent.AgentJson.JSON;
import static com.lingye.server.sqlagent.AgentJson.object;
import static org.junit.jupiter.api.Assertions.*;

class SqlAgentExamplesTest {
    @Test void acceptsEmptyExamplesAndReturnsAnIndependentObject() {
        ObjectNode input = object();
        ObjectNode validated = SqlAgentExamples.validate(input);
        assertEquals(input, validated);
        assertNotSame(input, validated);
        validated.put("requestJson", "{}");
        assertTrue(input.isEmpty());
    }

    @Test void preservesRawTextAndExactLargeNumbersWithoutRewriting() {
        String request = "  {\n\"data\": {\"id\": 922337203685477580812345, \"price\": 0.123456789012345678901234567890, \"active\": true, \"note\": null}} \n";
        String response = "[ {\"结果\":922337203685477580812345,\"a label\":\"ok\"}, {\"a label\":\"done\",\"结果\":0.123456789012345678901234567890} ]";
        ObjectNode input = object().put("requestJson", request).put("responseJson", response);
        ObjectNode validated = SqlAgentExamples.validate(input);
        assertEquals(request, validated.path("requestJson").asString());
        assertEquals(response, validated.path("responseJson").asString());
        assertNotSame(input, validated);
    }

    @Test void rejectsInvalidExamplesContainerAndUnknownFields() {
        assertBad(null);
        for (String json : List.of("null", "[]", "\"{}\"", "42", "{\"unknown\":\"{}\"}"))
            assertBad(JSON.readTree(json));
    }

    @Test void rejectsPresentNullNonStringAndBlankExamples() {
        for (String field : List.of("requestJson", "responseJson")) {
            for (JsonNode value : List.of(JSON.nullNode(), JSON.createObjectNode(), JSON.createArrayNode(), JSON.valueToTree(1), JSON.valueToTree(true))) {
                ObjectNode input = object(); input.set(field, value); assertBad(input);
            }
            for (String value : List.of("", " ", "\n\t", "\u2003")) assertBad(object().put(field, value));
        }
    }

    @Test void rejectsMalformedDuplicateAndTrailingJsonForEitherExample() {
        for (String field : List.of("requestJson", "responseJson"))
            for (String raw : List.of("{", "{\"id\":1,}", "{\"id\":1,\"id\":2}", "{\"id\":1} {}", "{\"id\":1} true", "/* example */ {}", "{\"id\":NaN}"))
                assertBad(object().put(field, raw));
        assertBad(object().put("requestJson", "{\"data\":{\"id\":1,\"id\":2}}"));
        assertBad(object().put("responseJson", "[{\"id\":1,\"id\":2}]"));
    }

    @Test void appliesSixteenKiBUtf8LimitToEachRawStringIndependently() {
        String prefix = "{\"note\":\"" + "中".repeat(5000) + "\"}";
        String atLimit = prefix + " ".repeat(16384 - prefix.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(16384, atLimit.getBytes(StandardCharsets.UTF_8).length);
        ObjectNode input = object().put("requestJson", atLimit).put("responseJson", atLimit);
        assertEquals(input, SqlAgentExamples.validate(input));
        for (String field : List.of("requestJson", "responseJson")) assertBad(object().put(field, atLimit + " "));
    }

    @Test void allowsRequestObjectsWithNestedObjectsAndScalarLeaves() {
        for (String raw : List.of("{}", "{\"data\":{}}", "{\"data\":{\"id\":1,\"name\":\"x\",\"active\":false,\"price\":1.5,\"note\":null}}")) {
            ObjectNode input = object().put("requestJson", raw);
            assertEquals(input, SqlAgentExamples.validate(input));
        }
    }

    @Test void rejectsRequestArraysAndNonObjectRoot() {
        for (String raw : List.of("[]", "[{}]", "null", "1", "true", "\"text\"", "{\"ids\":[]}", "{\"data\":{\"ids\":[1]}}"))
            assertBad(object().put("requestJson", raw));
    }

    @Test void limitsRequestNestingToSixteenObjectContainers() {
        assertEquals(nested(16), SqlAgentExamples.validate(object().put("requestJson", nested(16))).path("requestJson").asString());
        assertBad(object().put("requestJson", nested(17)));
    }

    @Test void rejectsUnsafeOrMalformedRequestPathSegments() {
        for (String key : List.of("", " ", "__proto__", "prototype", "constructor", "a.b", "a[0]", "a/b", "a-b", "a b", "1id", "编号", "a\n", "a".repeat(64))) {
            ObjectNode nested = object(); nested.put(key, 1);
            ObjectNode request = object(); request.set("data", nested);
            assertBad(object().put("requestJson", request.toString()));
        }
        String key = "a".repeat(63);
        assertDoesNotThrow(() -> SqlAgentExamples.validate(object().put("requestJson", object().put(key, 1).toString())));
    }

    @Test void rejectsRequestPathsBeyondCurrentMappingLimit() {
        ObjectNode request = object(), cursor = request;
        String key = "a".repeat(63);
        for (int i = 0; i < 8; i++) cursor = cursor.putObject(key);
        cursor.put("id", 1);
        assertBad(object().put("requestJson", request.toString()));
    }

    @Test void acceptsFlatResponseObjectsAndHomogeneousNonemptyObjectArrays() {
        for (String raw : List.of("{}", "{\"id\":1,\"active\":true,\"note\":null,\"name\":\"A\"}", "[{},{}]", "[{\"id\":1,\"note\":null},{\"note\":null,\"id\":1.5}]")) {
            ObjectNode input = object().put("responseJson", raw);
            assertEquals(input, SqlAgentExamples.validate(input));
        }
    }

    @Test void rejectsEmptyRootArraysAndNonObjectRows() {
        for (String raw : List.of("[]", "null", "1", "false", "\"text\"", "[1]", "[null]", "[[]]", "[{},1]"))
            assertBad(object().put("responseJson", raw));
    }

    @Test void acceptsNestedResponseAndRetainsLargeIntegerText() {
        for(String raw:List.of("{\"data\":{}}", "{\"data\":[]}", "{\"data\":{\"orders\":[{\"id\":371000000000010042196257,\"taches\":[{\"name\":\"受理\"}]}]}}"))
            assertEquals(raw,SqlAgentExamples.validate(object().put("responseJson",raw)).path("responseJson").asString());
    }

    @Test void rejectsResponseRowsWithDifferentFieldSetsOrScalarKinds() {
        for (String raw : List.of("[{\"id\":1},{\"other\":1}]", "[{\"id\":1},{}]", "[{}, {\"id\":1}]", "[{\"id\":1},{\"id\":\"1\"}]", "[{\"id\":1},{\"id\":true}]", "[{\"id\":1},{\"id\":null}]", "[{\"id\":null},{\"id\":\"1\"}]"))
            assertBad(object().put("responseJson", raw));
    }

    @Test void acceptsUnicodeAndSpacedResponseKeysButRejectsUnsafeKeys() {
        assertDoesNotThrow(() -> SqlAgentExamples.validate(object().put("responseJson", object().put("订单总额", 1).put("order count", 2).put("a".repeat(128), 3).toString())));
        for (String key : List.of("", " ", "__proto__", "prototype", "constructor", "data.id", "x\n", "x\u007f", "a".repeat(129)))
            assertBad(object().put("responseJson", object().put(key, 1).toString()));
    }

    private static String nested(int containers) {
        return "{\"data\":".repeat(containers - 1) + "{\"id\":1}" + "}".repeat(containers - 1);
    }

    private static void assertBad(JsonNode examples) {
        RuleException error = assertThrows(RuleException.class, () -> SqlAgentExamples.validate(examples));
        assertEquals(400, error.status);
    }
}
