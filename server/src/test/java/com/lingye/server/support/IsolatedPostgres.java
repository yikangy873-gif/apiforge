package com.lingye.server.support;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Owns only a fresh temporary cluster; never connects to a user database or manages an existing service. */
public final class IsolatedPostgres implements AutoCloseable {
    public final int port;
    private final Path bin = TestPaths.pgBin();
    private final Path data;
    private final Path dir;
    public IsolatedPostgres(Path dir) throws Exception {
        this.dir=dir;
        data=dir.resolve("pg");
        try(ServerSocket socket=new ServerSocket(0)){port=socket.getLocalPort();}
        run(bin.resolve("initdb").toString(),"-D",data.toString(),"--username=lingye","--auth-local=trust","--auth-host=trust","--encoding=UTF8","--locale=C");
        start();
    }
    public String url() { return "jdbc:postgresql://127.0.0.1:"+port+"/postgres"; }
    /** 模拟数据库宕机：立即停止，端口不再接受连接。 */
    public void stop() throws Exception { run(bin.resolve("pg_ctl").toString(),"-D",data.toString(),"-w","-m","immediate","stop"); }
    public void start() throws Exception {
        run(bin.resolve("pg_ctl").toString(),"-D",data.toString(),"-l",dir.resolve("pg.log").toString(),"-w","-o","-p "+port+" -k "+dir+" -c listen_addresses=127.0.0.1","start");
    }
    public Connection connection() throws Exception {return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:"+port+"/postgres","lingye","fixture-password");}
    private static void run(String... command) throws Exception {
        Process process=new ProcessBuilder(command).redirectErrorStream(true).start();
        String output=new String(process.getInputStream().readAllBytes());
        assertEquals(0,process.waitFor(),output);
    }
    public void close() throws Exception { run(bin.resolve("pg_ctl").toString(),"-D",data.toString(),"-w","-m","immediate","stop"); }
}
