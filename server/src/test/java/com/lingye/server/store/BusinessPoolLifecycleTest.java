package com.lingye.server.store;
import com.lingye.server.datasource.*;
import com.lingye.server.support.IsolatedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
class BusinessPoolLifecycleTest {
 @TempDir Path dir;
 @Test void closingRegistrySealsCreationAndPreservesExistingLeases()throws Exception {
  try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
   var registry=new HikariBusinessDataSourcePool.SimpleRegistry();
   var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres","lingye","fixture-password","public",1,0,1000);
   var pool=registry.getOrCreate("source@1",config);
   try(var connection=pool.borrow()) {
    registry.closeAll();registry.closeAll();
    assertTrue(registry.get("source@1").isEmpty());
    assertThrows(IllegalStateException.class,()->registry.getOrCreate("source@2",config));
    assertThrows(java.sql.SQLException.class,pool::borrow);
    try(var rows=connection.createStatement().executeQuery("SELECT 1")){assertTrue(rows.next());assertEquals(1,rows.getInt(1));}
   }
  }
 }
 @Test void retiringPoolDrainsExistingBorrowerAndReleasesConnection()throws Exception {
  try(IsolatedPostgres pg=new IsolatedPostgres(dir)) {
   var registry=new HikariBusinessDataSourcePool.SimpleRegistry();
   var config=new BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:"+pg.port+"/postgres","lingye","fixture-password","public",1,0,1000);
   var pool=registry.getOrCreate("source@1",config);
   try(var connection=pool.borrow()) {
    registry.evict("source@1");
    assertTrue(registry.get("source@1").isEmpty());
    try(var statement=connection.createStatement();var rows=statement.executeQuery("SELECT 1")){assertTrue(rows.next());assertEquals(1,rows.getInt(1));}
   }
   assertThrows(java.sql.SQLException.class,pool::borrow);
   registry.closeAll();
  }
 }
}
