package com.lingye.server.sql;

import com.lingye.server.RuleException;
import java.util.*;

/** Shared statement binding and execution; transaction ownership stays with the caller. */
public final class StatementExecutor {
    private StatementExecutor() {}
    public static SqlSession.QueryResult query(ScriptPolicy.Stmt stmt,Map<String,Object> values,int timeout,int maxRows,SqlSession session) {
        List<Object> params=new ArrayList<>();
        for(String name:stmt.names()) {
            if(!values.containsKey(name))throw RuleException.field(name,"字段 "+name+" 必填");
            Object value=values.get(name);
            if(value instanceof Map || value instanceof List)throw RuleException.bad("嵌套对象或数组不能直接当作 SQL 片段执行");
            params.add(value);
        }
        return session.execute(stmt.boundSql(),params,timeout,maxRows);
    }
    public static int affected(ScriptPolicy.Stmt stmt,SqlSession.QueryResult result) {
        if(!stmt.write())return result.affected();
        if(stmt.affectedCountMode()==ScriptPolicy.AffectedCountMode.UNRELIABLE)return -1;
        if(result.affected()>=0)return result.affected();
        return stmt.affectedCountMode()==ScriptPolicy.AffectedCountMode.RESULT_ROWS && result.hasResultSet()?result.rows().size():-1;
    }
}
