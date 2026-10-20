package com.lingye.server.transform;

import com.lingye.server.RuleException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.*;
import java.util.*;
import java.util.function.Supplier;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;

/** Interprets an explicitly limited AST. No user bytecode, reflection or class loading. */
public final class BusinessGroovy {
  public record Context(
      Map<String, Object> request,
      Map<String, Object> params,
      List<Map<String, Object>> rows,
      String currentEnv,
      long deadlineNanos,
      Database database,
      GroovyResponseTransform.HttpInvoker http) {}

  public interface Database {
    List<Map<String, Object>> query(String sql, Map<String, Object> params);

    int update(String sql, Map<String, Object> params);

    List<Integer> batch(String sql, List<Map<String, Object>> rows);

    Object transaction(int propagation, int isolation, Supplier<Object> body);
  }

  private static final Set<String> IMPORTS =
      Set.of(
          "com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil",
          "groovy.json.JsonGenerator",
          "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate",
          "org.springframework.jdbc.datasource.DataSourceTransactionManager",
          "org.springframework.transaction.TransactionDefinition",
          "org.springframework.transaction.support.TransactionTemplate",
          "javax.sql.DataSource",
          "java.sql.Timestamp",
          "java.time.LocalDateTime",
          "java.time.format.DateTimeFormatter",
          "java.time.format.ResolverStyle");
  private static final Set<String> TYPES =
      Set.of(
          "Object",
          "String",
          "Map",
          "Map.Entry",
          "List",
          "ArrayList",
          "LinkedHashMap",
          "HashMap",
          "Number",
          "Integer",
          "Long",
          "Double",
          "BigDecimal",
          "Boolean",
          "int",
          "long",
          "double",
          "boolean",
          "void",
          "Exception",
          "RuntimeException",
          "IllegalArgumentException",
          "IllegalStateException",
          "System",
          "JsonGenerator",
          "JsonGenerator.Options",
          "OrchestrationContextUtil",
          "NamedParameterJdbcTemplate",
          "DataSourceTransactionManager",
          "TransactionDefinition",
          "TransactionTemplate",
          "DataSource",
          "Timestamp",
          "LocalDateTime",
          "DateTimeFormatter",
          "ResolverStyle",
          "java.sql.Statement");
  private static final Set<String> DENY =
      Set.of(
          "class",
          "metaClass",
          "classLoader",
          "binding",
          "super",
          "owner",
          "delegate",
          "thisObject",
          "getMetaClass",
          "invokeMethod",
          "evaluate",
          "executeQuery");
  private static final Set<String> CALLS =
      Set.of(
          "getContext",
          "getDataSource",
          "queryForList",
          "update",
          "batchUpdate",
          "setPropagationBehavior",
          "setIsolationLevel",
          "execute",
          "request",
          "disableUnicodeEscaping",
          "build",
          "toJson",
          "ofPattern",
          "withResolverStyle",
          "parse",
          "now",
          "format",
          "valueOf",
          "currentTimeMillis",
          "get",
          "put",
          "putAll",
          "containsKey",
          "entrySet",
          "getKey",
          "getValue",
          "values",
          "keySet",
          "size",
          "isEmpty",
          "add",
          "addAll",
          "toArray",
          "each",
          "collect",
          "findAll",
          "toString",
          "trim",
          "toLowerCase",
          "toUpperCase",
          "equalsIgnoreCase",
          "replaceAll",
          "replace",
          "startsWith",
          "endsWith",
          "contains",
          "substring",
          "intValue",
          "longValue",
          "doubleValue",
          "getMessage",
          "getClass",
          "getSimpleName");
  private static final Set<String> CONSTRUCTORS =
      Set.of(
          "LinkedHashMap",
          "HashMap",
          "ArrayList",
          "IllegalArgumentException",
          "IllegalStateException",
          "RuntimeException",
          "Exception",
          "Timestamp",
          "JsonGenerator.Options",
          "NamedParameterJdbcTemplate",
          "DataSourceTransactionManager",
          "TransactionTemplate");
  private static final Set<String> OPS =
      Set.of(
          "=",
          "+=",
          "-=",
          "*=",
          "/=",
          "[",
          "==",
          "!=",
          "<",
          ">",
          "<=",
          ">=",
          "&&",
          "||",
          "+",
          "-",
          "*",
          "/",
          "%",
          "instanceof");

  private BusinessGroovy() {}

  private static RuleException bad(String s) {
    return RuleException.bad("业务 Groovy：" + s, "responseScript");
  }

  public static boolean supports(String s) {
    return s != null
        && java.util.regex.Pattern.compile("(?m)^\\s*(?:import\\s|(?:public\\s+)?class\\s)")
            .matcher(s)
            .find();
  }

  public static void validate(String s) {
    parse(s);
  }

  public static boolean usesDatabase(String s) {
    return parse(s).database;
  }

  public static boolean usesHttp(String s) {
    return parse(s).http;
  }

  private static String simple(String n) {
    for (String p :
        List.of(
            "java.lang.",
            "java.util.",
            "java.time.format.",
            "java.time.",
            "java.sql.",
            "javax.sql.",
            "groovy.json.",
            "org.springframework.jdbc.core.namedparam.",
            "org.springframework.jdbc.datasource.",
            "org.springframework.transaction.support.",
            "org.springframework.transaction.",
            "com.iwhalecloud.bassc.lcdp.orchestration.engine.util."))
      if (n.startsWith(p) && !n.equals("java.sql.Statement")) return n.substring(p.length());
    return n;
  }

  private static void type(ClassNode t) {
    if (t == null) return;
    String n = simple(t.getName());
    if (t.isArray()) {
      type(t.getComponentType());
      return;
    }
    if (!TYPES.contains(n)) throw bad("不支持类型 " + n);
    if (t.getGenericsTypes() != null) for (GenericsType g : t.getGenericsTypes()) type(g.getType());
  }

  private static void name(String n) {
    if (n == null || DENY.contains(n) || n.length() > 256) throw bad("禁止成员 " + n);
  }

  private static final class Program {
    ModuleNode module;
    ClassNode clazz;
    Map<String, MethodNode> methods = new LinkedHashMap<>();
    boolean database, http;
    int nodes;
    Set<String> exceptions = new HashSet<>();

