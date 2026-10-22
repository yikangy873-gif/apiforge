package com.sharedagent.sql;

import static com.sharedagent.sql.SqlProposalValidator.*;
import java.lang.reflect.*;
import java.util.*;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.*;
import tools.jackson.databind.JsonNode;

/** Fails closed for AST nodes or populated AST properties outside the explicitly verified subset. */
final class SqlAstValidator {
    record Result(List<String> outputFields, Set<String> tables, Set<String> parameters, boolean atMostOne) {}
    record TableDef(String schema, String name, Set<String> columns, Set<String> uniqueColumns) {}
    record Query(List<String> columns, boolean atMostOne) {}
    record Source(int id, Set<String> columns, Set<String> uniqueColumns, boolean atMostOne) {}
    record Expr(boolean aggregate, Set<String> freeColumns) {
        static Expr empty() { return new Expr(false, Set.of()); }
        Expr merge(Expr other) { Set<String> c = new HashSet<>(freeColumns); c.addAll(other.freeColumns); return new Expr(aggregate || other.aggregate, c); }
    }
    static final Set<String> AGGREGATES = Set.of("count", "sum", "avg", "min", "max");
    static final Set<String> FUNCTIONS = Set.of("lower", "upper", "length", "abs", "round", "coalesce", "nullif");
    static final Set<String> BINARY = Set.of("EqualsTo", "NotEqualsTo", "GreaterThan", "GreaterThanEquals", "MinorThan", "MinorThanEquals", "AndExpression", "OrExpression", "Addition", "Subtraction", "Multiplication", "Division", "Modulo", "Concat");
    final List<TableDef> catalog = new ArrayList<>();
    final Set<String> usedTables = new LinkedHashSet<>(), parameters = new LinkedHashSet<>();
    int visited, sourceSequence;
    long deadline;

    SqlAstValidator(JsonNode context) {
        for (JsonNode t : context.path("tables")) {
            Set<String> cols = new LinkedHashSet<>(), unique = new HashSet<>(), primary = new HashSet<>();
            for (JsonNode c : t.path("columns")) cols.add(c.path("name").asString());
            for (JsonNode c : t.path("columns")) {
                if (c.path("unique").asBoolean()) unique.add(c.path("name").asString());
                if (c.path("primaryKey").asBoolean()) primary.add(c.path("name").asString());
            }
            if (primary.size() == 1) unique.addAll(primary);
            catalog.add(new TableDef(t.path("schema").asString(), t.path("name").asString(), cols, unique));
        }
    }
    static String tableKey(String schema, String name) { return schema.length() + ":" + schema + name; }
    Result validate(String sql) {
        preflight(sql);
        deadline = System.nanoTime() + 2_000_000_000L;
        final Statement statement;
        try {
            var statements = CCJSqlParserUtil.parseStatements(sql, parser -> parser.withTimeOut(1000).withAllowComplexParsing(false).withUnsupportedStatements(false));
            require(statements != null, "UNVERIFIED_PARSE", "SQL 无法解析为受支持的语句");
            require(statements.size() == 1, "SQL_SINGLE_STATEMENT", "只允许一条 SQL 语句");
            statement = statements.getFirst();
        }
        catch (JSQLParserException | StackOverflowError e) { throw fail("UNVERIFIED_PARSE", "SQL 无法在受限解析预算内解析为支持的单条语句"); }
        require(statement instanceof Select, "SQL_READ_ONLY", "只允许单条只读 SELECT");
        Query query = select((Select) statement, Map.of(), 0);
        return new Result(query.columns, Set.copyOf(usedTables), Set.copyOf(parameters), query.atMostOne);
    }

