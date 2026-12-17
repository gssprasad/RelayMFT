package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:stream;MODE=MSSQLServer","relay.scheduler=false"})
class StreamTest {
 @Autowired Engine e;
 @BeforeEach void setup()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("streams").resolve("files"));
 }
 TransferWorker route(String from,String to,long rate)throws Exception{
  e.create(new Engine.RouteSpec(from,to,"PLAIN",30,"*","REMOVE",false,null,null,null,null,rate));
  var row=e.db.queryForMap("select * from routes where source=?",from);
  e.db.update("update routes set lease_id='test',lease_until=? where id=?",System.currentTimeMillis()+180000,row.get("ID"));
  return new TransferWorker(e,row,"test");
 }
 String partial(TransferWorker w,String name,byte[] data)throws Exception{
  w.discover();
  String id=e.db.queryForObject("select job_id from transfer_jobs where route_id=? and item=?",String.class,w.rid,name);
  try(var folder=new StreamFolder(e,w.dest);var out=folder.append(".relay-"+id)){
   out.write(data,0,12345);
  }
  assertEquals("DONE",w.run(id,null));
  assertEquals(1,e.db.queryForObject("select count(*) from job_history where job_id=? and action_name=?",Integer.class,id,data.length<100_000_000?"RESTART":"RESUME"));
  return id;
 }
 @Test void largeResumeAndConflict()throws Exception{
  var w=route("file:in","file:out",0);
  var input=e.folder(w.src).resolve("large.bin");
  byte[] data=new byte[FileOps.MAX+1];new Random(3).nextBytes(data);
  Files.write(input,data).toFile().setLastModified(1000);
  partial(w,"large.bin",data);
  assertArrayEquals(data,Files.readAllBytes(e.folder(w.dest).resolve("large.bin")));
  Arrays.fill(data,(byte)1);
  Files.write(input,data).toFile().setLastModified(2000);
  w.discover();w.drain();
  assertTrue(Files.exists(input));
  assertNotEquals(1,Files.newInputStream(e.folder(w.dest).resolve("large.bin")).read());
 }
 @Test void limited()throws Exception{
  var w=route("file:limited","file:result",128);
  Files.write(e.folder(w.src).resolve("sample"),new byte[131072]).toFile().setLastModified(1000);
  long start=System.nanoTime();w.discover();w.drain();
  assertTrue(System.nanoTime()-start>=990000000L);
  assertEquals(131072,Files.size(e.folder(w.dest).resolve("sample")));
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_SFTP_TEST",matches="true")
 void sshRoundTrip()throws Exception{
  var up=route("file:send","sftp:incoming",0);
  String name="roundtrip-"+UUID.randomUUID()+".dat";
  byte[] data=new byte[100_000_013];new Random(5).nextBytes(data);
  Files.write(e.folder(up.src).resolve(name),data).toFile().setLastModified(1000);
  partial(up,name,data);
  Thread.sleep(2200);
  var down=route("sftp:incoming","file:receive",0);down.route.put("MASK",name);
  partial(down,name,data);
  assertArrayEquals(data,Files.readAllBytes(e.folder(down.dest).resolve(name)));
 }

 @Test @EnabledIfEnvironmentVariable(named="RELAY_TEST_LARGE",matches="true")
 void twoGiB()throws Exception{
  var w=route("file:giant","file:complete",0);
  long length=2L*1024*1024*1024+17;
  var p=e.folder(w.src).resolve("large.dat");
  try(var out=new java.io.RandomAccessFile(p.toFile(),"rw")){out.setLength(length);out.seek(length-1);out.write(99);}
  p.toFile().setLastModified(1000);
  w.discover();
  String id=e.db.queryForObject("select job_id from transfer_jobs where route_id=?",String.class,w.rid);
  var part=e.folder(w.dest).resolve(".relay-"+id);
  try(var out=new java.io.RandomAccessFile(part.toFile(),"rw")){out.setLength(123456789);}
  assertEquals("DONE",w.run(id,null));
  assertEquals(1,e.db.queryForObject("select count(*) from job_history where job_id=? and action_name='RESUME' and detail like '%123456789'",Integer.class,id));
  assertEquals(length,Files.size(e.folder(w.dest).resolve("large.dat")));
  assertFalse(Files.exists(p));
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_TEST_FTPS",matches="true")
 void ftpsLargeFile()throws Exception{
  var up=route("file:ftpsend","ftps:inbox",0);String name="large-"+UUID.randomUUID()+".dat";
  byte[] data=new byte[100_000_013];new Random(6).nextBytes(data);
  Files.write(e.folder(up.src).resolve(name),data).toFile().setLastModified(1000);
  partial(up,name,data);Thread.sleep(2500);
  var down=route("ftps:inbox","file:ftpback",0);down.route.put("MASK",name);
  partial(down,name,data);assertArrayEquals(data,Files.readAllBytes(e.folder(down.dest).resolve(name)));
  try(var left=new StreamFolder(e,"ftps:inbox")){assertNull(left.info(name));}
 }
}
