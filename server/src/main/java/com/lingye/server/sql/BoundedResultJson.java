package com.lingye.server.sql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

/** Builds one JSON object graph, charging before allocating each container or value. */
final class BoundedResultJson {
    private static final ObjectMapper JSON = new ObjectMapper();
    private BoundedResultJson() {}
    static Object parse(String raw, ResultBudget budget) {
        return parse(raw, budget, 0);
    }
    static Object parse(String raw, ResultBudget budget, int depth) {
        try (JsonParser parser = JSON.createParser(raw)) {
            parser.nextToken();
            Object value = read(parser, budget, depth);
            if (parser.nextToken() != null) throw new IllegalArgumentException("JSON存在多余内容");
            return value;
        } catch (SqlFault error) { throw error; }
        catch (RuntimeException error) { throw new SqlFault(SqlFault.Kind.STATEMENT, "数据库返回 JSON 无法转换"); }
    }
    private static Object read(JsonParser parser, ResultBudget budget, int depth) {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.START_OBJECT) {
            budget.container(depth);
            var values = new LinkedHashMap<String, Object>();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.PROPERTY_NAME) throw new IllegalArgumentException("JSON对象字段无效");
                String name = parser.currentName(); budget.text(name, depth + 1);
                parser.nextToken(); values.put(name, read(parser, budget, depth + 1));
            }
            return values;
        }
        if (token == JsonToken.START_ARRAY) {
            budget.container(depth);
            var values = new ArrayList<Object>();
            while (parser.nextToken() != JsonToken.END_ARRAY) values.add(read(parser, budget, depth + 1));
            return values;
        }
        budget.node(depth);
        if (token == JsonToken.VALUE_STRING) { String value = parser.getString(); budget.text(value, depth); return value; }
        if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) return parser.getNumberValue();
        if (token == JsonToken.VALUE_TRUE) return true;
        if (token == JsonToken.VALUE_FALSE) return false;
        if (token == JsonToken.VALUE_NULL) return null;
        throw new IllegalArgumentException("JSON值无效");
    }
}