    private Query select(Select select, Map<String, Query> inheritedCtes, int depth) {
        budget(depth);
        require(select instanceof PlainSelect || select instanceof ParenthesedSelect, "UNVERIFIED_SYNTAX", "尚未验证 SELECT 节点 " + select.getClass().getSimpleName());
        guard(select, "withItemsList", "limit", "offset", "orderByElements", "alias", "select", "distinct", "selectItems", "fromItem", "joins", "where", "groupBy", "having");
        alias(select.getAlias());
        Map<String, Query> ctes = new LinkedHashMap<>(inheritedCtes);
        Set<String> localCtes = new HashSet<>();
        for (WithItem<?> with : list(select.getWithItemsList())) {
            budget(depth + 1);
            guard(with, "statement", "alias", "materialized");
            String name = alias(with.getAlias());
            require(name != null && localCtes.add(name), "CTE_SCOPE", "CTE 名称必须非空且不能重复");
            require(with.getParenthesedStatement() instanceof ParenthesedSelect, "SQL_READ_ONLY", "CTE 内只允许只读 SELECT，禁止 INSERT/UPDATE/DELETE");
            Query child = select((ParenthesedSelect) with.getParenthesedStatement(), ctes, depth + 1);
            ctes.put(name, child);
        }
        if (select instanceof ParenthesedSelect parenthesed) {
            require(parenthesed.getOrderByElements() == null && parenthesed.getLimit() == null && parenthesed.getOffset() == null, "UNVERIFIED_SYNTAX", "尚未验证括号查询外层排序/分页");
            return select(parenthesed.getSelect(), ctes, depth + 1);
        }
        PlainSelect plain = (PlainSelect) select;
        Scope scope = new Scope(ctes);
        if (plain.getFromItem() != null) from(plain.getFromItem(), scope, depth + 1);
        for (Join join : list(plain.getJoins())) {
            budget(depth + 1);
            guard(join, "onExpressions", "outer", "right", "left", "full", "inner", "simple", "cross", "fromItem");
            from(join.getRightItem(), scope, depth + 1);
            require(join.isCross() || join.isSimple() || !join.getOnExpressions().isEmpty(), "JOIN_CONDITION", "普通 JOIN 必须指定显式 ON 条件");
            for (Expression on : join.getOnExpressions()) require(!expression(on, scope, depth + 1).aggregate, "AGGREGATION", "JOIN 条件不能包含聚合函数");
        }
        if (plain.getDistinct() != null) guard(plain.getDistinct());
        require(!expression(plain.getWhere(), scope, depth + 1).aggregate, "AGGREGATION", "WHERE 不能包含聚合函数");
        Set<String> grouped = new HashSet<>();
        if (plain.getGroupBy() != null) {
            guard(plain.getGroupBy(), "groupByExpressions");
            for (Object item : plain.getGroupBy().getGroupByExpressions()) {
                require(item instanceof Column, "UNVERIFIED_GROUP_BY", "第一阶段 GROUP BY 仅验证真实列，计算分组表达式需人工校验");
                grouped.addAll(expression((Column)item, scope, depth + 1).freeColumns);
            }
        }
        require(plain.getSelectItems() != null && !plain.getSelectItems().isEmpty() && plain.getSelectItems().size() <= 200, "OUTPUT_FIELDS", "SQL 必须产生 1 至 200 个明确输出字段");
        List<String> columns = new ArrayList<>();
        Map<String, Expr> projected = new LinkedHashMap<>();
        Expr projection = Expr.empty();
        for (SelectItem<?> item : plain.getSelectItems()) {
            guard(item, "expression", "alias");
            Expr info = projection(item.getExpression(), scope, depth + 1);
            String name = alias(item.getAlias());
            if (name == null && item.getExpression() instanceof Column col) name = identifier(col.getColumnName());
            require(name != null && !name.isBlank(), "OUTPUT_ALIAS", "计算输出必须提供显式别名");
            require(!projected.containsKey(name), "OUTPUT_ALIAS", "输出别名不能重复");
            columns.add(name); projected.put(name, info); projection = projection.merge(info);
        }
        Expr having = expression(plain.getHaving(), scope, depth + 1);
        List<Expr> orders = new ArrayList<>();
        for (OrderByElement order : list(plain.getOrderByElements())) {
            guard(order, "expression", "asc", "ascDescPresent", "nullOrdering");
            Expression e = order.getExpression();
            require(!(e instanceof LongValue), "UNVERIFIED_ORDER_BY", "请使用列名或输出别名排序，不使用位置序号");
            if (plain.getDistinct() != null) require(
                    (e instanceof Column c && unqualified(c) && projected.containsKey(identifier(c.getColumnName())))
                    || plain.getSelectItems().stream().anyMatch(item -> item.getExpression().toString().equals(e.toString())),
                    "UNVERIFIED_ORDER_BY", "DISTINCT 排序必须明确对应输出列或相同投影表达式");
            if (e instanceof Column c && unqualified(c) && projected.containsKey(identifier(c.getColumnName()))) orders.add(projected.get(identifier(c.getColumnName())));
            else orders.add(expression(e, scope, depth + 1));
        }
        boolean aggregate = projection.aggregate || having.aggregate || orders.stream().anyMatch(Expr::aggregate);
        if (aggregate || plain.getGroupBy() != null || plain.getHaving() != null) {
            require(grouped.containsAll(projection.freeColumns) && grouped.containsAll(having.freeColumns) && orders.stream().allMatch(o -> grouped.containsAll(o.freeColumns)), "AGGREGATION", "聚合查询包含未分组的真实列，请明确聚合粒度");
        }
        boolean limitOne = false;
        if (plain.getLimit() != null) {
            guard(plain.getLimit(), "rowCount");
            limitValue(plain.getLimit().getRowCount(), scope, depth + 1);
            limitOne = plain.getLimit().getRowCount() instanceof LongValue l && l.getValue() <= 1;
        }
        if (plain.getOffset() != null) {
            guard(plain.getOffset(), "offsetExpression");
            limitValue(plain.getOffset().getOffset(), scope, depth + 1);
        }
        boolean singleSource = list(plain.getJoins()).isEmpty() && scope.sources.values().stream().distinct().count() == 1;
        boolean uniqueLookup = singleSource && (scope.sources.values().iterator().next().atMostOne || uniqueEquality(plain.getWhere(), scope));
        boolean one = limitOne || uniqueLookup || (aggregate && plain.getGroupBy() == null) || (plain.getFromItem() == null && list(plain.getJoins()).isEmpty());
        return new Query(List.copyOf(columns), one);
    }

