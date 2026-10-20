package com.lingye.server.sql;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Static feedback only: no datasource, catalog, execution, or publication proof. */
public final class SqlAnalysis {
    private SqlAnalysis() {}
    public record Range(int startLine, int startColumn, int endLine, int endColumn) {}
    public record Diagnostic(String code, String severity, String message, Integer statementIndex, Range range, String field) {
        public Diagnostic(String code, String severity, String message, Integer statementIndex, Range range) {
            this(code,severity,message,statementIndex,range,null);
        }
    }
    public record Statement(int index, String kind, List<String> predictedColumns) {}
    public record Analysis(List<String> parameters, List<Statement> statements, List<Diagnostic> diagnostics, String status) {}

    public static Analysis analyze(String sql, String method) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        List<Statement> statements = new ArrayList<>();
        LinkedHashSet<String> parameters = new LinkedHashSet<>();
        List<String> parts;
        try {
            // Binding shares the exact lexer used at execution, including quotes, comments and casts.
            for (SqlText.Tok token : SqlText.lex(sql)) {
                if (token.kind() == SqlText.Kind.PARAM) parameters.add(token.text().substring(1));
            }
            parts = SqlText.split(sql);
        } catch (RuleException e) {
            diagnostics.add(new Diagnostic("SQL_LEXICAL", "error", e.getMessage(), null, null));
            return new Analysis(List.copyOf(parameters), statements, diagnostics, "invalid");
        }
        if (!Set.of("GET", "POST", "PUT", "DELETE").contains(method == null ? "" : method.toUpperCase(java.util.Locale.ROOT))) {
            diagnostics.add(new Diagnostic("METHOD_UNSUPPORTED", "error", "方法只能是 GET、POST、PUT 或 DELETE", null, null));
        }
        int cursor = 0;
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i);
            int start = sql.indexOf(part, cursor);
            if (start < 0) start = cursor;
            cursor = start + part.length();
            Range range = range(sql, start, cursor);
            int index = i + 1;
            try {
                ScriptPolicy.Stmt stmt = ScriptPolicy.prepare(part, "POST", null).statements().get(0);
                statements.add(new Statement(index, stmt.write() ? "write" : "read", ScriptPolicy.predictedColumns(part)));
                if (stmt.write() && "GET".equalsIgnoreCase(method)) {
                    diagnostics.add(new Diagnostic("GET_WRITE_FORBIDDEN", "error", "配置为 GET 的接口只能执行只读逻辑，写入语句已被拒绝", index, range));
                }
                if (stmt.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE) {
                    diagnostics.add(new Diagnostic("AFFECTED_ROWS_UNRELIABLE", "error", "写入 CTE 等结构无法可靠统计影响行数，已在执行前拒绝", index, range));
                }
            } catch (RuleException e) {
                boolean unverified = e.getMessage().contains("无法按一条 PostgreSQL 语句解析") || e.getMessage().contains("结构不受支持");
                statements.add(new Statement(index, "unsupported", null));
                diagnostics.add(new Diagnostic(unverified ? "SQL_UNVERIFIED" : "SQL_POLICY", unverified ? "warning" : "error",
                        unverified ? "当前静态解析器无法确认此语法，请检查 PostgreSQL 语法；未执行 SQL。" : e.getMessage(), index, range));
            }
        }
        String status = diagnostics.stream().anyMatch(item -> "error".equals(item.severity())) ? "invalid"
                : diagnostics.isEmpty() ? "valid" : "unverified";
        return new Analysis(List.copyOf(parameters), List.copyOf(statements), List.copyOf(diagnostics), status);
    }

    private static Range range(String text, int start, int end) {
        int line = 1, column = 1, startLine = 1, startColumn = 1;
        for (int i = 0; i <= end; i++) {
            if (i == start) { startLine = line; startColumn = column; }
            if (i == end) return new Range(startLine, startColumn, line, column);
            if (text.charAt(i) == '\n') { line++; column = 1; } else column++;
        }
        return null;
    }
}
