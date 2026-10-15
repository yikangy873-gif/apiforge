package com.lingye.server.store;

import com.lingye.server.datasource.BusinessDataSourcePool;
import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class BusinessPoolDeadlineTest {
    @Test void callerBudgetCanSpanMultiplePoolWaitsAndRecoverWithinThatBudget(@TempDir Path dir) throws Exception {
        try(var pg=new IsolatedPostgres(dir)) {
            var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres", "lingye", "fixture-password", "public", 1, 0, 1000);
            try(var pool=new HikariBusinessDataSourcePool("long-caller-budget",config)) {
                try(var held=pool.borrow()) {
                    long started=System.nanoTime();
                    var failure=assertThrows(SQLTimeoutException.class,()->pool.borrow(started+2_200_000_000L));
                    assertEquals("57014",failure.getSQLState());
                    long elapsed=(System.nanoTime()-started)/1_000_000;
                    assertTrue(elapsed>=2_000&&elapsed<3_200,"The caller's 2.2s budget must span the pool's 1s waits: "+elapsed);
                }
                try(var held=pool.borrow()) {
                    var releaseFailure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
                    Thread release=Thread.ofVirtual().start(()-> {
                        try {Thread.sleep(1300);held.close();}catch(Throwable error){releaseFailure.set(error);}
                    });
                    try(var recovered=pool.borrow(System.nanoTime()+2_200_000_000L);var rows=recovered.createStatement().executeQuery("SELECT 1")) {
                        assertTrue(rows.next());assertEquals(1,rows.getInt(1));
                    } finally {release.join(3000);}
                    assertNull(releaseFailure.get());
                }
            }
        }
    }

    @Test void exhaustedPoolHonorsEachBorrowersDeadlineAndRecovers(@TempDir Path dir) throws Exception {
        try(var pg=new IsolatedPostgres(dir)) {
            var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres?ApplicationName=deadline-retire", "lingye", "fixture-password", "public", 1, 0, 10_000);
            try(var pool=new HikariBusinessDataSourcePool("deadline",config)) {
                try(var held=pool.borrow()) {
                    long started=System.nanoTime();
                    assertEquals("57014",assertThrows(SQLTimeoutException.class,()->pool.borrow(started+100_000_000L)).getSQLState());
                    assertTrue((System.nanoTime()-started)/1_000_000<600,"A fixed 10s pool wait must not override this caller's 100ms budget");
                    long cleanup=System.nanoTime()+2_000_000_000L;
                    while(pool.stats().waiting()>0&&System.nanoTime()<cleanup)Thread.sleep(5);
                    assertEquals(0,pool.stats().waiting(),"Timed out waiter must leave the pool queue");
                }
                try(var next=pool.borrow(System.nanoTime()+1_000_000_000L);var rows=next.createStatement().executeQuery("SELECT 1")) {
                    assertTrue(rows.next());assertEquals(1,rows.getInt(1));
                }
            }
            try(var observer=pg.connection()) {
                long cleanup=System.nanoTime()+2_000_000_000L;
                int remaining;
                do {
                    try(var rows=observer.createStatement().executeQuery("SELECT count(*) FROM pg_stat_activity WHERE application_name='deadline-retire'")) {rows.next();remaining=rows.getInt(1);}
                    if(remaining>0)Thread.sleep(5);
                } while(remaining>0&&System.nanoTime()<cleanup);
                assertEquals(0,remaining,"Timed out borrowers must not prevent retirement from closing the pool");
            }
        }
    }

    @Test void lateConnectionAfterTimeoutIsClosedExactlyOnce() throws Exception {
        var release=new CountDownLatch(1);var closed=new CountDownLatch(1);var closes=new AtomicInteger();
        BusinessDataSourcePool pool=new BusinessDataSourcePool() {
            public String key(){return "late";}
            public Connection borrow() {
                boolean interrupted=false;
                while(true)try{release.await();break;}catch(InterruptedException e){interrupted=true;}
                if(interrupted)Thread.currentThread().interrupt();
                return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(p,m,a)-> {
                    if(m.getName().equals("close")){closes.incrementAndGet();closed.countDown();return null;}
                    return null;
                });
            }
            public PoolStats stats(){return new PoolStats(0,0,0,1);}
            public void close(){}
        };
        try {
            assertThrows(SQLTimeoutException.class,()->pool.borrow(System.nanoTime()+30_000_000L));
        } finally { release.countDown(); }
        assertTrue(closed.await(2,TimeUnit.SECONDS));assertEquals(1,closes.get());
    }

    @Test void alreadyExpiredDeadlineNeverAttemptsABorrow() {
        AtomicInteger attempts=new AtomicInteger();
        BusinessDataSourcePool pool=new BusinessDataSourcePool() {
            public String key(){return "expired";}
            public Connection borrow(){attempts.incrementAndGet();throw new AssertionError("Must not borrow");}
            public PoolStats stats(){return new PoolStats(0,0,0,1);}
            public void close(){}
        };
        assertThrows(SQLTimeoutException.class,()->pool.borrow(System.nanoTime()-1));assertEquals(0,attempts.get());
    }

    @Test void interruptedCallerCancelsWaitAndReturnsAnyLateLease() throws Exception {
        var entered=new CountDownLatch(1);var released=new CountDownLatch(1);var closed=new CountDownLatch(1);var ended=new CountDownLatch(1);
        var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
        BusinessDataSourcePool pool=new BusinessDataSourcePool() {
            public String key(){return "interrupted";}
            public Connection borrow() {
                entered.countDown();
                while(true)try{released.await();break;}catch(InterruptedException ignored){}
                return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(p,m,a)->{if(m.getName().equals("close"))closed.countDown();return null;});
            }
            public PoolStats stats(){return new PoolStats(0,0,0,1);}
            public void close(){}
        };
        Thread caller=Thread.ofVirtual().start(()-> {
            try {pool.borrow(System.nanoTime()+10_000_000_000L);failure.set(new AssertionError("Interrupted caller must not acquire"));}
            catch(Throwable error){failure.set(error);}
            finally{ended.countDown();}
        });
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS));caller.interrupt();
            assertTrue(ended.await(2,TimeUnit.SECONDS));assertInstanceOf(SQLTimeoutException.class,failure.get());
        } finally {released.countDown();caller.interrupt();}
        assertTrue(closed.await(2,TimeUnit.SECONDS));
    }

    @Test void initialSocketWaitIsBoundedWithoutShorteningLaterExecutionBudgets(@TempDir Path dir) throws Exception {
        try(var pg=new IsolatedPostgres(dir)) {
            var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres?connectTimeout=3600&socketTimeout=0", "lingye", "fixture-password", "public", 1, 0, 10_000);
            try(var pool=new HikariBusinessDataSourcePool("connection-options",config);var connection=pool.borrow()) {
                assertEquals(5000,connection.getNetworkTimeout());
                try(var session=new com.lingye.server.sql.JdbcSqlSession(connection,"public")) {
                    session.begin(20);
                    assertTrue(connection.getNetworkTimeout()>=19_000,"Long executions must receive their own budget");
                    assertTrue(session.rollback());
                }
            }
        }
    }
    @Test void poolConstructionDoesNotWaitForAnUnavailableDatabase() throws Exception {
        int port;
        try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
        var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+port+"/postgres", "lingye", "fixture-password", "public", 1, 0, 10_000);
        long started=System.nanoTime();
        try(var pool=assertDoesNotThrow(()->new HikariBusinessDataSourcePool("unavailable",config))) {
            assertTrue((System.nanoTime()-started)/1_000_000<500,"Pool construction must not acquire its first connection");
        }
    }

    @Test void refusedConnectionRemainsUnavailableWhenCallerDeadlineIsShorterThanPoolWait() throws Exception {
        int port;
        try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
        var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+port+"/postgres", "lingye", "fixture-password", "public", 1, 0, 10_000);
        try(var pool=new HikariBusinessDataSourcePool("refused",config)) {
            long started=System.nanoTime();
            SQLException failure=assertThrows(SQLException.class,()->pool.borrow(started+1_000_000_000L));
            assertFalse(failure instanceof SQLTimeoutException,"A completed connection refusal must not be hidden by Hikari's longer wait");
            assertEquals("08001",failure.getSQLState());
            assertTrue((System.nanoTime()-started)/1_000_000<1_600);
            assertEquals("57014",assertThrows(SQLTimeoutException.class,()->pool.borrow(System.nanoTime()-1)).getSQLState(),"A previous refusal cannot replace a new caller's expired deadline");
        }
    }

    @Test void unansweredConnectionRemainsADeadlineFailure() throws Exception {
        try(var listener=new ServerSocket(0)) {
            var accepted=new java.util.concurrent.atomic.AtomicReference<java.net.Socket>();
            Thread server=Thread.ofVirtual().start(()-> {
                try {accepted.set(listener.accept());}catch(java.io.IOException ignored){}
            });
            var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+listener.getLocalPort()+"/postgres", "lingye", "fixture-password", "public", 1, 0, 10_000);
            try(var pool=new HikariBusinessDataSourcePool("unanswered",config)) {
                try {
                    assertEquals("57014",assertThrows(SQLTimeoutException.class,()->pool.borrow(System.nanoTime()+200_000_000L)).getSQLState());
                    server.join(1000);
                    assertNotNull(accepted.get(),"Driver should be waiting for the server's response");
                } finally {
                    listener.close();server.join(1000);
                    if(accepted.get()!=null)accepted.get().close();
                }
            }
        }
    }

    @Test void physicalConnectionFailureIsNotRetriedUntilTheCallerDeadline() throws Exception {
        int port;
        try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
        var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+port+"/postgres", "lingye", "fixture-password", "public", 1, 0, 1000);
        try(var pool=new HikariBusinessDataSourcePool("refusal-with-budget",config)) {
            long started=System.nanoTime();
            SQLException failure=assertThrows(SQLException.class,()->pool.borrow(started+3_000_000_000L));
            assertFalse(failure instanceof SQLTimeoutException);
            assertEquals("08001",failure.getSQLState());
            assertTrue((System.nanoTime()-started)/1_000_000<1_600,"A concrete DB failure should end acquisition without repeating pool waits");
        }
    }
}