    private boolean uniqueEquality(Expression e, Scope scope) {
        if (e instanceof ParenthesedExpressionList<?> list && list.size() == 1) return uniqueEquality(list.getFirst(), scope);
        if (e instanceof net.sf.jsqlparser.expression.operators.conditional.AndExpression and) return uniqueEquality(and.getLeftExpression(), scope) || uniqueEquality(and.getRightExpression(), scope);
        if (!(e instanceof EqualsTo equals)) return false;
        Expression left=equals.getLeftExpression(), right=equals.getRightExpression();
        if (!(left instanceof Column) && right instanceof Column) { Expression temp=left; left=right; right=temp; }
        if (right instanceof CastExpression cast && cast.getLeftExpression() instanceof JdbcNamedParameter) right=cast.getLeftExpression();
        if (!(left instanceof Column col) || !(right instanceof JdbcNamedParameter || right instanceof LongValue || right instanceof StringValue || right instanceof DoubleValue || right instanceof BooleanValue)) return false;
        Source source = scope.sources.values().iterator().next();
        return source.uniqueColumns.contains(identifier(col.getColumnName())) && scope.resolve(col).startsWith(source.id + ":");
    }

    private void limitValue(Expression value, Scope scope, int depth) {
        require(value instanceof LongValue || value instanceof JdbcNamedParameter, "UNVERIFIED_LIMIT", "LIMIT/OFFSET 仅支持非负整数或命名参数");
        if (value instanceof LongValue l) require(l.getValue() >= 0, "SQL_LIMIT", "分页值不能为负数");
        expression(value, scope, depth);
    }
    private void from(FromItem from, Scope scope, int depth) {
        budget(depth);
        if (from instanceof Table table) {
            guard(table, "partItems", "partDelimiters", "alias");
            require(table.getNameParts().size() <= 2, "UNVERIFIED_TABLE", "只支持 schema.table，不支持数据库/服务器限定");
            String schema = table.getSchemaName() == null ? null : identifier(table.getSchemaName()), name = identifier(table.getName());
            String alias = alias(table.getAlias());
            Query cte = schema == null ? scope.ctes.get(name) : null;
            Set<String> columns, unique = Set.of();
            if (cte != null) columns = new LinkedHashSet<>(cte.columns);
            else {
                require(schema != null, "TABLE_SCOPE", "基础表必须显式写出 schema.table，不能依赖 search_path");
                List<TableDef> matches = catalog.stream().filter(t -> t.name.equals(name) && (schema == null || t.schema.equals(schema))).toList();
                require(matches.size() == 1, "TABLE_SCOPE", "基础表必须唯一匹配本次已选表，不允许越界或歧义表名");
                TableDef def = matches.getFirst(); columns = def.columns; unique = def.uniqueColumns;
                usedTables.add(tableKey(def.schema, def.name));
            }
            Source source = new Source(++sourceSequence, columns, unique, cte != null && cte.atMostOne);
            scope.add("alias:" + (alias == null ? name : alias), source);
            if (alias == null && schema != null) scope.add("qualified:" + tableKey(schema, name), source);
        } else if (from instanceof ParenthesedSelect subquery) {
            String alias = alias(subquery.getAlias());
            require(alias != null, "SUBQUERY_ALIAS", "FROM 子查询必须有别名");
            Query query = select(subquery, scope.ctes, depth + 1);
            scope.add("alias:" + alias, new Source(++sourceSequence, new LinkedHashSet<>(query.columns), Set.of(), query.atMostOne));
        } else throw fail("UNVERIFIED_FROM", "尚未验证 FROM 节点 " + from.getClass().getSimpleName());
    }
    /** 输出项允许把真实列整体转成文本（编译器对识别不了的列类型这样返回）；其他转换仍只允许命名参数。 */
    private Expr projection(Expression expression, Scope scope, int depth) {
        if (expression instanceof CastExpression cast && cast.getLeftExpression() instanceof Column && cast.getColDataType() != null
                && (cast.keyword == null || "CAST".equalsIgnoreCase(cast.keyword))
                && "pg_catalog.text".equalsIgnoreCase(cast.getColDataType().getDataType())) {
            guard(cast, "keyword", "leftExpression", "colDataType", "isImplicitCast");
            guard(cast.getColDataType(), "dataType");
            return expression(cast.getLeftExpression(), scope, depth + 1);
        }
        return expression(expression, scope, depth);
    }

