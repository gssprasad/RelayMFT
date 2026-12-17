package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:activity;MODE=MSSQLServer","relay.scheduler=false"})
class ActivityTest {
 @Autowired Engine e;
 @Autowired Jobs console;
 @SuppressWarnings("unchecked") List<Map<String,Object>> rows(String part,String query){return ((Map<String,List<Map<String,Object>>>)console.activity(query)).get(part);}
 @Test void showsPathsReasonsAndReplacedRoutes()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("activity").resolve("files"));
  e.catalog.insert("partner","ibm",Map.of("HOST","127.0.0.1","PORT","1","USER","u","PASSWORD","p","TLS","false","MANAGER","QM","CHANNEL","C"));
  e.db.update("insert into relay_locations values('partner','orders','ORDERS.IN')");
  e.create(new Engine.RouteSpec("file:from","file:to","PLAIN",30,"*","REMOVE",false,null,null,null,null,0,false,false,List.of("file:to","ibm:partner/orders")));
  Files.writeString(e.folder("file:to").resolve("a.csv"),"old");Files.writeString(e.folder("file:from").resolve("a.csv"),"new").toFile().setLastModified(1000);
  e.tick();
  var jobs=rows("jobs","a.csv");assertEquals(2,jobs.size());
  var folder=jobs.stream().filter(x->x.get("DELIVERY_TO").equals("file:to")).findFirst().orElseThrow();
  var queue=jobs.stream().filter(x->x.get("DELIVERY_TO").toString().startsWith("ibm")).findFirst().orElseThrow();
  assertEquals(e.root.toAbsolutePath()+"/from/a.csv",folder.get("SOURCE_PATH"));assertEquals(e.root.toAbsolutePath()+"/to/a.csv",folder.get("TARGET_PATH"));
  assertEquals("ORDERS.IN",queue.get("TARGET_PATH"));assertTrue(queue.get("FAULT").toString().contains("refused"),queue.get("FAULT").toString());
  assertEquals(1,rows("jobs","ibm:partner").size());assertEquals(0,rows("jobs","nothing-like-this").size());
  long id=(Long)folder.get("ROUTE_ID");e.db.update("update routes set retired=1,active=0 where id=?",id);
  assertEquals(2,rows("jobs","a.csv").size());
  e.create(new Engine.RouteSpec("ibm:partner/orders","file:back","PLAIN",30));
  for(int i=0;i<2;i++){e.db.update("update routes set due=0,blocked_until=0");e.tick();}
  var problems=rows("problems","");assertEquals(1,problems.size());
  assertEquals(2,((Number)problems.getFirst().get("TIMES")).intValue());assertEquals("ORDERS.IN",problems.getFirst().get("SOURCE_PATH"));
  assertTrue(problems.getFirst().get("ITEM").toString().contains("refused"));
 }
}
