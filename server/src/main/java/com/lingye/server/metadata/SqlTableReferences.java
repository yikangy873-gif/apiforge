package com.lingye.server.metadata;

import com.lingye.server.sql.SqlText;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.WindowDefinition;
import net.sf.jsqlparser.expression.WindowElement;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.ReturningClause;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.StatementVisitor;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectVisitor;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.util.TablesNamesFinder;

/** Static SQL references only; never connects to or executes against a datasource. */
public final class SqlTableReferences {
    private static final int MAX_SQL_LENGTH = 200_000;
    private static final long PARSE_TIMEOUT_MS = 1_000;
    // Separate, bounded workers: complex editor input cannot consume invocation database connections.
    private static final ThreadPoolExecutor PARSERS = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "sql-table-parser");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    private SqlTableReferences() {}
    public record Analysis(List<TableReference> tables, String status, String message) {}
    public record TableReference(String schema, String name, List<String> aliases, List<String> roles) {}

    public static Analysis analyze(String sql) {
        if (sql == null || sql.isEmpty()) return new Analysis(List.of(), "valid", "");
        if (sql.length() > MAX_SQL_LENGTH) {
            return new Analysis(List.of(), "invalid", "SQL 超过 200000 字符，请缩短后重试；未执行 SQL。");
        }
        try {
            StringBuilder normalized = new StringBuilder(sql.length());
            // Use the execution lexer to keep comments, literals, named parameters and PostgreSQL casts distinct.
            for (SqlText.Tok token : SqlText.lex(sql)) {
                normalized.append(token.comment() ? " " : token.kind() == SqlText.Kind.PARAM ? "?" : token.text());
            }
            if (normalized.toString().isBlank()) return new Analysis(List.of(), "valid", "");
            var statements = CCJSqlParserUtil.parseStatements(normalized.toString(), PARSERS,
                    parser -> parser.withTimeOut(PARSE_TIMEOUT_MS).withComplexParsing(true));
            Walker walker = new Walker();
            for (Statement statement : statements) walker.statement(statement);
            return new Analysis(walker.references.values().stream().map(Reference::freeze).toList(), "valid", "");
        } catch (RejectedExecutionException e) {
            return new Analysis(List.of(), "unverified", "SQL 识别繁忙，请稍后重试；未执行 SQL。");
        } catch (JSQLParserException | RuntimeException | StackOverflowError e) {
            // Do not echo SQL/literals in an error. The editor keeps the last successful result for partial input.
            return new Analysis(List.of(), "unverified", "SQL 尚未完整或当前语法暂不支持识别，请完成编辑后重试；未执行 SQL。");
        }
    }

    private record Key(String schema, String name) {}
    private static final class Reference {
        private final Key key;
        private final Set<String> aliases = new LinkedHashSet<>();
        private final Set<String> roles = new LinkedHashSet<>();
        private Reference(Key key) { this.key = key; }
        private TableReference freeze() {
            return new TableReference(key.schema(), key.name(), List.copyOf(aliases), List.copyOf(roles));
        }
    }

    /**
     * Reuse JSqlParser's expression traversal, but keep CTE names in lexical scopes instead of its
     * global otherItemNames collection. A nested CTE or derived-table alias must not hide a real table.
     */
    private static final class Walker extends TablesNamesFinder<Void> {
        private final LinkedHashMap<Key, Reference> references = new LinkedHashMap<>();
        private final Deque<Set<String>> scopes = new ArrayDeque<>();
        private final Set<Table> writeTargets = Collections.newSetFromMap(new IdentityHashMap<>());

        private Walker() { init(false); }

        private void statement(Statement statement) {
            if (!(statement instanceof Select || statement instanceof Insert
                    || statement instanceof Update || statement instanceof Delete)) {
                throw new UnsupportedOperationException("Unsupported SQL statement");
            }
            statement.accept((StatementVisitor<Void>) this, null);
        }

        private void add(Table table, String role) {
            if (table == null || table.getName() == null) return;
            Key key = tableKey(table);
            String schema = key.schema();
            String name = key.name();
            if ("read".equals(role) && schema.isEmpty()
                    && scopes.stream().anyMatch(scope -> scope.contains(name))) return;
            Reference reference = references.computeIfAbsent(key, Reference::new);
            if (table.getAlias() != null) reference.aliases.add(identifier(table.getAlias().getName()));
            reference.roles.add(role);
        }

        private void writeTarget(Table table) {
            if (table == null) return;
            writeTargets.add(table);
            add(table, "write");
        }

        private void scope(List<? extends WithItem<?>> items, Runnable body) {
            if (scopes.size() >= 128) throw new UnsupportedOperationException("SQL nesting limit");
            Set<String> names = new LinkedHashSet<>();
            // WITH RECURSIVE makes every CTE name visible to every body, including forward references.
            if (items != null && items.stream().anyMatch(WithItem::isRecursive)) {
                for (WithItem<?> item : items) names.add(identifier(item.getAliasName()));
            }
            scopes.push(names);
            try { body.run(); } finally { scopes.pop(); }
        }

        private <S> void withItems(List<? extends WithItem<?>> items, S context) {
            if (items != null) for (WithItem<?> item : items) visit(item, context);
        }

        private <S> void expression(Expression expression, S context) {
            if (expression != null) expression.accept(this, context);
        }

        private <S> void orderBy(List<OrderByElement> items, S context) {
            if (items != null) for (OrderByElement item : items) expression(item.getExpression(), context);
        }

        private <S> void returning(ReturningClause items, S context) {
            if (items != null) for (var item : items) expression(item.getExpression(), context);
        }

        private <S> void window(WindowDefinition window, S context) {
            if (window == null) return;
            expression(window.getPartitionExpressionList(), context);
            orderBy(window.getOrderByElements(), context);
            windowElement(window.getWindowElement(), context);
        }

        private <S> void windowElement(WindowElement window, S context) {
            if (window == null) return;
            if (window.getOffset() != null) expression(window.getOffset().getExpression(), context);
            if (window.getRange() != null) {
                if (window.getRange().getStart() != null) expression(window.getRange().getStart().getExpression(), context);
                if (window.getRange().getEnd() != null) expression(window.getRange().getEnd().getExpression(), context);
            }
        }

        @Override public <S> Void visit(AnalyticExpression analytic, S context) {
            expression(analytic.getExpression(), context);
            expression(analytic.getDefaultValue(), context);
            expression(analytic.getOffset(), context);
            expression(analytic.getKeep(), context);
            expression(analytic.getFilterExpression(), context);
            orderBy(analytic.getFuncOrderBy(), context);
            window(analytic.getWindowDefinition(), context);
            return null;
        }

        @Override public <S> Void visit(Table table, S context) {
            if (!writeTargets.contains(table)) add(table, "read");
            return null;
        }

        @Override public <S> Void visit(Select select, S context) {
            // Each concrete SELECT handles its own WITH once. The default statement visitor repeats it.
            return select.accept((SelectVisitor<Void>) this, context);
        }

        @Override public <S> Void visit(WithItem<?> item, S context) {
            if (item.getParenthesedStatement() == null) throw new UnsupportedOperationException("Empty CTE");
            statement(item.getParenthesedStatement());
            // Non-recursive CTE names become visible after their definition, matching PostgreSQL scope.
            scopes.peek().add(identifier(item.getAliasName()));
            return null;
        }

        @Override public <S> Void visit(PlainSelect select, S context) {
            scope(select.getWithItemsList(), () -> {
                super.visit(select, context);
                if (select.getIntoTables() != null) select.getIntoTables().forEach(this::writeTarget);
                if (select.getGroupBy() != null) {
                    expression(select.getGroupBy().getGroupByExpressionList(), context);
                    if (select.getGroupBy().getGroupingSets() != null)
                        select.getGroupBy().getGroupingSets().forEach(set -> expression(set, context));
                }
                if (select.getDistinct() != null && select.getDistinct().getOnSelectItems() != null)
                    select.getDistinct().getOnSelectItems().forEach(item -> expression(item.getExpression(), context));
                expression(select.getQualify(), context);
                if (select.getWindowDefinitions() != null)
                    select.getWindowDefinitions().forEach(window -> window(window, context));
                orderBy(select.getOrderByElements(), context);
            });
            return null;
        }

        @Override public <S> Void visit(ParenthesedSelect select, S context) {
            scope(select.getWithItemsList(), () -> {
                withItems(select.getWithItemsList(), context);
                select.getSelect().accept((SelectVisitor<Void>) this, context);
                orderBy(select.getOrderByElements(), context);
            });
            return null;
        }

        @Override public <S> Void visit(LateralSubSelect select, S context) {
            return visit((ParenthesedSelect) select, context);
        }

        @Override public <S> Void visit(SetOperationList select, S context) {
            scope(select.getWithItemsList(), () -> {
                super.visit(select, context);
                orderBy(select.getOrderByElements(), context);
            });
            return null;
        }

        @Override public <S> Void visit(Values values, S context) {
            scope(values.getWithItemsList(), () -> {
                withItems(values.getWithItemsList(), context);
                super.visit(values, context);
                orderBy(values.getOrderByElements(), context);
            });
            return null;
        }

        @Override public <S> Void visit(Insert insert, S context) {
            scope(insert.getWithItemsList(), () -> {
                writeTarget(insert.getTable());
                super.visit(insert, context);
                if (insert.getConflictAction() != null) {
                    if (insert.getConflictAction().getUpdateSets() != null)
                        insert.getConflictAction().getUpdateSets().forEach(set -> expression(set.getValues(), context));
                    expression(insert.getConflictAction().getWhereExpression(), context);
                }
                returning(insert.getReturningClause(), context);
            });
            return null;
        }

        @Override public <S> Void visit(Update update, S context) {
            scope(update.getWithItemsList(), () -> {
                writeTarget(update.getTable());
                super.visit(update, context);
                returning(update.getReturningClause(), context);
                orderBy(update.getOrderByElements(), context);
            });
            return null;
        }

        @Override public <S> Void visit(Delete delete, S context) {
            scope(delete.getWithItemsList(), () -> {
                withItems(delete.getWithItemsList(), context);
                writeTarget(delete.getTable());
                super.visit(delete, context);
                returning(delete.getReturningClause(), context);
                orderBy(delete.getOrderByElements(), context);
            });
            return null;
        }
    }

    private static Key tableKey(Table table) {
        // Table#getNameParts in JSqlParser 5.3 splits dots inside a quoted identifier. The verified
        // Table AST tokens retain PostgreSQL's exact identifier boundaries; never split token text.
        var node = table.getASTNode();
        if (node != null && node.jjtGetFirstToken() != null) {
            var token = node.jjtGetFirstToken();
            List<String> parts = new ArrayList<>();
            parts.add(identifier(token.image));
            while (token.next != null && ".".equals(token.next.image) && token.next.next != null) {
                token = token.next.next;
                parts.add(identifier(token.image));
            }
            if (parts.size() > 2) throw new UnsupportedOperationException("Database-qualified table");
            return parts.size() == 1 ? new Key("", parts.getFirst()) : new Key(parts.getFirst(), parts.get(1));
        }
        if (table.getDatabaseName() != null && !table.getDatabaseName().isEmpty())
            throw new UnsupportedOperationException("Database-qualified table");
        return new Key(identifier(table.getSchemaName()), identifier(table.getName()));
    }

    private static String identifier(String raw) {
        if (raw == null) return "";
        if (raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\""))
            return raw.substring(1, raw.length() - 1).replace("\"\"", "\"");
        return raw.toLowerCase(Locale.ROOT);
    }
}