    private Expr expression(Expression expression, Scope scope, int depth) {
        if (expression == null) return Expr.empty();
        budget(depth);
        if (expression instanceof Column col) {
            guard(col, "table", "columnName", "commentText", "tableDelimiter");
            return new Expr(false, Set.of(scope.resolve(col)));
        }
        if (expression instanceof JdbcNamedParameter parameter) {
            guard(parameter, "name", "parameterCharacter");
            require(":".equals(parameter.getParameterCharacter()) && NAME.matcher(parameter.getName()).matches(), "PARAMETERS", "仅支持 :name 命名参数");
            parameters.add(parameter.getName()); return Expr.empty();
        }
        if (expression instanceof CastExpression cast) {
            guard(cast, "keyword", "leftExpression", "colDataType", "isImplicitCast");
            require(cast.keyword == null || "CAST".equalsIgnoreCase(cast.keyword), "UNVERIFIED_CAST", "仅支持 CAST 或 :: 参数转换");
            require(cast.getLeftExpression() instanceof JdbcNamedParameter, "UNVERIFIED_CAST", "类型转换仅允许命名标量参数");
            var type=cast.getColDataType();
            require(type != null, "UNVERIFIED_CAST", "转换必须指定内置类型");
            guard(type, "dataType");
            String target=type.getDataType().toLowerCase(Locale.ROOT);
            require(Set.of("pg_catalog.int8","pg_catalog.int4","pg_catalog.int2","pg_catalog.numeric","pg_catalog.text","pg_catalog.varchar","pg_catalog.bool","pg_catalog.date","pg_catalog.timestamp","pg_catalog.uuid").contains(target),
                    "UNVERIFIED_CAST", "仅支持明确允许的 PostgreSQL 内置标量类型，禁止自定义类型、数组和类型修饰");
            return expression(cast.getLeftExpression(), scope, depth + 1);
        }
        if (expression instanceof JdbcParameter) throw fail("PARAMETERS", "禁止位置参数，请使用 :name");
        if (expression instanceof LongValue || expression instanceof DoubleValue || expression instanceof StringValue || expression instanceof BooleanValue || expression instanceof NullValue) {
            guard(expression, "stringValue", "value", "prefix"); return Expr.empty();
        }
        if (expression instanceof BinaryExpression binary && BINARY.contains(expression.getClass().getSimpleName())) {
            guard(binary, "leftExpression", "rightExpression", "operator");
            return expression(binary.getLeftExpression(), scope, depth + 1).merge(expression(binary.getRightExpression(), scope, depth + 1));
        }
        if (expression instanceof LikeExpression like) {
            guard(like, "leftExpression", "rightExpression", "not", "escapeExpression", "likeKeyWord");
            return expression(like.getLeftExpression(), scope, depth + 1).merge(expression(like.getRightExpression(), scope, depth + 1)).merge(expression(like.getEscape(), scope, depth + 1));
        }
        if (expression instanceof Function function) return function(function, scope, depth);
        if (expression instanceof IsNullExpression isNull) {
            guard(isNull, "leftExpression", "not", "useIsNull", "useNotNull");
            return expression(isNull.getLeftExpression(), scope, depth + 1);
        }
        if (expression instanceof InExpression in) {
            guard(in, "leftExpression", "rightExpression", "not");
            if (in.getRightExpression() instanceof ParenthesedSelect subquery) {
                require(select(subquery, scope.ctes, depth + 1).columns.size() == 1, "SUBQUERY_COLUMNS", "IN 子查询必须只输出一列");
                return expression(in.getLeftExpression(), scope, depth + 1);
            }
            return expression(in.getLeftExpression(), scope, depth + 1).merge(expression(in.getRightExpression(), scope, depth + 1));
        }
        if (expression instanceof Between between) {
            guard(between, "leftExpression", "not", "betweenExpressionStart", "betweenExpressionEnd");
            return expression(between.getLeftExpression(), scope, depth + 1).merge(expression(between.getBetweenExpressionStart(), scope, depth + 1)).merge(expression(between.getBetweenExpressionEnd(), scope, depth + 1));
        }
        if (expression instanceof NotExpression not) { guard(not, "expression"); return expression(not.getExpression(), scope, depth + 1); }
        if (expression instanceof SignedExpression signed) { guard(signed, "sign", "expression"); return expression(signed.getExpression(), scope, depth + 1); }
        if (expression instanceof ExpressionList<?> expressions && (expression.getClass() == ExpressionList.class || expression.getClass() == ParenthesedExpressionList.class)) {
            Expr result = Expr.empty(); for (Object child : expressions) result = result.merge(expression((Expression) child, scope, depth + 1)); return result;
        }
        if (expression instanceof CaseExpression c) {
            guard(c, "usingBrackets", "switchExpression", "whenClauses", "elseExpression");
            Expr result = expression(c.getSwitchExpression(), scope, depth + 1).merge(expression(c.getElseExpression(), scope, depth + 1));
            for (WhenClause when : list(c.getWhenClauses())) result = result.merge(expression(when, scope, depth + 1)); return result;
        }
        if (expression instanceof WhenClause when) {
            guard(when, "whenExpression", "thenExpression");
            return expression(when.getWhenExpression(), scope, depth + 1).merge(expression(when.getThenExpression(), scope, depth + 1));
        }
        if (expression instanceof ExistsExpression exists) {
            guard(exists, "rightExpression", "not");
            require(exists.getRightExpression() instanceof ParenthesedSelect, "UNVERIFIED_SUBQUERY", "EXISTS 必须是只读子查询");
            select((ParenthesedSelect) exists.getRightExpression(), scope.ctes, depth + 1); return Expr.empty();
        }
        if (expression instanceof ParenthesedSelect subquery) {
            Query q = select(subquery, scope.ctes, depth + 1);
            require(q.columns.size() == 1, "SUBQUERY_COLUMNS", "表达式子查询必须仅输出一列");
            require(q.atMostOne, "SUBQUERY_CARDINALITY", "标量子查询必须能证明最多一行");
            return Expr.empty();
        }
        throw fail("UNVERIFIED_EXPRESSION", "尚未验证表达式 " + expression.getClass().getSimpleName());
    }
    private Expr function(Function function, Scope scope, int depth) {
        guard(function, "nameparts", "parameters", "allColumns", "distinct");
        List<String> parts = function.getMultipartName();
        require(parts != null && (parts.size() == 1 || (parts.size() == 2 && identifier(parts.getFirst()).equals("pg_catalog"))), "UNVERIFIED_FUNCTION", "只允许已列入白名单的内建函数");
        String name = identifier(parts.getLast());
        require(AGGREGATES.contains(name) || FUNCTIONS.contains(name), "UNVERIFIED_FUNCTION", "未知函数无法证明只读性");
        if (Set.of("coalesce", "nullif").contains(name))
            require(parts.size() == 1 && parts.getFirst().matches("(?i)(coalesce|nullif)"), "UNVERIFIED_FUNCTION", "COALESCE/NULLIF 仅允许未加引号的关键字形式");
        else require(parts.size() == 2, "UNVERIFIED_FUNCTION", "内建函数必须显式使用 pg_catalog，不能依赖 search_path 或同名重载");
        int count = function.getParameters() == null ? 0 : function.getParameters().size();
        boolean star = function.isAllColumns() || (count == 1 && function.getParameters().get(0) instanceof AllColumns);
        if (star) {
            require(name.equals("count") && !function.isDistinct(), "UNVERIFIED_FUNCTION", "只有 COUNT(*) 支持星号");
            if (count == 1) guard(function.getParameters().get(0));
            return new Expr(true, Set.of());
        }
        require(count >= 1, "FUNCTION_ARITY", "函数参数不能为空");
        if (AGGREGATES.contains(name) || Set.of("lower", "upper", "length", "abs").contains(name)) require(count == 1, "FUNCTION_ARITY", "函数参数数量不匹配");
        if (name.equals("nullif")) require(count == 2, "FUNCTION_ARITY", "nullif 必须包含两个参数");
        if (name.equals("round")) require(count <= 2, "FUNCTION_ARITY", "round 仅接受一或两个参数");
        require(AGGREGATES.contains(name) || !function.isDistinct(), "UNVERIFIED_FUNCTION", "非聚合函数不支持 DISTINCT");
        Expr child = expression(function.getParameters(), scope, depth + 1);
        if (AGGREGATES.contains(name)) { require(!child.aggregate, "AGGREGATION", "禁止嵌套聚合"); return new Expr(true, Set.of()); }
        return child;
    }

