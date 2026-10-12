package com.lingye.server.sql;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.ReturningClause;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.delete.ParenthesedDelete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.insert.ParenthesedInsert;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.statement.update.ParenthesedUpdate;
import net.sf.jsqlparser.statement.update.Update;

/** 静态检查。不拼接参数，不改写 WITH 的执行顺序。 */
public final class ScriptPolicy {
    public static final String WITH_NOTE = "单条复合 SQL 中的 WITH 只遵循 PostgreSQL 自身执行语义，不按书写顺序保证先写后查";

    private static final Pattern PASSWORD_LITERAL = Pattern.compile("(?i)(^|[^A-Za-z0-9_])password\\s*(=\\s*)?'[^']*'");
    private static final Pattern URI = Pattern.compile("(?i)postgres(?:ql)?://[^\\s/'\"]+:[^\\s@'\"]+@");
    private static final Pattern CN_SECRET = Pattern.compile("密码\\s*[=:：]\\s*'[^']*'");

    private static final Set<String> ALLOWED = Set.of("SELECT", "INSERT", "UPDATE", "DELETE", "WITH");
    private static final Set<String> TXN = Set.of("BEGIN", "COMMIT", "ROLLBACK", "SAVEPOINT", "RELEASE", "START", "END");
    private static final Set<String> DDL = Set.of("CREATE", "ALTER", "DROP", "GRANT", "REVOKE", "TRUNCATE", "COMMENT", "VACUUM", "ANALYZE", "COPY", "REINDEX", "SECURITY");
    private static final Set<String> SCRIPT = Set.of("DO", "DECLARE", "CALL", "EXECUTE", "PREPARE", "DEALLOCATE", "SET", "RESET", "SHOW", "EXPLAIN", "LOCK", "DISCARD", "DEF", "IMPORT", "CLASS", "VAR", "LET", "CONST", "IF", "WHILE", "FOR", "FUNCTION", "PACKAGE", "PRINTLN");

    private ScriptPolicy() {}

    /** 写入影响行数来源：JDBC 更新计数；顶层 DML RETURNING 可用结果行数（与影响行 1:1）；写入 CTE 等不可靠则拒绝。 */
    public enum AffectedCountMode { NONE, JDBC, RESULT_ROWS, UNRELIABLE }

    public record Stmt(int index, String sql, String boundSql, List<String> names, boolean write, String where, List<String> outputNames, AffectedCountMode affectedCountMode) {
        public Stmt(int index, String sql, String boundSql, List<String> names, boolean write, String where, List<String> outputNames) {
            this(index, sql, boundSql, names, write, where, outputNames, write ? AffectedCountMode.JDBC : AffectedCountMode.NONE);
        }
    }

    public record Prepared(List<Stmt> statements, List<String> parameters, String withNote) {}

    public static Prepared prepare(String script, String method, String datasourcePassword) {
        if (script == null || script.isBlank()) throw RuleException.bad("SQL 脚本不能为空");
        rejectSecrets(script, datasourcePassword);
        List<String> parts = SqlText.split(script);
        List<Stmt> statements = new ArrayList<>();
        LinkedHashSet<String> parameters = new LinkedHashSet<>();
        boolean anyWith = false;
        int index = 1;
        for (String part : parts) {
            String keyword = SqlText.firstKeyword(part);
            if ("WITH".equals(keyword)) anyWith = true;
            gate(keyword);
            Statement ast = parseOne(part, index, datasourcePassword);
            Analysis analysis;
            try {
                analysis = analyze(ast);
            } catch (ClassCastException e) {
                throw RuleException.bad("第 " + index + " 句无法检查：查询结构不受支持");
            }
            if ("GET".equalsIgnoreCase(method) && analysis.write) {
                throw RuleException.bad("配置为 GET 的接口只能执行只读逻辑，写入语句已被拒绝");
            }
            SqlText.Bound bound = SqlText.bind(part);
            parameters.addAll(bound.names());
            statements.add(new Stmt(index, part, bound.sql(), bound.names(), analysis.write, analysis.where, analysis.outputs, analysis.affectedCountMode));
            index++;
        }
        return new Prepared(List.copyOf(statements), List.copyOf(parameters), anyWith ? WITH_NOTE : null);
    }

