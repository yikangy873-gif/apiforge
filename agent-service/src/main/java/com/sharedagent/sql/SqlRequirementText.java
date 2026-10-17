package com.sharedagent.sql;

import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Removes recency only from explicit requirement/example references before scope checks. */
final class SqlRequirementText {
    private static final Pattern REQUIREMENT_REFERENCE = Pattern.compile("((?:根据|依据|按照|按|基于)\\s*)最新(?:的)?(?=要求|需求)");
    private static final Pattern EXAMPLE_REFERENCE = Pattern.compile("最新(?:的)?(?=(?:出入参|入出参|入参|出参|输入输出|请求|响应|返回)(?:\\s*JSON\\s*)?(?:要求|需求|示例))", Pattern.CASE_INSENSITIVE);

    private SqlRequirementText() {}

    static String querySemantics(JsonNode context) {
        String text = context.path("requirements").toString() + context.path("relations");
        // Keep the rest of each phrase, so real latest-record, sorting and paging terms still apply.
        text = REQUIREMENT_REFERENCE.matcher(text).replaceAll("$1");
        return EXAMPLE_REFERENCE.matcher(text).replaceAll("");
    }
}
