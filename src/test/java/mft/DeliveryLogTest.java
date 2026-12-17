package mft;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:delivery;MODE=MSSQLServer")
class DeliveryLogTest {
 @Autowired Engine engine;
 @Test void failedDeliveryAndRetry()throws Exception{
  synchronized(engine){
   engine.root=Files.createTempDirectory("delivery");
   engine.create(new Engine.RouteSpec("file:sent","file:out","PLAIN",0));
   var db=engine.db;
   var src=engine.folder("file:sent").resolve("record.txt");
   var dest=engine.folder("file:out").resolve("record.txt");
   Files.writeString(src,"test");src.toFile().setLastModified(1000);
   Files.writeString(dest,"occupied");
   db.update("insert into flows(trace_id,item,route_id,digest,received) select 'check','record.txt',id,?,1 from routes",FileOps.hash(Files.readAllBytes(src)));
   engine.tick();
   assertTrue(Files.exists(src));assertEquals("occupied",Files.readString(dest));
   assertTrue(db.queryForObject("select problem from flows",String.class).contains("FileAlreadyExistsException"));
   Files.move(dest,dest.resolveSibling("old.txt"));
   String id=db.queryForObject("select job_id from transfer_jobs",String.class);
   new Jobs(engine).replay(id,"RETRY","operator","Collision removed");engine.tick();
   assertEquals("test",Files.readString(dest));
   assertEquals(java.util.List.of("DISPATCHED","DELIVERY_FAILED","RETRY","DISPATCHED","CONFIRMED"),db.queryForList("select stage from flow_log order by id",String.class));
  }
 }
}