    public static void rejectSecrets(String script, String datasourcePassword) {
        if (PASSWORD_LITERAL.matcher(script).find() || URI.matcher(script).find() || CN_SECRET.matcher(script).find()) {
            throw RuleException.bad("脚本不得包含数据库账号或密码");
        }
        if (datasourcePassword != null && datasourcePassword.length() >= 4 && script.contains(datasourcePassword)) {
            throw RuleException.bad("脚本不得包含数据库账号或密码");
        }
    }

    private static void gate(String keyword) {
        if (ALLOWED.contains(keyword)) return;
        if (TXN.contains(keyword)) throw RuleException.bad("事务由平台统一管理，脚本不能自行 BEGIN、COMMIT 或 ROLLBACK");
        if (DDL.contains(keyword)) throw RuleException.bad("本期不执行 DDL 或管理命令");
        if (SCRIPT.contains(keyword)) throw RuleException.bad("本期不执行 Groovy 或额外脚本语言");
        throw RuleException.bad("本期只执行 SELECT、INSERT、UPDATE、DELETE 或 WITH");
    }

    private static Statement parseOne(String sql, int index, String secret) {
        try {
            StringBuilder parserSql = new StringBuilder();
            for (SqlText.Tok token : SqlText.lex(sql)) parserSql.append(token.comment() ? " " : token.text());
            var statements = CCJSqlParserUtil.parseStatements(parserSql.toString());
            if (statements == null || statements.size() != 1) {
                throw RuleException.bad("第 " + index + " 句无法按一条 PostgreSQL 语句解析");
            }
            return statements.get(0);
        } catch (RuleException e) {
            throw e;
        } catch (JSQLParserException e) {
            String detail = e.getMessage() == null ? "" : e.getMessage().replace("\n", " ");
            if (secret != null && secret.length() >= 4) detail = detail.replace(secret, "***");
            if (detail.length() > 160) detail = detail.substring(0, 160);
            throw RuleException.bad("第 " + index + " 句无法按一条 PostgreSQL 语句解析" + (detail.isBlank() ? "" : "：" + detail));
        } catch (RuntimeException e) {
            throw RuleException.bad("第 " + index + " 句无法按一条 PostgreSQL 语句解析");
        }
    }

    private record Analysis(boolean write, String where, List<String> outputs, AffectedCountMode affectedCountMode) {}

    private static Analysis analyze(Statement ast) {
        boolean[] write = {false};
        List<String> outputs = new ArrayList<>();
        String where = "—";
        AffectedCountMode mode = AffectedCountMode.NONE;
        if (ast instanceof Select sel) {
            where = topWhere(sel);
            validateSelect(sel, outputs, true, new HashSet<>(), write);
            if (write[0]) mode = AffectedCountMode.UNRELIABLE; // 写入 CTE + 外层 SELECT：结果行数 ≠ 影响行数
        } else if (ast instanceof Insert ins) {
            write[0] = true;
            requireInsertColumns(ins);
            boolean returning = ins.getReturningClause() != null;
            outputs.addAll(checkReturning(ins.getReturningClause()));
            boolean cteWrite = writesWith(ins.getWithItemsList());
            where = "—";
            mode = cteWrite ? AffectedCountMode.UNRELIABLE : returning ? AffectedCountMode.RESULT_ROWS : AffectedCountMode.JDBC;
        } else if (ast instanceof Update up) {
            write[0] = true;
            requireWhere(core(up), "UPDATE");
            boolean returning = up.getReturningClause() != null;
            outputs.addAll(checkReturning(up.getReturningClause()));
            boolean cteWrite = writesWith(up.getWithItemsList());
            where = "有";
            mode = cteWrite ? AffectedCountMode.UNRELIABLE : returning ? AffectedCountMode.RESULT_ROWS : AffectedCountMode.JDBC;
        } else if (ast instanceof Delete del) {
            write[0] = true;
            requireWhere(core(del), "DELETE");
            boolean returning = del.getReturningClause() != null;
            outputs.addAll(checkReturning(del.getReturningClause()));
            boolean cteWrite = writesWith(del.getWithItemsList());
            where = "有";
            mode = cteWrite ? AffectedCountMode.UNRELIABLE : returning ? AffectedCountMode.RESULT_ROWS : AffectedCountMode.JDBC;
        } else {
            throw RuleException.bad("本期只执行 SELECT、INSERT、UPDATE、DELETE 或 WITH");
        }
        return new Analysis(write[0], where, List.copyOf(outputs), mode);
    }