    private final class Scope {
        final Map<String, Query> ctes;
        final Map<String, Source> sources = new LinkedHashMap<>();
        Scope(Map<String, Query> ctes) { this.ctes = ctes; }
        void add(String name, Source source) { require(sources.putIfAbsent(name, source) == null, "ALIAS_SCOPE", "同一作用域的表别名不得重复"); }
        String resolve(Column column) {
            String name = identifier(column.getColumnName());
            List<Source> matches;
            if (unqualified(column)) matches = sources.values().stream().distinct().filter(s -> s.columns.contains(name)).toList();
            else {
                Table table = column.getTable(); guard(table, "partItems", "partDelimiters");
                require(table.getNameParts().size() <= 2, "UNVERIFIED_COLUMN", "列限定符只能使用表别名或 schema.table");
                String qualifier = table.getSchemaName() == null ? "alias:" + identifier(table.getName()) : "qualified:" + tableKey(identifier(table.getSchemaName()), identifier(table.getName()));
                Source source = sources.get(qualifier); matches = source != null && source.columns.contains(name) ? List.of(source) : List.of();
            }
            require(matches.size() == 1, "COLUMN_SCOPE", "列必须唯一匹配当前作用域的真实列；未知、歧义或相关外层列均阻断");
            return matches.getFirst().id + ":" + name;
        }
    }
    private static boolean unqualified(Column c) { return c.getTable() == null || c.getTable().getName() == null || c.getTable().getName().isBlank(); }
    private static String alias(Alias a) { if (a == null) return null; guard(a, "name", "useAs"); return identifier(a.getName()); }
    private static String identifier(String value) {
        require(value != null && !value.isBlank(), "IDENTIFIER", "标识符不能为空");
        if (value.startsWith("\"") && value.endsWith("\"")) return value.substring(1, value.length()-1).replace("\"\"", "\"");
        require(value.matches("[A-Za-z_][A-Za-z0-9_$]*"), "UNVERIFIED_IDENTIFIER", "仅支持普通 PostgreSQL 标识符或双引号标识符");
        return value.toLowerCase(Locale.ROOT);
    }
    private void budget(int depth) { require(depth <= 48 && ++visited <= 4000 && System.nanoTime() < deadline, "UNVERIFIED_COMPLEXITY", "SQL 静态分析超过嵌套、节点或时间预算"); }
    private static <T> List<T> list(List<T> list) { return list == null ? List.of() : list; }

