package com.sharedagent.core;

import org.springframework.stereotype.Repository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.function.Supplier;
import com.sharedagent.security.ApiException;

/** Dedicated Agent database. No model/network work is permitted inside locked(). */
@Repository
public class DocumentStore {
    public static final int MAX_PAYLOAD_BYTES = 512 * 1024;
    private final JdbcTemplate jdbc; private final TransactionTemplate transaction;
    public DocumentStore(JdbcTemplate jdbc,PlatformTransactionManager manager){
        this.jdbc=jdbc;this.jdbc.setQueryTimeout(3);transaction=new TransactionTemplate(manager);transaction.setTimeout(5);
    }
    public <T> T locked(Supplier<T> work){return transaction.execute(s->{
        jdbc.execute("SET LOCAL lock_timeout = '2s'");
        jdbc.execute("SET LOCAL statement_timeout = '3s'");
        jdbc.execute("SELECT pg_advisory_xact_lock(734001925)");
        return work.get();
    });}
    public Optional<ObjectNode> get(String bucket,String id){
        List<ObjectNode> rows=jdbc.query("SELECT payload::text FROM agent_documents WHERE bucket=? AND id=?",(r,i)->(ObjectNode)Json.MAPPER.readTree(r.getString(1)),bucket,id);
        return rows.stream().findFirst();
    }
    public ObjectNode need(String bucket,String id){return get(bucket,id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已过期"));}
    public List<ObjectNode> all(String bucket){return jdbc.query("SELECT payload::text FROM agent_documents WHERE bucket=? ORDER BY updated_at DESC,id",(r,i)->(ObjectNode)Json.MAPPER.readTree(r.getString(1)),bucket);}
    public void put(String bucket,String id,ObjectNode value){
        if(Json.bytes(value)>MAX_PAYLOAD_BYTES)throw new ApiException(413,"PAYLOAD_LIMIT","记录超过存储上限");
        jdbc.update("INSERT INTO agent_documents(bucket,id,payload) VALUES (?,?,?::jsonb) ON CONFLICT(bucket,id) DO UPDATE SET payload=excluded.payload,updated_at=now()",bucket,id,value.toString());
    }
    public void delete(String bucket,String id){jdbc.update("DELETE FROM agent_documents WHERE bucket=? AND id=?",bucket,id);}
    public long count(String bucket){return jdbc.queryForObject("SELECT count(*) FROM agent_documents WHERE bucket=?",Long.class,bucket);}
    public long countClient(String bucket,String client){return jdbc.queryForObject("SELECT count(*) FROM agent_documents WHERE bucket=? AND payload->>'clientId'=?",Long.class,bucket,client);}
    public long bytes(String bucket){return jdbc.queryForObject("SELECT coalesce(sum(octet_length(payload::text)),0) FROM agent_documents WHERE bucket=?",Long.class,bucket);}
    public boolean ready(){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT true",Boolean.class));}
}
