package mft;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:recovery;MODE=MSSQLServer","relay.scheduler=false"})
class RecoveryTest {
 @Autowired Engine e;
 @BeforeEach void init()throws Exception{e.root=Files.createDirectories(Files.createTempDirectory("recover").resolve("files"));}
 long route(String src){return e.db.queryForObject("select id from routes where source=? and retired=0",Long.class,src);}
 TransferWorker worker(String src){
  var id=route(src);
  e.db.update("update routes set lease_id='test',lease_until=? where id=?",System.currentTimeMillis()+120000,id);
  return new TransferWorker(e,e.db.queryForMap("select * from routes where id=?",id),"test");
 }
 @Test void lifecycle()throws Exception{
  var spec=new Engine.RouteSpec("file:start","file:end","PLAIN",10);
  e.create(spec);long id=route(spec.source());
  assertThrows(Exception.class,()->e.delete(id));
  e.toggle(id);
  assertThrows(Exception.class,()->e.edit(id,new Engine.RouteSpec("file:start","file:start","PLAIN",10)));
  assertEquals(id,route(spec.source()));
  e.edit(id,new Engine.RouteSpec("file:start","file:fixed","PLAIN",10));
  assertNotEquals(id,route(spec.source()));
  e.delete(route(spec.source()));e.create(spec);
 }
 @Test void markersAndVersions()throws Exception{
  e.create(new Engine.RouteSpec("file:sender","file:receiver","PLAIN",0,"*","REMOVE",false,null,null,null,null,0,true,true));
  var w=worker("file:sender");
  var p=e.folder(w.src).resolve("orders.csv");
  for(int i=0;i<2;i++){
   Files.writeString(p,"orders"+i).toFile().setLastModified(1000+i);
   w.discover();w.drain();assertTrue(Files.exists(p));
   Files.createFile(p.resolveSibling("orders.csv.ready"));
   w.discover();w.drain();assertFalse(Files.exists(p));
  }
  try(var files=Files.list(e.folder(w.dest))){assertEquals(2,files.count());}
 }
 @Test void queueSkipsFailedPage()throws Exception{
  e.create(new Engine.RouteSpec("queue:batch","file:out","PLAIN",30));
  var w=worker("queue:batch");
  for(int i=0;i<=50;i++)e.db.update("insert into messages(queue,item,payload) values(?,?,?)",w.src,i==50?"last":"blocked",new byte[]{1});
  Files.writeString(e.folder(w.dest).resolve("blocked"),"keep");
  w.discover();w.drain();w.discover();w.drain();
  assertTrue(Files.exists(e.folder(w.dest).resolve("last")));
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_TEST_RABBIT_FIX",matches="true")
 void missingQueueAndPoison()throws Exception{
  String q="test."+UUID.randomUUID();
  e.create(new Engine.RouteSpec("file:mqin","rabbit:"+q,"ENCRYPT",30));
  var w=worker("file:mqin");
  String id=e.jobs.enqueue(w.route,"LOCAL","data",new byte[]{7},"ref",null);
  assertEquals("RETRY",w.run(id,null));
  assertEquals(0,e.db.queryForObject("select attempts from transfer_jobs where job_id=?",Integer.class,id));
  try(var c=Brokers.rabbit();var ch=c.createChannel()){
   ch.queueDeclare(q,false,false,true,null);
   Brokers.send(w.dest,"../invalid",new byte[]{5});
   Brokers.send(w.dest,"good",new byte[]{6});
   e.create(new Engine.RouteSpec(w.dest,"file:mqout","PLAIN",30));
   var receive=worker(w.dest);receive.discover();receive.drain();
   assertEquals(0,ch.messageCount(q));
   assertArrayEquals(new byte[]{6},Files.readAllBytes(e.folder(receive.dest).resolve("good")));
   assertEquals(1,e.db.queryForObject("select count(*) from transfer_jobs where kind='INVALID' and snapshot_data is not null",Integer.class));
   byte[] envelope=e.transform(new byte[FileOps.MAX],"ENCRYPT");
   Brokers.send(w.dest,"boundary",envelope);
   Brokers.receiveTracked(w.dest,(name,data,identity)->assertEquals(FileOps.MAX,e.transform(data,"DECRYPT").length),FileOps.MAX+28,(data,reason)->fail(reason));
   assertEquals(0,ch.messageCount(q));
   ch.queueDelete(q);
  }
 }
}