    void tick(int d) {
      if (++nodes > 20000 || d > 80) throw bad("语法过于复杂");
    }

    void stmt(Statement s, int d) {
      tick(d);
      if (s == null || s instanceof EmptyStatement) return;
      if (s instanceof BlockStatement x) {
        for (Statement a : x.getStatements()) stmt(a, d + 1);
      } else if (s instanceof ExpressionStatement x) expr(x.getExpression(), d + 1);
      else if (s instanceof ReturnStatement x) expr(x.getExpression(), d + 1);
      else if (s instanceof IfStatement x) {
        expr(x.getBooleanExpression(), d + 1);
        stmt(x.getIfBlock(), d + 1);
        stmt(x.getElseBlock(), d + 1);
      } else if (s instanceof ForStatement x) {
        type(x.getVariableType());
        expr(x.getCollectionExpression(), d + 1);
        stmt(x.getLoopBlock(), d + 1);
      } else if (s instanceof WhileStatement x) {
        expr(x.getBooleanExpression(), d + 1);
        stmt(x.getLoopBlock(), d + 1);
      } else if (s instanceof ThrowStatement x) expr(x.getExpression(), d + 1);
      else if (s instanceof TryCatchStatement x) {
        if (!x.getResourceStatements().isEmpty()) throw bad("不支持资源块");
        stmt(x.getTryStatement(), d + 1);
        for (CatchStatement c : x.getCatchStatements()) {
          type(c.getExceptionType());
          exceptions.add(c.getVariable().getName());
          stmt(c.getCode(), d + 1);
        }
        stmt(x.getFinallyStatement(), d + 1);
      } else if (!(s instanceof BreakStatement) && !(s instanceof ContinueStatement))
        throw bad("不支持语句 " + s.getClass().getSimpleName());
    }

    void expr(Expression e, int d) {
      tick(d);
      if (e == null || e instanceof EmptyExpression) return;
      if (!e.getAnnotations().isEmpty()) throw bad("禁止表达式注解");
      if (e instanceof ConstantExpression c) {
        if (c.getValue() instanceof Number) num(c.getValue());
        if (c.getValue() != null
            && !(c.getValue() instanceof String
                || c.getValue() instanceof Number
                || c.getValue() instanceof Boolean)) throw bad("常量不支持");
      } else if (e instanceof VariableExpression v) {
        name(v.getName());
        type(v.getOriginType());
      } else if (e instanceof ClassExpression x) type(x.getType());
      else if (e instanceof BinaryExpression x) {
        if (!OPS.contains(x.getOperation().getText()))
          throw bad("不支持运算 " + x.getOperation().getText());
        expr(x.getLeftExpression(), d + 1);
        expr(x.getRightExpression(), d + 1);
      } else if (e instanceof PropertyExpression x) {
        if (x instanceof AttributeExpression
            || x.isSpreadSafe()
            || !(x.getProperty() instanceof ConstantExpression)) throw bad("只支持固定字段");
        name(x.getPropertyAsString());
        expr(x.getObjectExpression(), d + 1);
      } else if (e instanceof MethodCallExpression x) {
        String n = x.getMethodAsString();
        name(n);
        if (n.equals("getClass")
            && !(x.getObjectExpression() instanceof VariableExpression v
                && exceptions.contains(v.getName()))) throw bad("getClass 仅支持异常名称兼容句柄");
        if (x.isSpreadSafe() || (!CALLS.contains(n) && !methods.containsKey(n)))
          throw bad("不支持方法 " + n);
        if (!(x.getArguments() instanceof TupleExpression args)) throw bad("调用参数不支持");
        int count = args.getExpressions().size();
        if (x.isImplicitThis()) {
          MethodNode method = methods.get(n);
          if (method == null || method.getParameters().length != count) throw bad("方法参数不匹配 " + n);
        } else validateArity(n, count);
        if (n.equals("request")) http = true;
        if (Set.of("getDataSource", "queryForList", "update", "batchUpdate").contains(n))
          database = true;
        expr(x.getObjectExpression(), d + 1);
        expr(x.getArguments(), d + 1);
      } else if (e instanceof ConstructorCallExpression x) {
        type(x.getType());
        if (!CONSTRUCTORS.contains(simple(x.getType().getName())))
          throw bad("构造不支持 " + x.getType().getName());
        if (x.isSpecialCall()) throw bad("不支持构造继承");
        if (!(x.getArguments() instanceof TupleExpression args)) throw bad("构造参数不支持");
        String construct = simple(x.getType().getName());
        int count = args.getExpressions().size();
        if (construct.equals("JsonGenerator.Options")
            ? count != 0
            : Set.of(
                        "Timestamp",
                        "NamedParameterJdbcTemplate",
                        "DataSourceTransactionManager",
                        "TransactionTemplate")
                    .contains(construct)
                ? count != 1
                : count > 1) throw bad("构造参数不匹配 " + construct);
        expr(x.getArguments(), d + 1);
        if (simple(x.getType().getName()).equals("NamedParameterJdbcTemplate")) database = true;
      } else if (e instanceof CastExpression x) {
        type(x.getType());
        expr(x.getExpression(), d + 1);
      } else if (e instanceof MapExpression x) {
        for (MapEntryExpression m : x.getMapEntryExpressions()) {
          expr(m.getKeyExpression(), d + 1);
          expr(m.getValueExpression(), d + 1);
        }
      } else if (e instanceof ListExpression x) {
        for (Expression v : x.getExpressions()) expr(v, d + 1);
      } else if (e instanceof TupleExpression x) {
        for (Expression v : x.getExpressions()) expr(v, d + 1);
      } else if (e instanceof ClosureListExpression x) {
        for (Expression v : x.getExpressions()) expr(v, d + 1);
      } else if (e instanceof ArrayExpression x) {
        type(x.getElementType());
        if (x.getSizeExpression().size() > 1) throw bad("仅支持一维数组");
        for (Expression v : x.getExpressions()) expr(v, d + 1);
        for (Expression v : x.getSizeExpression()) expr(v, d + 1);
      } else if (e instanceof GStringExpression x) {
        for (Expression v : x.getValues()) expr(v, d + 1);
      } else if (e instanceof BooleanExpression x) expr(x.getExpression(), d + 1);
      else if (e instanceof TernaryExpression x) {
        expr(x.getBooleanExpression(), d + 1);
        expr(x.getTrueExpression(), d + 1);
        expr(x.getFalseExpression(), d + 1);
      } else if (e instanceof PrefixExpression x) {
        if (!Set.of("++", "--").contains(x.getOperation().getText())) throw bad("不支持前缀");
        expr(x.getExpression(), d + 1);
      } else if (e instanceof PostfixExpression x) {
        if (!Set.of("++", "--").contains(x.getOperation().getText())) throw bad("不支持后缀");
        expr(x.getExpression(), d + 1);
      } else if (e instanceof UnaryMinusExpression x) expr(x.getExpression(), d + 1);
      else if (e instanceof UnaryPlusExpression x) expr(x.getExpression(), d + 1);
      else if (e instanceof ClosureExpression x) {
        if (x.getParameters() != null)
          for (Parameter p : x.getParameters()) {
            name(p.getName());
            type(p.getType());
          }
        stmt(x.getCode(), d + 1);
      } else throw bad("不支持表达式 " + e.getClass().getSimpleName());
    }
  }

