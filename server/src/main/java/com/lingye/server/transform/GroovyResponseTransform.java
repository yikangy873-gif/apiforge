package com.lingye.server.transform;

import com.lingye.server.RuleException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;

/** A bounded interpreter for a data-only Groovy subset. Never compiles or runs Groovy bytecode. */
public final class GroovyResponseTransform {
    private static final Set<String> FORBIDDEN = Set.of("class", "metaClass", "classLoader", "binding", "this", "super", "owner", "delegate", "thisObject", "__proto__", "prototype", "constructor");
    private static final Set<String> METHODS = Set.of("groupBy", "collect", "findAll", "unique", "values", "get", "size", "isEmpty", "singleOrNull");
    private static final Set<String> OPS = Set.of("[", "==", "!=", "&&", "||", "<", ">", "<=", ">=");
    private enum Kind { ANY, ROW, ROWS, GROUPS, ROW_GROUPS, LIST, MAP }
    private static final Set<String> BINDINGS = Set.of("rows", "request", "params", "http");
    @FunctionalInterface public interface HttpInvoker { Map<String,Object> request(Map<String,Object> options); }
    public record RuntimeContext(Map<String,Object> request, Map<String,Object> params, HttpInvoker http, long deadlineNanos) {
        public RuntimeContext { Objects.requireNonNull(request); Objects.requireNonNull(params); }
    }
    private static Map<String,Kind> initialKinds() { return new HashMap<>(Map.of("rows",Kind.ROWS,"request",Kind.MAP,"params",Kind.MAP)); }
    public static boolean requiresHttp(String script) {
        if (script == null || script.isBlank()) return false;
        if (BusinessGroovy.supports(script)) return BusinessGroovy.usesHttp(script);
        Check check = new Check(null);
        check.block(parse(script), initialKinds(), 0);
        return check.usesHttp;
    }
    private GroovyResponseTransform() {}
    private static RuleException bad(String message) { return RuleException.bad("Groovy 转换：" + message, "responseScript"); }
    public static void validate(String script) { validate(script, null); }
    public static void validate(String script, Set<String> columns) {
        if(script == null || script.isBlank()) return;
        if (BusinessGroovy.supports(script)) { BusinessGroovy.validate(script); return; }
        new Check(columns).block(parse(script), initialKinds(), 0);
    }
    public static Object evaluate(String script, List<Map<String,Object>> rows) {
        return evaluate(script, rows, new RuntimeContext(Map.of(), Map.of(), null, Long.MAX_VALUE));
    }
    public static Object evaluate(String script, List<Map<String,Object>> rows, RuntimeContext context) {
        if (BusinessGroovy.supports(script)) {
            return BusinessGroovy.evaluate(script, new BusinessGroovy.Context(context.request(), context.params(), rows,
                    System.getenv().getOrDefault("LINGYE_GROOVY_CURRENT_ENV", "local"),
                    context.deadlineNanos(), null, context.http()));
        }
        BlockStatement tree = parse(script);
        new Check(null).block(tree,initialKinds(),0);
        Budget budget = new Budget(context);
        if(rows.size()>10_000) throw bad("输入行数超过 10000");
        data(rows,budget,0);
        data(context.request(),budget,0);
        data(context.params(),budget,0);
        Object result = run(tree,new HashMap<>(Map.of("rows",rows,"request",context.request(),"params",context.params())),budget,0);
        if(result instanceof Returned returned) result=returned.value;
        if(result != null && !(result instanceof Map) && !(result instanceof List)) throw bad("return 必须返回对象、数组或 null");
        data(result,budget.freshDataBudget(),0);
        return result;
    }
    private static BlockStatement parse(String script) {
        if(script == null || script.isBlank() || script.getBytes(StandardCharsets.UTF_8).length>16_384) throw bad("脚本必须为不超过 16 KiB 的文本");
        // Annotations and dependency resolution are never accepted, including before AST construction.
        if(script.indexOf('@')>=0 || script.indexOf('\\')>=0) throw bad("不支持注解、依赖加载和反斜杠转义");
        int nesting=0;
        for(char c:script.toCharArray()) { if(c=='('||c=='['||c=='{') { if(++nesting>64) throw bad("语法嵌套过深"); } else if(c==')'||c==']'||c=='}') nesting--; }
        try {
            SourceUnit source = SourceUnit.create("ResponseTransform.groovy",script);
            source.parse(); source.completePhase(); source.nextPhase(); source.convert();
            ModuleNode module=source.getAST();
            if(module.getPackage()!=null || !module.getImports().isEmpty() || !module.getStarImports().isEmpty() || !module.getStaticImports().isEmpty() || !module.getStaticStarImports().isEmpty() || !module.getMethods().isEmpty()) throw bad("不支持包、导入或方法定义");
            for(ClassNode type:module.getClasses()) if(!type.isScript() || !type.getAnnotations().isEmpty() || !type.getFields().isEmpty()) throw bad("不支持类、字段或注解");
            return module.getStatementBlock();
        } catch(RuleException e) { throw e; }
        catch(Exception | StackOverflowError e) { throw bad("脚本语法无效或不在支持范围内"); }
    }
    private static String key(Object value) { if(!(value instanceof String s) || FORBIDDEN.contains(s) || s.length()>128) throw bad("对象字段名不受支持"); return s; }
    private static List<Expression> args(MethodCallExpression call) {
        if(!(call.getArguments() instanceof TupleExpression t)) throw bad("调用参数不受支持");
        return t.getExpressions();
    }
    private static final class Check {
        final Set<String> columns; int visited; boolean usesHttp;
        Check(Set<String> columns){this.columns=columns;}
        void tick(int depth) { if(++visited>4000 || depth>48) throw bad("脚本超过静态复杂度限制"); }
        Kind block(Statement stmt, Map<String,Kind> scope, int depth) {
            tick(depth);
            if(stmt instanceof BlockStatement b) { Kind last=Kind.ANY; for(Statement s:b.getStatements()) last=block(s,scope,depth+1);return last; }
            if(stmt instanceof ReturnStatement r) return expr(r.getExpression(),scope,depth+1);
            if(stmt instanceof ExpressionStatement e) return expr(e.getExpression(),scope,depth+1);
            if(stmt instanceof IfStatement i) { expr(i.getBooleanExpression(),scope,depth+1);block(i.getIfBlock(),new HashMap<>(scope),depth+1);block(i.getElseBlock(),new HashMap<>(scope),depth+1);return Kind.ANY; }
            if(stmt instanceof EmptyStatement) return Kind.ANY;
            throw bad("仅支持 def、return、if 和数据表达式");
        }
        Kind expr(Expression e, Map<String,Kind> scope, int depth) {
            tick(depth);
            if(e instanceof ConstantExpression c) {Object v=c.getValue();if(v==null||v instanceof String||v instanceof Number||v instanceof Boolean)return Kind.ANY;throw bad("常量类型不支持");}
            if(e instanceof VariableExpression v) {if(!scope.containsKey(v.getName())||FORBIDDEN.contains(v.getName()))throw bad("未知变量 " + v.getName());return scope.get(v.getName());}
            if(e instanceof DeclarationExpression d) {
                if(!(d.getLeftExpression() instanceof VariableExpression v) || FORBIDDEN.contains(v.getName()) || BINDINGS.contains(v.getName()) || !v.isDynamicTyped() || scope.containsKey(v.getName())) throw bad("只允许定义不重复的 def 局部变量");
                Kind value=expr(d.getRightExpression(),scope,depth+1);scope.put(v.getName(),value);return value;
            }
            if(e instanceof MapExpression m) {Set<String> keys=new HashSet<>();for(MapEntryExpression entry:m.getMapEntryExpressions()){if(!(entry.getKeyExpression() instanceof ConstantExpression c)||!keys.add(key(c.getValue())))throw bad("Map 键必须是唯一字符串常量");expr(entry.getValueExpression(),scope,depth+1);}return Kind.MAP;}
            if(e instanceof ListExpression l) {for(Expression item:l.getExpressions())expr(item,scope,depth+1);return Kind.LIST;}
            if(e instanceof PropertyExpression p) {if(p.isSpreadSafe() || p instanceof AttributeExpression || !(p.getProperty() instanceof ConstantExpression c))throw bad("仅支持固定字段访问");String name=key(c.getValue());Kind target=expr(p.getObjectExpression(),scope,depth+1);if(target==Kind.ROW && columns!=null&&!columns.contains(name))throw bad("查询结果没有字段 " + name);return Kind.ANY;}
            if(e instanceof BooleanExpression b) return expr(b.getExpression(),scope,depth+1);
            if(e instanceof NotExpression n) {expr(n.getExpression(),scope,depth+1);return Kind.ANY;}
            if(e instanceof TernaryExpression t) {expr(t.getBooleanExpression(),scope,depth+1);Kind a=expr(t.getTrueExpression(),scope,depth+1),b=expr(t.getFalseExpression(),scope,depth+1);return a==b?a:Kind.ANY;}
            if(e instanceof BinaryExpression b) {String op=b.getOperation().getText();if(!OPS.contains(op))throw bad("不支持运算 " + op);Kind left=expr(b.getLeftExpression(),scope,depth+1);expr(b.getRightExpression(),scope,depth+1);if(op.equals("[")&& b.getRightExpression() instanceof ConstantExpression c && c.getValue() instanceof String) {String name=key(c.getValue());if(left==Kind.ROW&&columns!=null&&!columns.contains(name))throw bad("查询结果没有字段 " + name);}return op.equals("[") ? (left==Kind.ROWS?Kind.ROW:left==Kind.ROW_GROUPS?Kind.ROWS:Kind.ANY) : Kind.ANY;}
            if(e instanceof MethodCallExpression call) {
                if (isHttpCall(call)) {
                    if (call.isSafe() || call.isSpreadSafe() || call.isImplicitThis() || args(call).size()!=1) throw bad("http.request 需要一个请求对象");
                    Kind options=expr(args(call).getFirst(),scope,depth+1);
                    if (options!=Kind.MAP && options!=Kind.ANY) throw bad("http.request 需要请求对象");
                    usesHttp=true;
                    return Kind.MAP;
                }
                String method=call.getMethodAsString();if(call.isImplicitThis()||call.isSpreadSafe()||!METHODS.contains(method==null?"":method))throw bad("方法不在数据转换白名单内");
                Kind target=expr(call.getObjectExpression(),scope,depth+1);List<Expression> args=args(call);
                if(method.equals("singleOrNull")) {
                    if(!args.isEmpty() || target!=Kind.ROWS)throw bad("singleOrNull 只接受查询行列表且不接受参数");
                    return Kind.ROW;
                }
                if(Set.of("groupBy","collect","findAll","unique").contains(method)) {
                    if(args.size()!=1 || !(args.getFirst() instanceof ClosureExpression closure))throw bad("集合操作需要一个闭包");
                    Map<String,Kind> inner=new HashMap<>(scope);Parameter[] params=closure.getParameters();
                    Kind item=target==Kind.ROWS?Kind.ROW:target==Kind.ROW_GROUPS?Kind.ROWS:Kind.ANY;
                    if(params==null || params.length==0) inner.put("it",item);
                    else {if(params.length>2||target!=Kind.GROUPS&&target!=Kind.MAP&&params.length>1)throw bad("闭包参数数量不匹配");for(int i=0;i<params.length;i++){if(FORBIDDEN.contains(params[i].getName())||BINDINGS.contains(params[i].getName()))throw bad("闭包参数名不支持");inner.put(params[i].getName(),target==Kind.GROUPS&&i==1?Kind.ROWS:item);}}
                    Kind returned=block(closure.getCode(),inner,depth+1);
                    return method.equals("groupBy")?(target==Kind.ROWS?Kind.GROUPS:Kind.MAP):method.equals("collect")?(returned==Kind.ROW?Kind.ROWS:returned==Kind.ROWS?Kind.ROW_GROUPS:Kind.LIST):target;
                }
                if(method.equals("get")) {if(args.size()!=1||!(args.getFirst() instanceof ConstantExpression c))throw bad("get 只接受固定字段名");String name=key(c.getValue());if(target==Kind.ROW&&columns!=null&&!columns.contains(name))throw bad("查询结果没有字段 " + name);}
                else if(!args.isEmpty())throw bad("方法不接受参数");
                return method.equals("values")?(target==Kind.GROUPS?Kind.ROW_GROUPS:Kind.LIST):Kind.ANY;
            }
            throw bad("不支持表达式 " + e.getClass().getSimpleName());
        }
    }
    private static boolean isHttpCall(MethodCallExpression call) {
        return call.getObjectExpression() instanceof VariableExpression v && v.getName().equals("http") && "request".equals(call.getMethodAsString());
    }
    private record Returned(Object value) {}
    private static final class Budget {
        int remaining=200_000, chars;
        long deadline=System.nanoTime()+500_000_000L;
        final RuntimeContext context;
        Budget() { this(new RuntimeContext(Map.of(), Map.of(), null, Long.MAX_VALUE)); }
        Budget(RuntimeContext context) { this.context=context; }
        Budget freshDataBudget() { Budget fresh=new Budget(context); fresh.deadline=deadline; fresh.remaining=remaining; return fresh; }
        void tick(int depth) {if(--remaining<0 || depth>64 || System.nanoTime()>deadline || System.nanoTime()>context.deadlineNanos())throw bad("转换超过操作次数、嵌套或时间限制");}
    }
    private static Object run(Statement stmt,Map<String,Object> scope,Budget b,int depth) {
        b.tick(depth);
        if(stmt instanceof BlockStatement block){Object last=null;for(Statement child:block.getStatements()){last=run(child,scope,b,depth+1);if(last instanceof Returned)return last;}return last;}
        if(stmt instanceof ReturnStatement r)return new Returned(eval(r.getExpression(),scope,b,depth+1));
        if(stmt instanceof ExpressionStatement e)return eval(e.getExpression(),scope,b,depth+1);
        if(stmt instanceof IfStatement i)return run(truth(eval(i.getBooleanExpression(),scope,b,depth+1))?i.getIfBlock():i.getElseBlock(),new HashMap<>(scope),b,depth+1);
        return null;
    }
    private static Object eval(Expression e,Map<String,Object> scope,Budget b,int depth) {
        b.tick(depth);
        if(e instanceof ConstantExpression c)return c.getValue();
        if(e instanceof VariableExpression v)return scope.get(v.getName());
        if(e instanceof DeclarationExpression d){Object v=eval(d.getRightExpression(),scope,b,depth+1);scope.put(((VariableExpression)d.getLeftExpression()).getName(),v);return v;}
        if(e instanceof MapExpression m){Map<String,Object> result=new LinkedHashMap<>();for(MapEntryExpression entry:m.getMapEntryExpressions())result.put(key(((ConstantExpression)entry.getKeyExpression()).getValue()),eval(entry.getValueExpression(),scope,b,depth+1));return result;}
        if(e instanceof ListExpression l){List<Object> result=new ArrayList<>();for(Expression item:l.getExpressions())result.add(eval(item,scope,b,depth+1));return result;}
        if(e instanceof PropertyExpression p)return get(eval(p.getObjectExpression(),scope,b,depth+1),((ConstantExpression)p.getProperty()).getValue(),p.isSafe());
        if(e instanceof NotExpression n)return !truth(eval(n.getExpression(),scope,b,depth+1));
        if(e instanceof BooleanExpression bool)return eval(bool.getExpression(),scope,b,depth+1);
        if(e instanceof ElvisOperatorExpression t){Object value=eval(t.getTrueExpression(),scope,b,depth+1);return truth(value)?value:eval(t.getFalseExpression(),scope,b,depth+1);}
        if(e instanceof TernaryExpression t)return eval(truth(eval(t.getBooleanExpression(),scope,b,depth+1))?t.getTrueExpression():t.getFalseExpression(),scope,b,depth+1);
        if(e instanceof BinaryExpression x){String op=x.getOperation().getText();Object left=eval(x.getLeftExpression(),scope,b,depth+1);if(op.equals("&&")&&!truth(left))return false;if(op.equals("||")&&truth(left))return true;Object right=eval(x.getRightExpression(),scope,b,depth+1);return switch(op){case "["->get(left,right,false);case "=="->equal(left,right);case "!="->!equal(left,right);case "&&","||"->truth(right);case "<"->compare(left,right)<0;case ">"->compare(left,right)>0;case "<="->compare(left,right)<=0;case ">="->compare(left,right)>=0;default->throw bad("不支持运算");};}
        if(e instanceof MethodCallExpression call && isHttpCall(call)) {
            Object options=eval(args(call).getFirst(),scope,b,depth+1);
            if (!(options instanceof Map<?,?> map)) throw bad("http.request 需要请求对象");
            data(options,b.freshDataBudget(),0);
            if (b.context.http()==null) throw bad("当前执行未启用 HTTP 调用");
            Map<String,Object> copy=new LinkedHashMap<>();
            for(var entry:map.entrySet()) copy.put(key(entry.getKey()),entry.getValue());
            long started=System.nanoTime();
            Map<String,Object> response;
            try { response=b.context.http().request(Collections.unmodifiableMap(copy)); }
            finally { b.deadline+=System.nanoTime()-started; }
            b.tick(depth);
            data(response,b.freshDataBudget(),0);
            return response;
        }
        if(e instanceof MethodCallExpression call){Object target=eval(call.getObjectExpression(),scope,b,depth+1);if(target==null&&call.isSafe())return null;String method=call.getMethodAsString();List<Expression> args=args(call);
            if(method.equals("singleOrNull")) {
                if(!(target instanceof List<?> list))throw bad("singleOrNull 要求 List");
                if(list.size()>1)throw bad("单对象响应查询返回多行，请收紧查询条件或改用数组响应");
                return list.isEmpty()?null:list.getFirst();
            }
            if(method.equals("get"))return get(target,((ConstantExpression)args.getFirst()).getValue(),false);
            if(method.equals("size")||method.equals("isEmpty")){int size=target instanceof Collection<?> c?c.size():target instanceof Map<?,?> m?m.size():target instanceof String s?s.length():-1;if(size<0)throw bad("size/isEmpty 要求集合或字符串");return method.equals("size")?size:size==0;}
            if(method.equals("values")){if(!(target instanceof Map<?,?> m))throw bad("values 要求 Map");return new ArrayList<>(m.values());}
            ClosureExpression closure=(ClosureExpression)args.getFirst();
            if(target instanceof Map<?,?> map){if(!method.equals("collect"))throw bad("Map 只支持 collect/values/get/size/isEmpty");List<Object> out=new ArrayList<>();for(var entry:map.entrySet()){b.tick(depth);out.add(invoke(closure,scope,b,depth+1,entry.getKey(),entry.getValue()));}return out;}
            if(!(target instanceof List<?> list))throw bad("集合转换要求 List");
            List<Object> out=new ArrayList<>();Map<Object,List<Object>> groups=new LinkedHashMap<>();Set<Object> seen=new HashSet<>();
            for(Object item:list){b.tick(depth);Object value=invoke(closure,scope,b,depth+1,item);switch(method){case "collect"->out.add(value);case "findAll"->{if(truth(value))out.add(item);}case "unique"->{if(value instanceof Map||value instanceof List)throw bad("unique 键必须是标量");if(seen.add(value))out.add(item);}case "groupBy"->{if(value instanceof Map||value instanceof List)throw bad("分组键必须是标量");groups.computeIfAbsent(value,k->new ArrayList<>()).add(item);}default->throw bad("集合方法不支持");}}
            return method.equals("groupBy")?groups:out;
        }
        throw bad("表达式不支持");
    }
    private static Object invoke(ClosureExpression closure,Map<String,Object> scope,Budget b,int depth,Object... values){Map<String,Object> local=new HashMap<>(scope);Parameter[] params=closure.getParameters();if(params==null||params.length==0)local.put("it",values[0]);else for(int i=0;i<params.length;i++)local.put(params[i].getName(),i<values.length?values[i]:null);Object result=run(closure.getCode(),local,b,depth+1);return result instanceof Returned r?r.value:result;}
    private static Object get(Object target,Object index,boolean safe){if(target==null&&safe)return null;if(target instanceof Map<?,?> map){String name=key(index);if(!map.containsKey(name))throw bad("查询结果或对象缺少字段 " + name);return map.get(name);}if(target instanceof List<?> list&&index instanceof Number n){int i;try{i=new BigDecimal(n.toString()).intValueExact();}catch(ArithmeticException ex){throw bad("数组下标必须为范围内整数");}if(i<0||i>=list.size())throw bad("数组下标越界");return list.get(i);}throw bad("只支持 Map 字段和 List 整数下标");}
    private static boolean truth(Object v){return v!=null&&(!(v instanceof Boolean x)||x)&&(!(v instanceof Collection<?> x)||!x.isEmpty())&&(!(v instanceof Map<?,?> x)||!x.isEmpty())&&(!(v instanceof String x)||!x.isEmpty())&&(!(v instanceof Number x)||new BigDecimal(x.toString()).signum()!=0);}
    private static boolean equal(Object a,Object b){
        // Null guards do not traverse containers and must work for nullable query rows.
        if(a==null || b==null)return a==b;
        if(a instanceof Map || a instanceof List || b instanceof Map || b instanceof List)throw bad("只支持标量比较");
        return a instanceof Number&&b instanceof Number?compare(a,b)==0:Objects.equals(a,b);
    }
    private static int compare(Object a,Object b){if(a instanceof Number&&b instanceof Number)return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString()));if(a instanceof String x&&b instanceof String y)return x.compareTo(y);throw bad("比较要求同类型数字或字符串");}
    private static int jsonSize(String text) {
        int bytes=2;
        for(int i=0;i<text.length();){int c=text.codePointAt(i);i+=Character.charCount(c);bytes+=c<32?6:c==34||c==92?2:c<128?1:c<2048?2:c<65536?3:4;if(bytes>262144)throw bad("JSON 文本超过 256 KiB");}
        return bytes;
    }
    private static void data(Object value,Budget budget,int depth){
        budget.tick(depth);
        if(depth>16)throw bad("JSON 数据最多嵌套 16 层");
        budget.chars+=4;
        if(value==null || value instanceof Boolean) { budget.chars+=5; }
        else if(value instanceof Number n) { budget.chars+=n.toString().length(); }
        else if(value instanceof String text) { budget.chars+=jsonSize(text); }
        else if(value instanceof Map<?,?> map) {
            for(var entry:map.entrySet()) {
                budget.chars+=jsonSize(key(entry.getKey()))+4;
                data(entry.getValue(),budget,depth+1);
            }
        } else if(value instanceof List<?> list) { for(Object item:list)data(item,budget,depth+1); }
        else throw bad("输入输出仅允许 JSON 数据类型");
        if(budget.chars>262_144)throw bad("JSON 数据超过 256 KiB 转换预算");
    }
}