    private static String topWhere(Select sel) {
        Select body = unwrap(sel);
        if (body instanceof PlainSelect ps && ps.getWhere() != null) return "有";
        return "—";
    }

    private static Select unwrap(Select sel) {
        while (sel instanceof ParenthesedSelect parent) {
            Select inner = parent.getSelect();
            if (inner == null || inner == sel) break;
            sel = inner;
        }
        return sel;
    }

    private static void noteWith(List<? extends WithItem<?>> items, boolean[] write) {
        if (items == null) return;
        for (WithItem<?> item : items) noteCte(item, write);
    }

    private static void noteCte(WithItem<?> item, boolean[] write) {
        Statement body = item.getParenthesedStatement();
        if (body instanceof ParenthesedInsert parent) body = parent.getInsert();
        else if (body instanceof ParenthesedUpdate parent) body = parent.getUpdate();
        else if (body instanceof ParenthesedDelete parent) body = parent.getDelete();
        if (body != null && analyze(body).write()) write[0] = true;
    }

    private static boolean writesWith(List<? extends WithItem<?>> items) {
        boolean[] write = {false};
        noteWith(items, write);
        return write[0];
    }

    /** Null means PostgreSQL must provide authoritative labels for expressions. */
    public static List<String> predictedColumns(String sql) {
        Statement ast = parseOne(sql, 1, null);
        List<? extends SelectItem<?>> items = null;
        if (ast instanceof Select select) {
            Select top = unwrap(select);
            while (top instanceof SetOperationList set && !set.getSelects().isEmpty()) top = unwrap(set.getSelects().get(0));
            if (top instanceof PlainSelect plain) items = plain.getSelectItems();
        } else if (ast instanceof Insert insert) items = insert.getReturningClause();
        else if (ast instanceof Update update) items = update.getReturningClause();
        else if (ast instanceof Delete delete) items = delete.getReturningClause();
        if (items == null) return List.of();
        List<String> names = new ArrayList<>();
        for (SelectItem<?> item : items) {
            if (item.getAlias() == null && !(item.getExpression() instanceof Column)) return null;
            names.add(outputName(item));
        }
        return names;
    }

