package mft;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:policy;MODE=MSSQLServer")
class PolicyTest {
 @Autowired Engine e;
 @Test void policy()throws Exception{
  synchronized(e){
   var base=Files.createTempDirectory("policy");e.root=Files.createDirectory(base.resolve("files"));
   e.create(new Engine.RouteSpec("file:src","file:dst","PLAIN",60,"*.csv","ARCHIVE"));
   var dir=e.folder("file:src");
   for(String n:new String[]{"a.csv","skip.txt"})Files.writeString(dir.resolve(n),"sample").toFile().setLastModified(1000);
   e.tick();
   assertEquals("sample",Files.readString(e.folder("file:dst").resolve("a.csv")));
   assertTrue(Files.exists(dir.resolve("skip.txt")));assertFalse(Files.exists(dir.resolve("a.csv")));
   try(var files=Files.walk(base.resolve("archive"))){assertTrue(files.anyMatch(p->p.endsWith("a.csv")));}
   assertThrows(Exception.class,()->Brokers.filename("../escape"));
   assertThrows(Exception.class,()->Brokers.filename("/root.txt"));
   assertThrows(Exception.class,()->e.create(new Engine.RouteSpec("file:dst","file:src","PLAIN",1)));
   assertEquals(1,e.db.queryForObject("select count(*) from file_audit where sha256<>''",Integer.class));
  }
 }
}
