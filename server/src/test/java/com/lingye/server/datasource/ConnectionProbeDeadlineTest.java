package com.lingye.server.datasource;

import java.net.ServerSocket;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionProbeDeadlineTest {
    @Test void unresponsiveStartupCannotHoldTheProbeLaneIndefinitely() throws Exception {
        try (var server=new ServerSocket(0);var workers=Executors.newVirtualThreadPerTaskExecutor()) {
            var accepted=workers.submit(server::accept);
            var probe=workers.submit(()->new PgConnectionTester().test(new ConnectionTester.Request("127.0.0.1",server.getLocalPort(),"postgres","public","test","secret",Map.of("connectTimeout","0","loginTimeout","0","socketTimeout","0"))));
            try(var socket=accepted.get(2,TimeUnit.SECONDS)) {
                assertFalse(probe.get(6,TimeUnit.SECONDS).ok());
            } finally { probe.cancel(true); }
        }
    }
}
