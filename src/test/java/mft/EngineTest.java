package mft;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:test;MODE=MSSQLServer")
class EngineTest{
 @Autowired Engine e;
 @Test void transfer()throws Exception{
 synchronized(e){
 e.root=Files.createTempDirectory("mft");
 String x=java.util.UUID.randomUUID().toString();
 String src="file:a"+x,out="file:b"+x;
 e.create(new Engine.RouteSpec(src,"queue:test","ENCRYPT",0));
 e.create(new Engine.RouteSpec("queue:test",out,"DECRYPT",0));
 Path p=e.folder(src).resolve("test.bin"),q=e.folder(out).resolve("test.bin");
 Files.writeString(p,"example");p.toFile().setLastModified(1000);
 e.tick();e.tick();assertEquals("example",Files.readString(q));assertFalse(Files.exists(p));
 e.create(new Engine.RouteSpec("file:c"+x,out,"PLAIN",60));
 Path c=e.folder("file:c"+x).resolve("test.bin");
 Files.writeString(c,"second");c.toFile().setLastModified(1000);e.tick();
 assertEquals("example",Files.readString(q));assertTrue(Files.exists(c));
 assertEquals(0,e.db.queryForObject("select count(*) from routes where not active",Integer.class));
 assertEquals(1,e.db.queryForObject("select count(*) from transfer_jobs where state='DEAD'",Integer.class));
 }}
}