  private static Program parse(String s) {
    if (s == null || s.isBlank() || s.length() > 65536) throw bad("脚本必须为 1 至 65536 字符");
    // Conversion only: no semantic analysis, annotation transforms, compilation or execution.
    try {
      SourceUnit u = SourceUnit.create("Business.groovy", s);
      u.parse();
      u.completePhase();
      u.nextPhase();
      u.convert();
      Program p = new Program();
      p.module = u.getAST();
      if (p.module.getPackage() != null
          || !p.module.getStarImports().isEmpty()
          || !p.module.getStaticImports().isEmpty()
          || !p.module.getStaticStarImports().isEmpty()) throw bad("禁止包、星号和静态导入");
      for (ImportNode i : p.module.getImports())
        if (!IMPORTS.contains(i.getClassName())
            || !i.getAnnotations().isEmpty()
            || !i.getAlias().equals(simple(i.getClassName())))
          throw bad("导入不支持 " + i.getClassName());
      for (ClassNode c : p.module.getClasses()) {
        if (!c.getAnnotations().isEmpty()) throw bad("禁止注解");
        if (!c.isScript()) {
          if (p.clazz != null
              || !c.getSuperClass().getName().equals("java.lang.Object")
              || c.getInterfaces().length > 0
              || !c.getDeclaredConstructors().isEmpty()) throw bad("仅支持单一无继承业务类");
          p.clazz = c;
        }
      }
      List<MethodNode> methods = p.clazz == null ? p.module.getMethods() : p.clazz.getMethods();
      for (MethodNode m : methods) {
        name(m.getName());
        if (!m.getAnnotations().isEmpty()
            || m.isAbstract()
            || p.methods.putIfAbsent(m.getName(), m) != null) throw bad("禁止注解、抽象或重载方法");
        type(m.getReturnType());
        for (Parameter a : m.getParameters()) {
          name(a.getName());
          type(a.getType());
          if (!a.getAnnotations().isEmpty()) throw bad("禁止参数注解");
          if (simple(a.getType().getName()).equals("Exception")) p.exceptions.add(a.getName());
          if (a.hasInitialExpression()) throw bad("不支持默认参数");
        }
      }
      for (MethodNode m : methods) p.stmt(m.getCode(), 0);
      if (p.clazz != null) {
        MethodNode entry = p.methods.get("invoke");
        if (entry == null
            || entry.getParameters().length != 2
            || !simple(entry.getParameters()[0].getType().getName()).equals("Map")
            || !simple(entry.getParameters()[1].getType().getName()).equals("String"))
          throw bad("业务类需要 invoke(Map params, String currentEnv)");
        for (FieldNode f : p.clazz.getFields()) {
          name(f.getName());
          type(f.getType());
          if (!f.getAnnotations().isEmpty()) throw bad("禁止注解");
          p.expr(f.getInitialExpression(), 0);
        }
      }
      p.stmt(p.module.getStatementBlock(), 0);
      return p;
    } catch (RuleException e) {
      throw e;
    } catch (Exception | StackOverflowError e) {
      throw bad("脚本语法无效或不在支持范围内");
    }
  }

  private static final class Scope {
    final Scope parent;
    final Map<String, Object> vars = new LinkedHashMap<>();

    Scope(Scope p) {
      parent = p;
    }

    Object get(String n) {
      return vars.containsKey(n) ? vars.get(n) : parent == null ? new Type(n) : parent.get(n);
    }

    void set(String n, Object v) {
      if (vars.containsKey(n) || parent == null) vars.put(n, v);
      else parent.set(n, v);
    }
  }

  private record Type(String name) {}

  private record ExceptionName(String name) {}

  private record Closure(ClosureExpression expr, Scope scope) {}

  private record Returned(Object value) {}

  private enum Flow {
    BREAK,
    CONTINUE
  }

  private enum Handle {
    CONTEXT,
    SOURCE,
    JDBC,
    MANAGER,
    JSON_OPTIONS,
    JSON,
    HTTP
  }

  private static final class Tx {
    int propagation = 0, isolation = -1;
  }

  private static final class Engine {
    final Program p;
    final Context c;
    final Scope fields = new Scope(null);
    int operations = 200000;
    long until;
    int chars;

    Engine(Program p, Context c) {
      this.p = p;
      this.c = c;
      until =
          c.deadlineNanos() == Long.MAX_VALUE
              ? System.nanoTime() + 2_000_000_000L
              : c.deadlineNanos();
    }

    void tick(int d) {
      if (--operations < 0 || d > 80 || System.nanoTime() > until) throw bad("操作次数、递归或执行时间超过限制");
    }

    Object bound(Object v, int d) {
      tick(d);
      if (d > 24) throw bad("数据嵌套超过限制");
      chars += 8;
      if (v instanceof String s) chars += s.length() * 3;
      else if (v instanceof Number) {
        BigDecimal number = num(v);
        chars += number.toString().length();
      } else if (v instanceof Map<?, ?> m) {
        if (m.size() > 10000) throw bad("集合过大");
        for (var e : m.entrySet()) {
          bound(e.getKey(), d + 1);
          bound(e.getValue(), d + 1);
        }
      } else if (v instanceof Collection<?> l) {
        if (l.size() > 10000) throw bad("集合过大");
        for (Object x : l) bound(x, d + 1);
      } else if (v != null
          && !(v instanceof Number || v instanceof Boolean || v instanceof Timestamp))
        throw bad("不支持输出类型");
      if (chars > 1048576) throw bad("数据超过 1 MiB 限制");
      return v;
    }

