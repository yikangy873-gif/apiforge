package com.lingye.server.sql;

import java.nio.ByteBuffer;
import java.sql.Array;
import org.postgresql.jdbc.PgArray;

/** Inspects pgjdbc's existing wire representation before its eager array decoder allocates. */
final class BoundedSqlArray {
    private BoundedSqlArray() {}
    static void preflight(Array array, ResultBudget budget, char delimiter) {
        if (!(array instanceof PgArray pg)) throw new SqlFault(SqlFault.Kind.STATEMENT, "不支持的数据库数组类型");
        if (pg.isBinary()) binary(pg.toBytes(), budget);
        else text(pg.toString(), budget, delimiter);
    }

    private static void text(String raw, ResultBudget budget, char delimiter) {
        budget.field(raw);
        int depth = 0;
        boolean quoted = false, element = false;
        int first = raw.indexOf('{');
        if (first < 0) throw invalid();
        for (int index = first; index < raw.length(); index++) {
            char c = raw.charAt(index);
            if (c == '\\') { index++; element = true; continue; }
            if (c == '"') { quoted = !quoted; element = true; continue; }
            if (quoted) continue;
            if (c == '{') { budget.container(depth++); element = false; }
            else if (c == '}') {
                if (element) budget.node(depth);
                element = false;
                if (--depth < 0) throw invalid();
            } else if (c == delimiter) {
                if (element) budget.node(depth);
                element = false;
            } else if (!Character.isWhitespace(c)) element = true;
        }
        if (quoted || depth != 0) throw invalid();
    }

    private static void binary(byte[] raw, ResultBudget budget) {
        budget.field(raw.length);
        try {
            ByteBuffer input = ByteBuffer.wrap(raw);
            int dimensions = input.getInt(); input.getInt(); input.getInt();
            if (dimensions < 0 || dimensions > 6) throw invalid();
            budget.depth(dimensions);
            long elements = dimensions == 0 ? 0 : 1;
            long containers = 1;
            for (int depth = 0; depth < dimensions; depth++) {
                for (long index = 0; index < containers; index++) budget.container(depth);
                int size = input.getInt(); input.getInt();
                if (size < 0) throw invalid();
                elements = Math.multiplyExact(elements, size);
                containers = elements;
            }
            if (dimensions == 0) budget.container(0);
            for (long index = 0; index < elements; index++) {
                budget.node(dimensions);
                int bytes = input.getInt();
                if (bytes < -1 || bytes > input.remaining()) throw invalid();
                if (bytes >= 0) input.position(input.position() + bytes);
            }
            if (input.hasRemaining()) throw invalid();
        } catch (SqlFault fault) { throw fault; }
        catch (RuntimeException error) { throw invalid(); }
    }
    private static SqlFault invalid() { return new SqlFault(SqlFault.Kind.STATEMENT, "数据库返回数组无法转换"); }
}
