package com.lingye.server.sql;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Both preview and formal responses use the last actual result set, including empty RETURNING. */
public final class ResultSelector {
    private ResultSelector() {}

    public record Result(Integer statementIndex, List<SqlSession.ColumnMetadata> columns,
                         List<Map<String, Object>> rows) {
        public List<String> names() { return columns.stream().map(SqlSession.ColumnMetadata::name).toList(); }

        public Map<String, Object> preview() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("statementIndex", statementIndex);
            result.put("columns", columns);
            result.put("rows", rows.subList(0, Math.min(100, rows.size())));
            result.put("rowCount", rows.size());
            result.put("previewTruncated", rows.size() > 100);
            return result;
        }
    }

    public static Result empty() { return new Result(null, List.of(), List.of()); }

    public static Result select(ExecutionReport report) {
        if (!report.ok()) return empty();
        ExecutionReport.Step chosen = null;
        for (ExecutionReport.Step step : report.steps()) {
            if (step.ok() && step.hasResultSet()) chosen = step;
        }
        if (chosen == null) return empty();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (List<Object> values : chosen.rows()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < chosen.columns().size(); i++) {
                row.put(chosen.columns().get(i), i < values.size() ? values.get(i) : null);
            }
            rows.add(row);
        }
        return new Result(chosen.index(), chosen.metadata(), rows);
    }
}