    Object check(Object v) {
      chars = 0;
      return bound(v, 0);
    }

    Object callOwn(String n, List<Object> args, int d) {
      tick(d);
      MethodNode m = p.methods.get(n);
      if (m == null || m.getParameters().length != args.size()) throw bad("方法参数不匹配 " + n);
      Scope s = new Scope(fields);
      for (int i = 0; i < args.size(); i++) s.vars.put(m.getParameters()[i].getName(), args.get(i));
      return unwrap(run(m.getCode(), s, d + 1));
    }

    Object invoke(Closure cl, List<Object> a, int d) {
      Scope s = new Scope(cl.scope);
      Parameter[] pp = cl.expr.getParameters();
      if (pp == null || pp.length == 0) s.vars.put("it", a.isEmpty() ? null : a.getFirst());
      else
        for (int i = 0; i < pp.length; i++)
          s.vars.put(pp[i].getName(), i < a.size() ? a.get(i) : null);
      return unwrap(run(cl.expr.getCode(), s, d + 1));
    }

    Object run(Statement st, Scope s, int d) {
      tick(d);
      if (st == null || st instanceof EmptyStatement) return null;
      if (st instanceof BlockStatement x) {
        Object v = null;
        for (Statement a : x.getStatements()) {
          v = run(a, s, d + 1);
          if (v instanceof Returned || v instanceof Flow) return v;
        }
        return v;
      }
      if (st instanceof ReturnStatement x) return new Returned(eval(x.getExpression(), s, d + 1));
      if (st instanceof ExpressionStatement x) return eval(x.getExpression(), s, d + 1);
      if (st instanceof IfStatement x)
        return run(
            truth(eval(x.getBooleanExpression(), s, d + 1)) ? x.getIfBlock() : x.getElseBlock(),
            new Scope(s),
            d + 1);
      if (st instanceof BreakStatement) return Flow.BREAK;
      if (st instanceof ContinueStatement) return Flow.CONTINUE;
      if (st instanceof WhileStatement x) {
        while (truth(eval(x.getBooleanExpression(), s, d + 1))) {
          tick(d);
          Object r = run(x.getLoopBlock(), new Scope(s), d + 1);
          if (r instanceof Returned) return r;
          if (r == Flow.BREAK) break;
        }
        return null;
      }
      if (st instanceof ForStatement x) {
        Scope loop = new Scope(s);
        if (x.getCollectionExpression() instanceof ClosureListExpression list) {
          List<Expression> es = list.getExpressions();
          eval(es.get(0), loop, d + 1);
          while (truth(eval(es.get(1), loop, d + 1))) {
            tick(d);
            Object r = run(x.getLoopBlock(), new Scope(loop), d + 1);
            if (r instanceof Returned) return r;
            if (r == Flow.BREAK) break;
            eval(es.get(2), loop, d + 1);
          }
        } else {
          Object col = eval(x.getCollectionExpression(), s, d + 1);
          for (Object a : iterable(col)) {
            tick(d);
            loop.vars.put(x.getVariable().getName(), a);
            Object r = run(x.getLoopBlock(), loop, d + 1);
            if (r instanceof Returned) return r;
            if (r == Flow.BREAK) break;
          }
        }
        return null;
      }
      if (st instanceof ThrowStatement x) {
        Object v = eval(x.getExpression(), s, d + 1);
        if (v instanceof RuntimeException e) throw e;
        throw bad("仅允许抛出受控异常");
      }
      if (st instanceof TryCatchStatement x) {
        Object result = null;
        RuntimeException pending = null;
        try {
          try {
            result = run(x.getTryStatement(), new Scope(s), d + 1);
          } catch (RuntimeException error) {
            rethrowFatal(error);
            boolean caught = false;
            for (CatchStatement a : x.getCatchStatements()) {
              String t = simple(a.getExceptionType().getName());
              if (t.equals("Exception")
                  || t.equals("RuntimeException")
                  || t.equals(error.getClass().getSimpleName())) {
                Scope inner = new Scope(s);
                inner.vars.put(a.getVariable().getName(), error);
                result = run(a.getCode(), inner, d + 1);
                caught = true;
                break;
              }
            }
            if (!caught) throw error;
          }
        } catch (RuntimeException error) {
          rethrowFatal(error);
          pending = error;
        }
        // Fatal policy/budget faults deliberately skip user finally blocks.
        Object fin = run(x.getFinallyStatement(), s, d + 1);
        if (fin instanceof Returned || fin instanceof Flow) return fin;
        if (pending != null) throw pending;
        return result;
      }
      throw bad("不支持语句");
    }

    List<Object> arguments(Expression ex, Scope s, int d) {
      if (!(ex instanceof TupleExpression t)) throw bad("参数不支持");
      List<Object> a = new ArrayList<>();
      for (Expression e : t.getExpressions()) a.add(eval(e, s, d + 1));
      return a;
    }

