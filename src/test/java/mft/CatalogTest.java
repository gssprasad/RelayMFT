package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:catalog;MODE=MSSQLServer","relay.scheduler=false"})
class CatalogTest {
 @Autowired Engine e;
 @Autowired ServerApi api;
 @BeforeEach void setup()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("catalog").resolve("files"));
  SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("tester",""));
 }
 @AfterEach void clear(){SecurityContextHolder.clearContext();assertNull(Catalog.context.get());}
 Engine.RouteSpec spec(String src,String... destinations){
  return new Engine.RouteSpec(src,destinations[0],"PLAIN",10,"*","REMOVE",false,null,null,null,null,0,false,false,List.of(destinations));
 }
 TransferWorker worker(String src){
  var row=e.db.queryForMap("select * from routes where source=? and retired=0",src);
  e.db.update("update routes set lease_id='test',lease_until=? where id=?",System.currentTimeMillis()+120000,row.get("ID"));
  return new TransferWorker(e,row,"test");
 }
 Path input(String src)throws Exception{
  var file=e.folder(src).resolve("order.txt");
  Files.writeString(file,"order-123").toFile().setLastModified(1000);return file;
 }
 @Test void retryOneLeg()throws Exception{
  e.create(spec("file:start","queue:first","file:collision","file:last"));
  var w=worker("file:start");var source=input(w.src);
  var target=e.folder("file:collision").resolve("order.txt");Files.writeString(target,"keep");
  w.discover();w.drain();w.discover();
  assertEquals("keep",Files.readString(target));assertTrue(Files.exists(source));
  assertEquals("order-123",Files.readString(e.folder("file:last").resolve("order.txt")));
  assertEquals(3,e.db.queryForObject("select count(*) from transfer_jobs where route_id=?",Integer.class,w.rid));
  String failed=e.db.queryForObject("select job_id from transfer_jobs where route_id=? and state='DEAD'",String.class,w.rid);
  Files.delete(target);new Jobs(e).replay(failed,"RETRY","tester","collision resolved");w.drain();
  assertEquals("order-123",Files.readString(target));assertFalse(Files.exists(source));
  assertEquals(1,e.db.queryForObject("select count(*) from messages where queue='queue:first'",Integer.class));
  assertThrows(Exception.class,()->e.create(spec("file:last","file:start")));
 }
 @Test void scopedIdsAndSecrets()throws Exception{
  for(String id:List.of("east","west")){
   api.save(new ServerApi.Server(id,"ftp",Map.of("HOST",id+".example","PORT","21","USER","a","PASSWORD","secret-"+id),false));
   api.location(id,new ServerApi.Location("orders","incoming/"+id,false));
   var b=e.catalog.resolve("ftp:"+id+"/orders");
   assertEquals("incoming/"+id,b.address());
   try(var scope=b.open()){assertEquals("secret-"+id,Brokers.env("ftp","PASSWORD",""));}
  }
  assertFalse(api.list().toString().contains("secret-east"));
  e.create(spec("file:ftp","ftp:east/orders","ftp:west/orders"));
  assertThrows(Exception.class,()->api.remove("west","orders"));
  assertThrows(Exception.class,()->e.create(spec("file:unknown","ftp:west/unknown")));
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_TEST_RABBIT_FIX",matches="true") @EnabledIfEnvironmentVariable(named="RELAY_SFTP_TEST",matches="true")
 void savedProfiles()throws Exception{
  var rabbit=e.catalog.profile("default-rabbit");
  var ssh=e.catalog.profile("default-sftp");
  String queue="fan."+UUID.randomUUID();
  try(var connection=Brokers.rabbit();var channel=connection.createChannel()){
   channel.queueDeclare(queue,false,false,false,null);
   api.save(new ServerApi.Server("mq1","rabbit",rabbit.config(),false));
   api.save(new ServerApi.Server("ssh1","sftp",ssh.config(),false));
   api.location("mq1",new ServerApi.Location("orders",queue,false));
   api.location("ssh1",new ServerApi.Location("orders","incoming",false));
   for(String id:List.of("mq1","ssh1"))assertEquals(Map.of("ok",true),api.test(id,"orders"));
   e.create(spec("file:publish","rabbit:mq1/orders","sftp:ssh1/orders"));
   var w=worker("file:publish");var file=input(w.src);w.discover();w.drain();
   assertEquals(1,channel.messageCount(queue));assertFalse(Files.exists(file));
   try(var remote=new StreamFolder(e,"sftp:ssh1/orders")){
    assertEquals("order-123",new String(remote.bounded("order.txt")));remote.remove("order.txt");
   }
   e.create(spec("rabbit:mq1/orders","file:received","file:copy"));
   var reader=worker("rabbit:mq1/orders");reader.discover();reader.drain();
   for(String folder:List.of("file:received","file:copy"))assertEquals("order-123",Files.readString(e.folder(folder).resolve("order.txt")));
   channel.queueDelete(queue);
  }
 }

 @Test @EnabledIfEnvironmentVariable(named="RELAY_TEST_FTPS",matches="true") @EnabledIfEnvironmentVariable(named="RELAY_TEST_BROKERS",matches="true")
 void moreProfiles()throws Exception{
  var ftp=e.catalog.profile("default-ftps");
  for(String t:List.of("ftp","ftps")){
   api.save(new ServerApi.Server("site-"+t,t,ftp.config(),false));
   api.location("site-"+t,new ServerApi.Location("reports","inbox",false));
   assertEquals(Map.of("ok",true),api.test("site-"+t,"reports"));
   String path=t+":site-"+t+"/reports";
   var files=new FileOps(e);String name=UUID.randomUUID()+".txt";
   files.write(path,name,"report".getBytes());
   assertEquals("report",new String(files.read(path,name)));
   try(var client=files.connect(path)){assertTrue(client.ftp.deleteFile(name));}
  }
  api.save(new ServerApi.Server("amq","active",e.catalog.profile("default-active").config(),false));
  api.location("amq",new ServerApi.Location("orders","relay.amq.test",false));
  assertEquals(Map.of("ok",true),api.test("amq","orders"));
  e.create(spec("file:producer","active:amq/orders"));var w=worker("file:producer");input(w.src);w.discover();w.drain();
  e.create(spec("active:amq/orders","file:consumer"));var r=worker("active:amq/orders");r.discover();r.drain();
  assertEquals("order-123",Files.readString(e.folder(r.dest).resolve("order.txt")));
 }
}
