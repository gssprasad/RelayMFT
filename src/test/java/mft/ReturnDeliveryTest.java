package mft;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:returns;MODE=MSSQLServer")
class ReturnDeliveryTest{
 @Autowired Engine e;
 @Test void verifyBeforeAck()throws Exception{
  synchronized(e){
   e.root=Files.createTempDirectory("return");
   var db=e.db;var consumer=new ReturnDelivery(e);
   var route=Map.<String,Object>of("SOURCE","rabbit:orders","DEST","file:out","ID",2L);
   var bytes="example".getBytes();var encrypted=e.transform(bytes,"ENCRYPT");
   db.update("insert into routes(source,dest,mode,active) values('file:in','rabbit:orders','ENCRYPT',0)");
   db.update("insert into flows(trace_id,actor,route_id,item,digest,confirmed) values('abc','tester',1,'example.txt',?,1)",FileOps.hash(bytes));
   db.update("insert into mounts(account_name,virtual_name,location,permission) values('tester','Downloads','file:out','DOWNLOAD')");
   var dest=e.folder("file:out").resolve("example.txt");
   byte[] corrupt=encrypted.clone();corrupt[12]^=1;
   assertThrows(javax.crypto.AEADBadTagException.class,()->consumer.accept(route,"abc","example.txt",corrupt,()->fail()));
   assertFalse(Files.exists(dest));
   Files.writeString(dest,"other");
   assertThrows(FileAlreadyExistsException.class,()->consumer.accept(route,"abc","example.txt",encrypted,()->fail()));
   assertEquals("other",Files.readString(dest));Files.move(dest,dest.resolveSibling("other.txt"));
   for(int i=0;i<2;i++)consumer.accept(route,"abc","example.txt",encrypted,()->assertArrayEquals(bytes,Files.readAllBytes(dest)));
   assertEquals(2,db.queryForObject("select count(*) from flow_log where stage='ACK_SENT'",Integer.class));
   assertNull(db.queryForObject("select problem from flows",String.class));
  }
 }
}