    Object eval(Expression e, Scope s, int d) {
      tick(d);
      if (e == null || e instanceof EmptyExpression) return null;
      if (e instanceof ConstantExpression x) return x.getValue();
      if (e instanceof VariableExpression x)
        return x.getName().equals("this") ? this : s.get(x.getName());
      if (e instanceof ClassExpression x) return new Type(simple(x.getType().getName()));
      if (e instanceof DeclarationExpression x) {
        Object v = eval(x.getRightExpression(), s, d + 1);
        s.vars.put(((VariableExpression) x.getLeftExpression()).getName(), v);
        return v;
      }
      if (e instanceof BinaryExpression x) {
        String op = x.getOperation().getText();
        if (op.equals("=")) {
          Object v = eval(x.getRightExpression(), s, d + 1);
          assign(x.getLeftExpression(), v, s, d + 1);
          return v;
        }
        Object a = eval(x.getLeftExpression(), s, d + 1);
        if (op.equals("&&") && !truth(a)) return false;
        if (op.equals("||") && truth(a)) return true;
        Object b = eval(x.getRightExpression(), s, d + 1);
        if (op.endsWith("=") && Set.of("+=", "-=", "*=", "/=").contains(op)) {
          Object v = checkScalar(binary(op.substring(0, 1), a, b));
          assign(x.getLeftExpression(), v, s, d + 1);
          return v;
        }
        return checkScalar(binary(op, a, b));
      }
      if (e instanceof PropertyExpression x) {
        String path = x.getText();
        if (path.equals("java.sql.Statement.SUCCESS_NO_INFO")) return -2;
        return property(
            eval(x.getObjectExpression(), s, d + 1), x.getPropertyAsString(), x.isSafe());
      }
      if (e instanceof NotExpression x) return !truth(eval(x.getExpression(), s, d + 1));
      if (e instanceof BooleanExpression x) return eval(x.getExpression(), s, d + 1);
      if (e instanceof ElvisOperatorExpression x) {
        Object v = eval(x.getTrueExpression(), s, d + 1);
        return truth(v) ? v : eval(x.getFalseExpression(), s, d + 1);
      }
      if (e instanceof TernaryExpression x)
        return eval(
            truth(eval(x.getBooleanExpression(), s, d + 1))
                ? x.getTrueExpression()
                : x.getFalseExpression(),
            s,
            d + 1);
      if (e instanceof CastExpression x)
        return cast(simple(x.getType().getName()), eval(x.getExpression(), s, d + 1));
      if (e instanceof MapExpression x) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (MapEntryExpression a : x.getMapEntryExpressions())
          m.put(key(eval(a.getKeyExpression(), s, d + 1)), eval(a.getValueExpression(), s, d + 1));
        return m;
      }
      if (e instanceof ListExpression x) {
        List<Object> l = new ArrayList<>();
        for (Expression a : x.getExpressions()) l.add(eval(a, s, d + 1));
        return l;
      }
      if (e instanceof ArrayExpression x) {
        List<Object> l = new ArrayList<>();
        if (!x.getSizeExpression().isEmpty()) {
          int n = num(eval(x.getSizeExpression().getFirst(), s, d + 1)).intValueExact();
          if (n < 0 || n > 10000) throw bad("数组过大");
          Object initial =
              switch (x.getElementType().getName()) {
                case "int", "long", "double" -> 0;
                case "boolean" -> false;
                default -> null;
              };
          for (int i = 0; i < n; i++) {
            tick(d);
            l.add(initial);
          }
        } else for (Expression a : x.getExpressions()) l.add(eval(a, s, d + 1));
        return l;
      }
      if (e instanceof GStringExpression x) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < x.getStrings().size(); i++) {
          b.append(x.getStrings().get(i).getValue());
          if (i < x.getValues().size()) b.append(text(eval(x.getValues().get(i), s, d + 1)));
          if (b.length() > 262144) throw bad("文本过大");
        }
        return b.toString();
      }
      if (e instanceof ClosureExpression x) return new Closure(x, s);
      if (e instanceof PrefixExpression x) {
        Object v =
            binary(
                x.getOperation().getText().equals("++") ? "+" : "-",
                eval(x.getExpression(), s, d + 1),
                1);
        assign(x.getExpression(), v, s, d + 1);
        return v;
      }
      if (e instanceof PostfixExpression x) {
        Object old = eval(x.getExpression(), s, d + 1);
        assign(
            x.getExpression(),
            binary(x.getOperation().getText().equals("++") ? "+" : "-", old, 1),
            s,
            d + 1);
        return old;
      }
      if (e instanceof UnaryMinusExpression x)
        return numeric(num(eval(x.getExpression(), s, d + 1)).negate());
      if (e instanceof UnaryPlusExpression x) return eval(x.getExpression(), s, d + 1);
      if (e instanceof ConstructorCallExpression x)
        return construct(simple(x.getType().getName()), arguments(x.getArguments(), s, d + 1));
      if (e instanceof MethodCallExpression x) {
        List<Object> a = arguments(x.getArguments(), s, d + 1);
        if (x.isImplicitThis()) return callOwn(x.getMethodAsString(), a, d + 1);
        Object target = eval(x.getObjectExpression(), s, d + 1);
        if (target == null && x.isSafe()) return null;
        return call(target, x.getMethodAsString(), a, d + 1);
      }
      throw bad("不支持表达式");
    }

    Object checkScalar(Object v) {
      if (v instanceof String str && str.length() > 262144) throw bad("文本过大");
      return v;
    }

    @SuppressWarnings("unchecked")
    void assign(Expression e, Object v, Scope s, int d) {
      if (e instanceof VariableExpression x) {
        s.set(x.getName(), v);
        return;
      }
      if (e instanceof PropertyExpression x) {
        Object target = eval(x.getObjectExpression(), s, d + 1);
        if (target instanceof Map m) {
          m.put(key(x.getPropertyAsString()), v);
          return;
        }
      }
      if (e instanceof BinaryExpression x && x.getOperation().getText().equals("[")) {
        Object t = eval(x.getLeftExpression(), s, d + 1),
            i = eval(x.getRightExpression(), s, d + 1);
        if (t instanceof Map m) {
          m.put(key(i), v);
          return;
        }
        if (t instanceof List l) {
          l.set(num(i).intValueExact(), v);
          return;
        }
      }
      throw bad("赋值目标不支持");
    }

    Object construct(String n, List<Object> a) {
      return switch (n) {
        case "LinkedHashMap", "HashMap" ->
            a.isEmpty() ? new LinkedHashMap<>() : new LinkedHashMap<>(map(a.getFirst()));
        case "ArrayList" ->
            a.isEmpty() ? new ArrayList<>() : new ArrayList<>(iterable(a.getFirst()));
        case "IllegalArgumentException" ->
            new IllegalArgumentException(a.isEmpty() ? null : text(a.getFirst()));
        case "IllegalStateException", "RuntimeException", "Exception" ->
            new IllegalStateException(a.isEmpty() ? null : text(a.getFirst()));
        case "Timestamp" -> new Timestamp(num(one(a)).longValueExact());
        case "JsonGenerator.Options" -> {
          arity(a, 0);
          yield Handle.JSON_OPTIONS;
        }
        case "NamedParameterJdbcTemplate" -> {
          if (one(a) != Handle.SOURCE) throw bad("JDBC 需要受控数据源");
          yield Handle.JDBC;
        }
        case "DataSourceTransactionManager" -> {
          if (one(a) != Handle.SOURCE) throw bad("事务需要受控数据源");
          yield Handle.MANAGER;
        }
        case "TransactionTemplate" -> {
          if (one(a) != Handle.MANAGER) throw bad("事务管理器不支持");
          yield new Tx();
        }
        default -> throw bad("构造不支持 " + n);
      };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    Object call(Object t, String n, List<Object> a, int d) {
      tick(d);
      if (t == this) return callOwn(n, a, d + 1);
      if (t instanceof Type ty) {
        String type = ty.name;
        if (type.equals("System") && n.equals("currentTimeMillis")) {
          arity(a, 0);
          return System.currentTimeMillis();
        }
        if (type.equals("OrchestrationContextUtil") && n.equals("getContext")) {
          arity(a, 0);
          return Handle.CONTEXT;
        }
        if (type.equals("LocalDateTime")) {
          if (n.equals("now")) {
            arity(a, 0);
            return LocalDateTime.now();
          }
          if (n.equals("parse"))
            return a.size() == 1
                ? LocalDateTime.parse(text(a.getFirst()))
                : LocalDateTime.parse(text(a.getFirst()), (DateTimeFormatter) a.get(1));
        }
        if (type.equals("DateTimeFormatter") && n.equals("ofPattern"))
          return DateTimeFormatter.ofPattern(text(one(a)));
        if (n.equals("valueOf")) {
          Object v = one(a);
          return switch (type) {
            case "String" -> {
              check(v);
              yield String.valueOf(v);
            }
            case "Integer" -> Integer.valueOf(text(v));
            case "Long" -> Long.valueOf(text(v));
            case "Timestamp" ->
                v instanceof LocalDateTime dt ? Timestamp.valueOf(dt) : Timestamp.valueOf(text(v));
            default -> throw bad("静态调用不支持");
          };
        }
        throw bad("静态调用不支持 " + type + "." + n);
      }
      if (t == Handle.CONTEXT && n.equals("getDataSource")) {
        if (!"default".equals(one(a))) throw bad("仅支持 default 数据源");
        if (c.database() == null) throw bad("未绑定业务数据源");
        return Handle.SOURCE;
      }
      if (t == Handle.JDBC) {
        arity(a, 2);
        String sql = text(a.getFirst());
        check(a.get(1));
        Object out =
            switch (n) {
              case "queryForList" -> c.database().query(sql, map(a.get(1)));
              case "update" -> c.database().update(sql, map(a.get(1)));
              case "batchUpdate" ->
                  c.database().batch(sql, (List<Map<String, Object>>) (List) iterable(a.get(1)));
              default -> throw bad("JDBC 方法不支持");
            };
        tick(d);
        return copy(check(out));
      }
      if (t instanceof Tx tx) {
        if (n.equals("setPropagationBehavior")) {
          tx.propagation = num(one(a)).intValueExact();
          return null;
        }
        if (n.equals("setIsolationLevel")) {
          tx.isolation = num(one(a)).intValueExact();
          return null;
        }
        if (n.equals("execute")) {
          Closure cl = closure(one(a));
          Object r =
              c.database()
                  .transaction(
                      tx.propagation,
                      tx.isolation,
                      () -> invoke(cl, Collections.singletonList(null), d + 1));
          tick(d);
          return r;
        }
      }
      if (t == Handle.HTTP && n.equals("request")) {
        if (c.http() == null) throw bad("未启用 HTTP");
        Map<String, Object> opts = map(one(a));
        check(opts);
        Object out = c.http().request(opts);
        tick(d);
        return check(out);
      }
      if (t == Handle.JSON_OPTIONS) {
        arity(a, 0);
        if (n.equals("disableUnicodeEscaping")) return t;
        if (n.equals("build")) return Handle.JSON;
      }
      if (t == Handle.JSON && n.equals("toJson")) {
        Object v = one(a);
        check(v);
        return new tools.jackson.databind.ObjectMapper().writeValueAsString(v);
      }
      if (t instanceof DateTimeFormatter f && n.equals("withResolverStyle"))
        return f.withResolverStyle((ResolverStyle) one(a));
      if (t instanceof LocalDateTime dt && n.equals("format"))
        return dt.format((DateTimeFormatter) one(a));
      if (t instanceof RuntimeException error && n.equals("getClass")) {
        arity(a, 0);
        return new ExceptionName(error.getClass().getSimpleName());
      }
      if (t instanceof ExceptionName error && n.equals("getSimpleName")) {
        arity(a, 0);
        return error.name();
      }
      if (t instanceof RuntimeException error && n.equals("getMessage")) {
        arity(a, 0);
        return error.getMessage();
      }
      if (n.equals("toString")) {
        arity(a, 0);
        check(t);
        return String.valueOf(t);
      }
      if (t instanceof Number number) {
        arity(a, 0);
        return switch (n) {
          case "intValue" -> number.intValue();
          case "longValue" -> number.longValue();
          case "doubleValue" -> number.doubleValue();
          default -> throw bad("数字方法不支持");
        };
      }
      if (t instanceof Map.Entry entry) {
        arity(a, 0);
        if (n.equals("getKey")) return entry.getKey();
        if (n.equals("getValue")) return entry.getValue();
      }
      if (t instanceof Map m) {
        switch (n) {
          case "get":
            return m.get(key(one(a)));
          case "put":
            arity(a, 2);
            Object old = m.put(key(a.getFirst()), a.get(1));
            check(m);
            return old;
          case "containsKey":
            return m.containsKey(key(one(a)));
          case "putAll":
            m.putAll(map(one(a)));
            check(m);
            return null;
          case "entrySet":
            arity(a, 0);
            return new ArrayList<>(m.entrySet());
          case "values":
            arity(a, 0);
            return new ArrayList<>(m.values());
          case "keySet":
            arity(a, 0);
            return new ArrayList<>(m.keySet());
        }
      }
      if (n.equals("size") || n.equals("isEmpty")) {
        arity(a, 0);
        int size =
            t instanceof Map m
                ? m.size()
                : t instanceof Collection l ? l.size() : t instanceof String s ? s.length() : -1;
        if (size < 0) throw bad("集合方法对象无效");
        return n.equals("size") ? size : size == 0;
      }
      if (t instanceof List list) {
        switch (n) {
          case "get":
            return list.get(num(one(a)).intValueExact());
          case "add":
            list.add(one(a));
            check(list);
            return true;
          case "addAll":
            list.addAll(iterable(one(a)));
            check(list);
            return true;
          case "toArray":
            if (a.size() > 1) throw bad("参数不匹配");
            return new ArrayList<>(list);
        }
      }
      if (Set.of("each", "collect", "findAll").contains(n)) {
        Closure cl = closure(one(a));
        List<Object> out = new ArrayList<>();
        for (Object v : iterable(t)) {
          tick(d);
          Object r = invoke(cl, Collections.singletonList(v), d + 1);
          if (n.equals("collect")) out.add(r);
          if (n.equals("findAll") && truth(r)) out.add(v);
        }
        return n.equals("each") ? t : check(out);
      }
      if (t instanceof String str) {
        Object out =
            switch (n) {
              case "trim" -> {
                arity(a, 0);
                yield str.trim();
              }
              case "toLowerCase" -> {
                arity(a, 0);
                yield str.toLowerCase(Locale.ROOT);
              }
              case "toUpperCase" -> {
                arity(a, 0);
                yield str.toUpperCase(Locale.ROOT);
              }
              case "equalsIgnoreCase" -> str.equalsIgnoreCase(text(one(a)));
              case "contains" -> str.contains(text(one(a)));
              case "startsWith" -> str.startsWith(text(one(a)));
              case "endsWith" -> str.endsWith(text(one(a)));
              case "replace" -> {
                arity(a, 2);
                String from = text(a.get(0)), to = text(a.get(1));
                long occurrences = from.isEmpty() ? str.length() + 1L : 0;
                if (!from.isEmpty())
                  for (int index = 0;
                      (index = str.indexOf(from, index)) >= 0;
                      index += from.length()) {
                    tick(d);
                    occurrences++;
                  }
                if (str.length() + occurrences * (to.length() - (long) from.length()) > 262144)
                  throw bad("替换文本过大");
                yield str.replace(from, to);
              }
              case "replaceAll" -> {
                arity(a, 2);
                if (!"\\s".equals(a.getFirst())) throw bad("replaceAll 仅支持空白字符模式 \\s");
                String to = text(a.get(1));
                long count = str.chars().filter(ch -> ch == 32 || ch >= 9 && ch <= 13).count();
                if (str.length() + count * (to.length() - 1L) > 262144) throw bad("替换文本过大");
                yield str.replaceAll("\\s", java.util.regex.Matcher.quoteReplacement(to));
              }
              case "substring" ->
                  a.size() == 1
                      ? str.substring(num(a.getFirst()).intValueExact())
                      : str.substring(
                          num(a.getFirst()).intValueExact(), num(a.get(1)).intValueExact());
              default -> throw bad("字符串方法不支持 " + n);
            };
        return checkScalar(out);
      }
      throw bad("受控对象不支持方法 " + n);
    }
  }

  public static Object evaluate(String script, Context context) {
    Program p = parse(script);
    Engine e = new Engine(p, context);
    e.check(context.request());
    e.check(context.params());
    e.check(context.rows());
    e.fields.vars.put("request", copy(context.request()));
    e.fields.vars.put("params", copy(context.params()));
    e.fields.vars.put("rows", copy(context.rows()));
    e.fields.vars.put("http", Handle.HTTP);
    Object out;
    if (p.clazz != null) {
      for (FieldNode f : p.clazz.getFields()) e.fields.vars.put(f.getName(), null);
      for (FieldNode f : p.clazz.getFields())
        if (f.getInitialExpression() != null)
          e.fields.vars.put(f.getName(), e.eval(f.getInitialExpression(), e.fields, 0));
      Object body =
          "GET".equalsIgnoreCase(String.valueOf(context.request().get("method")))
              ? context.request().get("query")
              : context.request().getOrDefault("body", context.request().get("query"));
      out =
          e.callOwn(
              "invoke",
              Arrays.asList(copy(body == null ? Map.of() : body), context.currentEnv()),
              0);
    } else out = unwrap(e.run(p.module.getStatementBlock(), e.fields, 0));
    if (out != null && !(out instanceof Map || out instanceof List)) throw bad("返回值必须为对象、数组或 null");
    return e.check(out);
  }

  private static Object copy(Object v) {
    if (v instanceof Map<?, ?> m) {
      Map<String, Object> out = new LinkedHashMap<>();
      m.forEach((k, x) -> out.put(key(k), copy(x)));
      return out;
    }
    if (v instanceof List<?> l) {
      List<Object> out = new ArrayList<>();
      for (Object x : l) out.add(copy(x));
      return out;
    }
    return v;
  }

  private static void validateArity(String method, int count) {
    boolean valid =
        switch (method) {
          case "parse", "substring" -> count == 1 || count == 2;
          case "toArray" -> count == 0 || count == 1;
          case "put", "replace", "replaceAll", "queryForList", "update", "batchUpdate" ->
              count == 2;
          case "getContext",
                  "disableUnicodeEscaping",
                  "build",
                  "now",
                  "currentTimeMillis",
                  "entrySet",
                  "getKey",
                  "getValue",
                  "values",
                  "keySet",
                  "size",
                  "isEmpty",
                  "toString",
                  "trim",
                  "toLowerCase",
                  "toUpperCase",
                  "intValue",
                  "longValue",
                  "doubleValue",
                  "getMessage",
                  "getClass",
                  "getSimpleName" ->
              count == 0;
          default -> count == 1;
        };
    if (!valid) throw bad("方法参数数量不匹配 " + method);
  }

  private static void rethrowFatal(RuntimeException error) {
    if (error instanceof RuleException
        || error instanceof com.lingye.server.sql.SqlFault fault
            && fault.kind != com.lingye.server.sql.SqlFault.Kind.STATEMENT) throw error;
  }

  private static Object unwrap(Object v) {
    return v instanceof Returned r ? r.value : v;
  }

  private static String key(Object v) {
    if (!(v instanceof String s)) throw bad("Map 键需要字符串");
    name(s);
    return s;
  }

  private static String text(Object v) {
    if (v instanceof Map
        || v instanceof Collection
        || v instanceof ExceptionName
        || v instanceof Type
        || v instanceof Handle
        || v instanceof Closure
        || v instanceof Engine
        || v instanceof Tx) throw bad("句柄不能转换为文本");
    return String.valueOf(v);
  }

  private static BigDecimal num(Object v) {
    if (!(v instanceof Number)) throw bad("需要数字");
    BigDecimal number = v instanceof BigDecimal decimal ? decimal : new BigDecimal(v.toString());
    boundedNumber(number);
    return number;
  }

  private static void boundedNumber(BigDecimal value) {
    // Precision alone does not constrain work: 1e100000000 has precision 1.
    // Bound both operands before BigDecimal aligns scales or allocates arithmetic results.
    if (value.precision() > 1000 || Math.abs((long) value.scale()) > 1000) throw bad("数字精度或指数超过限制");
  }

  private static Object numeric(BigDecimal v) {
    boundedNumber(v);
    try {
      return v.intValueExact();
    } catch (ArithmeticException ignored) {
    }
    try {
      return v.longValueExact();
    } catch (ArithmeticException ignored) {
    }
    return v;
  }

  private static boolean truth(Object v) {
    return v != null
        && (!(v instanceof Boolean b) || b)
        && (!(v instanceof Number n) || num(n).signum() != 0)
        && (!(v instanceof String s) || !s.isEmpty())
        && (!(v instanceof Collection<?> c) || !c.isEmpty())
        && (!(v instanceof Map<?, ?> m) || !m.isEmpty());
  }

  private static void arity(List<?> a, int n) {
    if (a.size() != n) throw bad("参数数量应为 " + n);
  }

  private static Object one(List<?> a) {
    arity(a, 1);
    return a.getFirst();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object v) {
    if (!(v instanceof Map)) throw bad("需要 Map");
    return (Map<String, Object>) v;
  }

  private static List<?> iterable(Object v) {
    if (v instanceof List<?> l) return l;
    if (v instanceof Map<?, ?> m) return new ArrayList<>(m.entrySet());
    throw bad("需要 List 或 Map");
  }

  private static Closure closure(Object v) {
    if (v instanceof Closure c) return c;
    throw bad("需要闭包");
  }

  private static Object property(Object t, String k, boolean safe) {
    name(k);
    if (t == null && safe) return null;
    if (t instanceof Map<?, ?> m) return m.get(k);
    if (t instanceof Type ty) {
      if (ty.name.equals("ResolverStyle") && k.equals("STRICT")) return ResolverStyle.STRICT;
      if (ty.name.equals("TransactionDefinition"))
        return switch (k) {
          case "PROPAGATION_REQUIRED" -> 0;
          case "PROPAGATION_REQUIRES_NEW" -> 3;
          case "ISOLATION_DEFAULT" -> -1;
          case "ISOLATION_READ_COMMITTED" -> 2;
          default -> throw bad("事务常量不支持");
        };
      if (ty.name.equals("JsonGenerator") && k.equals("Options"))
        return new Type("JsonGenerator.Options");
    }
    throw bad("属性不支持 " + k);
  }

  private static boolean instance(String n, Object v) {
    return switch (n) {
      case "Map", "LinkedHashMap", "HashMap" -> v instanceof Map;
      case "Map.Entry" -> v instanceof Map.Entry;
      case "List", "ArrayList" -> v instanceof List;
      case "String" -> v instanceof String;
      case "Number", "Integer", "Long", "Double", "BigDecimal" -> v instanceof Number;
      case "Boolean" -> v instanceof Boolean;
      case "Timestamp" -> v instanceof Timestamp;
      case "Object" -> v != null;
      default -> false;
    };
  }

  private static Object cast(String n, Object v) {
    if (v == null) return null;
    if (n.endsWith("[]") && v instanceof List) return v;
    return switch (n) {
      case "int", "Integer" -> num(v).intValueExact();
      case "long", "Long" -> num(v).longValueExact();
      case "double", "Double" -> num(v).doubleValue();
      default -> {
        if (!instance(n, v)) throw new IllegalArgumentException("类型转换失败 " + n);
        yield v;
      }
    };
  }

  private static String concatenate(Object left, Object right) {
    String a = text(left), b = text(right);
    if ((long) a.length() + b.length() > 262144) throw bad("文本过大");
    return a + b;
  }

  private static Object binary(String op, Object a, Object b) {
    return switch (op) {
      case "[" ->
          a instanceof Map<?, ?> m
              ? m.get(key(b))
              : a instanceof List<?> l ? l.get(num(b).intValueExact()) : null;
      case "instanceof" -> b instanceof Type t && instance(t.name, a);
      case "==", "!=" -> {
        if (a != null
            && b != null
            && (a instanceof Map
                || a instanceof Collection
                || b instanceof Map
                || b instanceof Collection)) throw bad("集合比较不支持");
        boolean eq =
            a == null || b == null
                ? a == b
                : a instanceof Number && b instanceof Number
                    ? num(a).compareTo(num(b)) == 0
                    : Objects.equals(a, b);
        yield op.equals("==") == eq;
      }
      case "&&", "||" -> truth(b);
      case "+" ->
          a instanceof String || b instanceof String
              ? concatenate(a, b)
              : numeric(num(a).add(num(b)));
      case "-" -> numeric(num(a).subtract(num(b)));
      case "*" -> numeric(num(a).multiply(num(b)));
      case "/" -> numeric(num(a).divide(num(b), java.math.MathContext.DECIMAL128));
      case "%" -> numeric(num(a).remainder(num(b)));
      case "<", ">", "<=", ">=" -> {
        int c =
            a instanceof String x && b instanceof String y
                ? x.compareTo(y)
                : num(a).compareTo(num(b));
        yield switch (op) {
          case "<" -> c < 0;
          case ">" -> c > 0;
          case "<=" -> c <= 0;
          default -> c >= 0;
        };
      }
      default -> throw bad("不支持运算 " + op);
    };
  }
}