    /** Guard every populated field, including inherited SELECT modifiers. Unknown fields fail closed. */
    private static void guard(Object node, String... allowedNames) {
        Set<String> allowed = Set.of(allowedNames);
        for (Class<?> type=node.getClass(); type != null && type.getName().startsWith("net.sf.jsqlparser."); type=type.getSuperclass()) {
            if (type.getName().equals("net.sf.jsqlparser.parser.ASTNodeAccessImpl")) break;
            for (Field f : type.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic() || allowed.contains(f.getName())) continue;
                try {
                    f.setAccessible(true); Object value = f.get(node);
                    if (value == null || Boolean.FALSE.equals(value) || (value instanceof Number n && n.doubleValue() == 0) || (value instanceof Collection<?> c && c.isEmpty())) continue;
                    throw fail("UNVERIFIED_SYNTAX", "尚未验证语法属性 " + type.getSimpleName() + "." + f.getName());
                } catch (IllegalAccessException | java.lang.reflect.InaccessibleObjectException e) { throw fail("UNVERIFIED_AST", "无法完整检查 SQL AST"); }
            }
        }
    }
    /** Linear preflight bounds parser work before creating parser worker threads. */
    private static void preflight(String sql) {
        require(sql != null && !sql.isBlank() && sql.length() <= 100_000, "SQL_LIMIT", "SQL 必须非空且不超过 100000 字符");
        int depth=0, tokens=0, commentDepth=0, quoteStart=0;
        boolean single=false, quoted=false, line=false;
        for (int i=0;i<sql.length();i++) {
            char c=sql.charAt(i), next=i+1 < sql.length() ? sql.charAt(i+1) : '\0';
            require(c!='\0', "SQL_PARSE", "SQL 不得包含 NUL");
            if (line) { if (c=='\n' || c=='\r') line=false; continue; }
            if (commentDepth > 0) { if (c=='/' && next=='*') { commentDepth++; i++; } else if (c=='*' && next=='/') { commentDepth--; i++; } continue; }
            if (single) { if (c=='\'') { if (next=='\'') i++; else single=false; } continue; }
            if (quoted) {
                if (c=='"') {
                    if (next=='"') i++;
                    else {
                        require(sql.substring(quoteStart, i).indexOf('.') < 0, "UNVERIFIED_IDENTIFIER", "当前解析器不能可靠保留带点双引号标识符的作用域");
                        quoted=false;
                    }
                }
                continue;
            }
            if (c=='-' && next=='-') { line=true; i++; continue; }
            if (c=='/' && next=='*') { commentDepth=1; i++; continue; }
            if (c=='\'') { single=true; tokens++; continue; }
            if (c=='"') { quoted=true; quoteStart=i+1; tokens++; continue; }
            require(c!='$' && c!='`' && c!='[' && c!=']', "UNVERIFIED_LEXICAL", "尚未验证美元引用、美元位置参数或非 PostgreSQL 标识符语法");
            if (c=='(') require(++depth <= 48, "UNVERIFIED_COMPLEXITY", "SQL 括号嵌套超过 48 层");
            if (c==')') depth--;
            if (!Character.isWhitespace(c) && (i==0 || !Character.isLetterOrDigit(c) || !Character.isLetterOrDigit(sql.charAt(i-1)))) require(++tokens <= 4000, "UNVERIFIED_COMPLEXITY", "SQL 词元超过 4000 个");
        }
        require(!single && !quoted && commentDepth==0 && depth==0, "SQL_PARSE", "SQL 引号、注释或括号不完整");
    }
}
