package com.lingye.server.sql;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 词法扫描：字符串、注释、美元引号里的分号不是语句结束。
 * :name 是命名参数；紧跟的 ::type 是 PostgreSQL 转换，不是另一个参数。
 */
public final class SqlText {
    private SqlText() {}

    public enum Kind { TEXT, SEMI, PARAM, WORD }

    public record Tok(Kind kind, String text, boolean comment) {}

    public static List<Tok> lex(String sql) {
        if (sql == null) throw RuleException.bad("SQL 脚本不能为空");
        List<Tok> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int i = 0;
        int n = sql.length();
        Mode mode = Mode.NORMAL;
        String dollar = null;
        boolean inComment = false;
        int commentDepth = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (mode == Mode.LINE) {
                if (c == '\n') {
                    flush(out, buf, false);
                    out.add(new Tok(Kind.TEXT, "\n", false));
                    mode = Mode.NORMAL;
                    inComment = false;
                    i++;
                    continue;
                }
                if (isIdentStart(c)) {
                    flush(out, buf, true);
                    int j = i + 1;
                    while (j < n && isIdent(sql.charAt(j))) j++;
                    out.add(new Tok(Kind.WORD, sql.substring(i, j), true));
                    i = j;
                    continue;
                }
                buf.append(c);
                i++;
                continue;
            }
            if (mode == Mode.BLOCK) {
                if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                    flush(out, buf, true);
                    out.add(new Tok(Kind.TEXT, "/*", true));
                    commentDepth++;
                    i += 2;
                    continue;
                }
                if (c == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                    flush(out, buf, true);
                    out.add(new Tok(Kind.TEXT, "*/", true));
                    commentDepth--;
                    if (commentDepth == 0) {
                        mode = Mode.NORMAL;
                        inComment = false;
                    }
                    i += 2;
                    continue;
                }
                if (isIdentStart(c)) {
                    flush(out, buf, true);
                    int j = i + 1;
                    while (j < n && isIdent(sql.charAt(j))) j++;
                    out.add(new Tok(Kind.WORD, sql.substring(i, j), true));
                    i = j;
                    continue;
                }
                buf.append(c);
                i++;
                continue;
            }
            if (mode == Mode.SQ || mode == Mode.ESQ || mode == Mode.DQ) {
                char quote = mode == Mode.DQ ? '"' : '\'';
                if (mode == Mode.ESQ && c == '\\' && i + 1 < n) {
                    buf.append(c).append(sql.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == quote) {
                    if (i + 1 < n && sql.charAt(i + 1) == quote) {
                        buf.append(quote).append(quote);
                        i += 2;
                        continue;
                    }
                    buf.append(c);
                    flush(out, buf, false);
                    mode = Mode.NORMAL;
                    i++;
                    continue;
                }
                buf.append(c);
                i++;
                continue;
            }
            if (mode == Mode.DOLLAR) {
                if (sql.startsWith(dollar, i)) {
                    buf.append(dollar);
                    flush(out, buf, false);
                    i += dollar.length();
                    mode = Mode.NORMAL;
                    dollar = null;
                    continue;
                }
                buf.append(c);
                i++;
                continue;
            }
            // NORMAL
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                flush(out, buf, false);
                out.add(new Tok(Kind.TEXT, "--", true));
                mode = Mode.LINE;
                inComment = true;
                i += 2;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                flush(out, buf, false);
                out.add(new Tok(Kind.TEXT, "/*", true));
                mode = Mode.BLOCK;
                commentDepth = 1;
                inComment = true;
                i += 2;
                continue;
            }
            if ((c == 'E' || c == 'e') && i + 1 < n && sql.charAt(i + 1) == '\'' && (i == 0 || !isIdent(sql.charAt(i - 1)))) {
                flush(out, buf, false);
                buf.append(c).append('\'');
                mode = Mode.ESQ;
                i += 2;
                continue;
            }
            if (c == '\'') {
                flush(out, buf, false);
                buf.append(c);
                mode = Mode.SQ;
                i++;
                continue;
            }
            if (c == '"') {
                flush(out, buf, false);
                buf.append(c);
                mode = Mode.DQ;
                i++;
                continue;
            }
            if (c == '$') {
                int end = dollarOpenEnd(sql, i);
                if (end > i) {
                    flush(out, buf, false);
                    dollar = sql.substring(i, end);
                    buf.append(dollar);
                    mode = Mode.DOLLAR;
                    i = end;
                    continue;
                }
            }
            if (c == ';') {
                flush(out, buf, false);
                out.add(new Tok(Kind.SEMI, ";", false));
                i++;
                continue;
            }
            if (c == ':' && i + 1 < n && sql.charAt(i + 1) == ':') {
                flush(out, buf, false);
                out.add(new Tok(Kind.TEXT, "::", false));
                i += 2;
                continue;
            }
            if (c == ':') {
                if (i + 1 < n && isIdentStart(sql.charAt(i + 1))) {
                    int j = i + 2;
                    while (j < n && isIdent(sql.charAt(j))) j++;
                    String name = sql.substring(i + 1, j);
                    if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
                        throw RuleException.bad("参数名不合法");
                    }
                    flush(out, buf, false);
                    out.add(new Tok(Kind.PARAM, ":" + name, false));
                    i = j;
                    continue;
                }
                if (i + 1 < n && Character.isDigit(sql.charAt(i + 1))) {
                    throw RuleException.bad("请使用 :参数名。不支持按位置占位，类型转换请写成 :参数名::类型");
                }
            }
            if (isIdentStart(c)) {
                flush(out, buf, false);
                int j = i + 1;
                while (j < n && isIdent(sql.charAt(j))) j++;
                out.add(new Tok(Kind.WORD, sql.substring(i, j), false));
                i = j;
                continue;
            }
            buf.append(c);
            i++;
        }
        if (mode == Mode.SQ || mode == Mode.ESQ || mode == Mode.DQ) throw RuleException.bad("字符串没有结束");
        if (mode == Mode.BLOCK) throw RuleException.bad("注释没有结束");
        if (mode == Mode.DOLLAR) throw RuleException.bad("美元引号没有结束");
        flush(out, buf, inComment);
        return out;
    }

    public static List<String> split(String sql) {
        if (sql == null || sql.isBlank()) throw RuleException.bad("SQL 脚本不能为空");
        rejectGroovy(sql);
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (Tok tok : lex(sql)) {
            if (tok.kind == Kind.SEMI) {
                push(parts, cur);
            } else {
                cur.append(tok.text);
            }
        }
        if (!cur.isEmpty() && !cur.toString().isBlank()) push(parts, cur);
        if (parts.isEmpty()) throw RuleException.bad("SQL 脚本不能为空");
        return List.copyOf(parts);
    }

    public record Bound(String sql, List<String> names) {}

    public static Bound bind(String statement) {
        rejectGroovy(statement);
        StringBuilder sql = new StringBuilder();
        List<String> names = new ArrayList<>();
        for (Tok tok : lex(statement)) {
            if (tok.kind == Kind.SEMI) throw RuleException.bad("语句内部还有未处理的分号");
            if (tok.kind == Kind.PARAM) {
                sql.append('?');
                names.add(tok.text.substring(1));
            } else {
                sql.append(tok.text);
            }
        }
        return new Bound(sql.toString(), List.copyOf(names));
    }

    public static String firstKeyword(String statement) {
        for (Tok tok : lex(statement)) {
            if (tok.kind == Kind.WORD && !tok.comment) return tok.text.toUpperCase(Locale.ROOT);
        }
        throw RuleException.bad("SQL 语句缺少关键字");
    }

    public static void rejectGroovy(String sql) {
        if (sql == null) return;
        for (Tok tok : lex(sql)) {
            if (tok.kind == Kind.WORD && tok.text.equalsIgnoreCase("groovy")) {
                throw RuleException.bad("本期不执行 Groovy 或额外脚本语言");
            }
        }
    }

    private static void push(List<String> parts, StringBuilder cur) {
        String text = cur.toString();
        cur.setLength(0);
        if (text.isBlank()) throw RuleException.bad("脚本里有空语句");
        parts.add(text.trim());
    }

    private static void flush(List<Tok> out, StringBuilder buf, boolean comment) {
        if (buf.isEmpty()) return;
        out.add(new Tok(Kind.TEXT, buf.toString(), comment));
        buf.setLength(0);
    }

    private static int dollarOpenEnd(String sql, int i) {
        int n = sql.length();
        int j = i + 1;
        if (j < n && sql.charAt(j) == '$') return j + 1;
        if (j < n && isIdentStart(sql.charAt(j))) {
            j++;
            while (j < n && isIdent(sql.charAt(j))) j++;
            if (j < n && sql.charAt(j) == '$') return j + 1;
        }
        return -1;
    }

    private static boolean isIdentStart(char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c == '_';
    }

    private static boolean isIdent(char c) {
        return isIdentStart(c) || c >= '0' && c <= '9';
    }

    private enum Mode { NORMAL, SQ, ESQ, DQ, DOLLAR, LINE, BLOCK }
}
