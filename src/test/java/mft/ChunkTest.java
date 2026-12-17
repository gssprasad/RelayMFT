package mft;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:parts;MODE=MSSQLServer","relay.scheduler=false"})
class ChunkTest {
 @Autowired Engine e;
 @BeforeEach void init()throws Exception{e.root=Files.createDirectories(Files.createTempDirectory("mq").resolve("files"));}
 TransferWorker worker(String src){
  var row=e.db.queryForMap("select * from routes where source=? and retired=0",src);
  e.db.update("update routes set lease_id='test',lease_until=? where id=?",System.currentTimeMillis()+1800000,row.get("ID"));
  return new TransferWorker(e,row,"test");
 }
 @Test void rotation()throws Exception{
  var auth=org.springframework.security.core.context.SecurityContextHolder.getContext();
  auth.setAuthentication(new org.springframework.security.authentication.TestingAuthenticationToken("qa",""));
  try{
  var keys=new PayloadKeys(e);
  byte[] input={1,2,3};var old=e.transform(input,"ENCRYPT");
  keys.rotate(new PayloadKeys.NewKey("first"));
  var one=e.transform(input,"ENCRYPT");var part=PayloadKeys.chunk(e,input,true);
  keys.rotate(new PayloadKeys.NewKey("second"));
  assertArrayEquals(input,e.transform(old,"DECRYPT"));
  assertArrayEquals(input,e.transform(one,"DECRYPT"));
  assertArrayEquals(input,PayloadKeys.chunk(e,part,false));
  assertThrows(Exception.class,()->e.transform(part,"DECRYPT"));
  one[one.length-1]^=1;assertThrows(Exception.class,()->e.transform(one,"DECRYPT"));
  }finally{auth.setAuthentication(null);}
 }
 @Test void reorderingAndDuplicate()throws Exception{
  e.create(new Engine.RouteSpec("queue:testq","file:inbound","PLAIN",0));
  var w=worker("queue:testq");var transfer=new ChunkTransfer(w);
  byte[] file=new byte[ChunkTransfer.BLOCK+37];new Random(1).nextBytes(file);
  String id=UUID.randomUUID().toString();
  for(int i:new int[]{1,1,0,1}){
   var data=Arrays.copyOfRange(file,i*ChunkTransfer.BLOCK,Math.min(file.length,(i+1)*ChunkTransfer.BLOCK));
   transfer.receive(ChunkTransfer.encode(new ChunkTransfer.Part(id,id,"demo.bin",file.length,FileOps.hash(file),i,data)));
   w.drain();
  }
  assertArrayEquals(file,Files.readAllBytes(e.folder(w.dest).resolve("demo.bin")));
  assertEquals(1,e.db.queryForObject("select count(*) from transfer_jobs where route_id=? and state='DONE'",Integer.class,w.rid));
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_TEST_IBM",matches="true")
 void realQueue()throws Exception{
  String queue="ibm:DEV.QUEUE.3";
  e.create(new Engine.RouteSpec("file:from",queue,"ENCRYPT",1,"*","REMOVE",false,null,null,null,null,0,false,false,List.of(queue),true));
  e.create(new Engine.RouteSpec(queue,"file:to","DECRYPT",1));
  var sender=worker("file:from");var receiver=worker(queue);
  var path=e.folder(sender.src).resolve("large.dat");long size=2L*1024*1024*1024+17;
  try(var f=new java.io.RandomAccessFile(path.toFile(),"rw")){
   byte[] b=new byte[1024*1024];new Random(17).nextBytes(b);
   for(int i=0;i<2048;i++){b[0]=(byte)i;b[1]=(byte)(i>>8);f.write(b);}f.write(b,0,17);
  }
  path.toFile().setLastModified(1000);
  sender.discover();
  String id=e.db.queryForObject("select job_id from transfer_jobs where route_id=?",String.class,sender.rid);
  var task=java.util.concurrent.CompletableFuture.runAsync(sender::drain);
  while(!task.isDone()&&e.db.queryForObject("select stream_bytes from transfer_jobs where job_id=?",Long.class,id)<128L*1024*1024)Thread.sleep(50);
  e.db.update("update routes set lease_id='lost' where id=?",sender.rid);
  try{task.join();}catch(java.util.concurrent.CompletionException interrupted){}
  var offset=e.db.queryForObject("select stream_bytes from transfer_jobs where job_id=?",Long.class,id);
  assertTrue(offset>0&&offset<size);
  System.out.println("IBM interrupted sender at "+offset);
  receiver.discover();
  var restarted=worker(sender.src);restarted.recover();
  var resumed=java.util.concurrent.CompletableFuture.runAsync(restarted::drain);
  var reader=worker(queue);
  for(int i=0;i<120&&!Files.exists(e.folder("file:to").resolve("large.dat"));i++){
   reader.discover();reader.drain();
   if(resumed.isDone()&&Files.exists(path))fail("Send not complete");
  }
  resumed.join();
  var output=e.folder("file:to").resolve("large.dat");
  assertEquals(size,Files.size(output));assertFalse(Files.exists(path));
  var records=e.db.queryForList("select digest,trace_id,state from transfer_jobs where route_id in (?,?)",sender.rid,reader.rid);
  assertEquals(2,records.size());assertEquals(records.getFirst(),records.getLast());
  assertEquals("DONE",records.getFirst().get("STATE"));
  System.out.println("IBM verified "+size+" bytes "+records.getFirst());
  Files.delete(output);
 }
}
