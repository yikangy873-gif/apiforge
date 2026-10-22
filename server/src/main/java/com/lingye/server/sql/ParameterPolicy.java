package com.lingye.server.sql;

import com.lingye.server.contract.Param;
import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.engine.RequestPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Structured parameter casts use fixed type families; legacy scalar PostgreSQL conversions remain supported. */
public final class ParameterPolicy {
    private ParameterPolicy() {}
    private static final Set<String> EXPRESSION_PREFIXES = Set.of(
            "select", "all", "distinct", "returning", "where", "having", "on", "and", "or", "not",
            "when", "then", "else", "by", "as", "in", "values", "limit", "offset", "case", "set");
    private static final Map<String, Set<String>> CASTS = Map.of(
            "integer", Set.of("bigint", "int8", "int", "integer", "int4", "smallint", "int2", "numeric", "decimal"),
            "number", Set.of("numeric", "decimal", "float8", "double precision", "real", "float4"),
            "string", Set.of("text", "varchar", "character varying", "char", "character"),
            "boolean", Set.of("boolean", "bool"), "json", Set.of("json"), "jsonb", Set.of("jsonb"));

    public static void validate(String sql, String method, List<Param> params) {
        for (var param : params) {
            if ("GET".equalsIgnoreCase(method) && structured(param.type()))
                throw RuleException.bad("数组和 JSON 参数首批仅支持 POST：" + param.name(), param.name());
            if ("GET".equalsIgnoreCase(method)) RequestPath.rejectGet(param.name(), param.requestPath());
        }
        List<Token> tokens = tokens(sql);
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (!token.parameter()) continue;
            Param param = params.stream().filter(item -> item.name().equals(token.text())).findFirst().orElse(null);
            if (param == null) throw RuleException.bad("SQL 参数 :" + token.text() + " 未配置", token.text());
            if (!structured(param.type())) continue;
            // Only redundant parentheses around this value are removed. Expression casts remain normal SQL.
            int start = i, end = i;
            while (is(tokens, start - 1, "(") && is(tokens, end + 1, ")") && !functionBefore(tokens, start - 1)) { start--; end++; }
            if (is(tokens, end + 1, "::")) checkType(tokens, end + 2, param);
            if (is(tokens, start - 1, "(") && keyword(tokens, start - 2, "cast") && keyword(tokens, end + 1, "as"))
                checkType(tokens, end + 2, param);
        }
    }

    private static void checkType(List<Token> tokens, int offset, Param param) {
        int at = offset;
        if (at >= tokens.size() || !tokens.get(at).identifier()) throw mismatch(param, "未知类型");
        String base = tokens.get(at++).text();
        if (is(tokens, at, ".")) {
            if (!base.equals("pg_catalog") || at + 1 >= tokens.size() || !tokens.get(at + 1).identifier())
                throw mismatch(param, base + ".…");
            base = tokens.get(at + 1).text();
            at += 2;
            if (is(tokens, at, ".")) throw mismatch(param, "不受支持的限定类型");
        }
        if (base.equals("double") && keyword(tokens, at, "precision")) { base = "double precision"; at++; }
        if (base.equals("character") && keyword(tokens, at, "varying")) { base = "character varying"; at++; }
        // PostgreSQL numeric/character modifiers are static integers, never request-provided SQL fragments.
        if (is(tokens, at, "(")) {
            at++;
            boolean expectNumber = true;
            while (at < tokens.size() && !is(tokens, at, ")")) {
                String part = tokens.get(at++).text();
                if (expectNumber ? !part.matches("[0-9]+") : !part.equals(",")) throw mismatch(param, "不受支持的类型修饰");
                expectNumber = !expectNumber;
            }
            if (at >= tokens.size() || expectNumber) throw mismatch(param, "不受支持的类型修饰");
            at++;
        }
        boolean array = is(tokens, at, "[") && is(tokens, at + 1, "]");
        if (array && is(tokens, at + 2, "[")) throw mismatch(param, "多维数组");
        String family = "array".equals(param.type()) ? param.itemType() : param.type();
        if (array != "array".equals(param.type()) || !CASTS.getOrDefault(family, Set.of()).contains(base))
            throw mismatch(param, base + (array ? "[]" : ""));
    }

    private static RuleException mismatch(Param param, String cast) {
        return RuleException.bad("参数 " + param.name() + " 的声明类型与 SQL 转换 " + cast + " 不匹配或不受支持", param.name());
    }

    private record Token(String text, boolean identifier, boolean quoted, boolean parameter) {}

    private static List<Token> tokens(String sql) {
        List<Token> tokens = new ArrayList<>();
        for (SqlText.Tok token : SqlText.lex(sql)) {
            if (token.comment()) continue;
            String text = token.text();
            if (token.kind() == SqlText.Kind.PARAM) { tokens.add(new Token(text.substring(1), false, false, true)); continue; }
            if (token.kind() == SqlText.Kind.WORD) { tokens.add(new Token(text.toLowerCase(Locale.ROOT), true, false, false)); continue; }
            if (text.startsWith("\"")) { tokens.add(new Token(text.substring(1, text.length() - 1).replace("\"\"", "\""), true, true, false)); continue; }
            if (text.startsWith("'") || text.startsWith("$") || text.startsWith("E'") || text.startsWith("e'")) {
                tokens.add(new Token("<literal>", false, false, false)); continue;
            }
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (Character.isWhitespace(c)) continue;
                String part = String.valueOf(c);
                if (c == ':' && i + 1 < text.length() && text.charAt(i + 1) == ':') { part = "::"; i++; }
                else if (Character.isDigit(c)) {
                    int end = i + 1;
                    while (end < text.length() && Character.isDigit(text.charAt(end))) end++;
                    part = text.substring(i, end); i = end - 1;
                }
                tokens.add(new Token(part, false, false, false));
            }
        }
        return tokens;
    }

    private static boolean is(List<Token> tokens, int at, String value) { return at >= 0 && at < tokens.size() && tokens.get(at).text().equals(value); }
    private static boolean keyword(List<Token> tokens, int at, String value) { return is(tokens, at, value) && tokens.get(at).identifier() && !tokens.get(at).quoted(); }
    private static boolean functionBefore(List<Token> tokens, int opening) {
        if (opening == 0 || !tokens.get(opening - 1).identifier()) return false;
        Token previous = tokens.get(opening - 1);
        return previous.quoted() || is(tokens, opening - 2, ".") || !EXPRESSION_PREFIXES.contains(previous.text());
    }
    public static boolean structured(String type) { return Set.of("array", "json", "jsonb").contains(type); }
}