    private static List<String> validateSelect(Select sel, List<String> clientOutputs, boolean client, Set<Select> seen, boolean[] write) {
        if (sel == null || !seen.add(sel)) return List.of();
        if (sel instanceof ParenthesedSelect parent) {
            Select inner = parent.getSelect();
            if (inner == null || inner == sel) {
                if (client) throw RuleException.bad("查询必须明确列出返回字段");
                return List.of();
            }
            return validateSelect(inner, clientOutputs, client, seen, write);
        }
        noteWith(sel.getWithItemsList(), write);
        if (sel.getWithItemsList() != null) {
            for (WithItem<?> item : sel.getWithItemsList()) {
                Statement body = item.getParenthesedStatement();
                if (body instanceof Select nested) validateSelect(nested, null, false, seen, write);
            }
        }
        if (sel instanceof SetOperationList setOp) {
            List<Select> branches = setOp.getSelects();
            if (branches == null || branches.isEmpty()) throw RuleException.bad("查询必须明确列出返回字段");
            List<String> firstNames = List.of();
            boolean first = true;
            for (Select branch : branches) {
                List<String> names = validateSelect(branch, client && first ? clientOutputs : null, client && first, seen, write);
                if (first) firstNames = names;
                else if (names.size() != firstNames.size()) throw RuleException.bad("集合运算每一支的列数必须相同");
                first = false;
            }
            return firstNames;
        }
        if (!(sel instanceof PlainSelect ps)) {
            if (client) throw RuleException.bad("查询必须明确列出返回字段");
            return List.of();
        }
        if (ps.getIntoTables() != null && !ps.getIntoTables().isEmpty()) {
            throw RuleException.bad("本期不执行 DDL 或管理命令");
        }
        List<String> names = checkItems(ps.getSelectItems());
        if (client && clientOutputs != null) clientOutputs.addAll(names);
        walkFrom(ps.getFromItem(), seen, write);
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) walkFrom(join.getRightItem(), seen, write);
        }
        if (ps.getWhere() != null) {
            ps.getWhere().accept(new ExpressionVisitorAdapter<Void>() {
                @Override
                public <S> Void visit(Select nested, S context) {
                    validateSelect(nested, null, false, seen, write);
                    return super.visit(nested, context);
                }
            });
        }
        return names;
    }

    private static void walkFrom(FromItem item, Set<Select> seen, boolean[] write) {
        if (item instanceof Select sel) validateSelect(sel, null, false, seen, write);
    }

    private static List<String> checkReturning(ReturningClause clause) {
        if (clause == null) return List.of();
        return checkItems(clause);
    }

    private static List<String> checkItems(List<? extends SelectItem<?>> items) {
        if (items == null || items.isEmpty()) throw RuleException.bad("查询和 RETURNING 必须明确列出返回字段，不能使用星号");
        List<String> names = new ArrayList<>();
        for (SelectItem<?> item : items) {
            var expression = item.getExpression();
            if (expression instanceof AllColumns || expression instanceof AllTableColumns) {
                throw RuleException.bad("查询和 RETURNING 必须明确列出返回字段，不能使用星号");
            }
            String name = outputName(item);
            if (names.stream().anyMatch(existing -> existing.equals(name))) {
                throw RuleException.bad("返回列名重复，不能通过");
            }
            names.add(name);
        }
        return names;
    }

    private static String outputName(SelectItem<?> item) {
        if (item.getAlias() != null && item.getAlias().getName() != null) return ident(item.getAlias().getName());
        if (item.getExpression() instanceof Column column) return ident(column.getColumnName());
        return ident(item.getExpression().toString());
    }

    private static String ident(String raw) {
        String text = raw.trim();
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            return text.substring(1, text.length() - 1).replace("\"\"", "\"");
        }
        return text.toLowerCase(Locale.ROOT);
    }

    private static void requireInsertColumns(Insert insert) {
        Insert core = insert instanceof ParenthesedInsert parent && parent.getInsert() != null ? parent.getInsert() : insert;
        if (core.getColumns() == null || core.getColumns().isEmpty()) {
            throw RuleException.bad("INSERT 必须写明写入列");
        }
    }

    private static void requireWhere(Update update, String kind) {
        if (update.getWhere() == null) throw RuleException.bad(kind + " 缺少 WHERE，已拒绝，不能更新或删除全表");
    }

    private static void requireWhere(Delete delete, String kind) {
        if (delete.getWhere() == null) throw RuleException.bad(kind + " 缺少 WHERE，已拒绝，不能更新或删除全表");
    }

    private static Update core(Update update) {
        if (update instanceof ParenthesedUpdate parent && parent.getUpdate() != null) return parent.getUpdate();
        return update;
    }

    private static Delete core(Delete delete) {
        if (delete instanceof ParenthesedDelete parent && parent.getDelete() != null) return parent.getDelete();
        return delete;
    }
}
