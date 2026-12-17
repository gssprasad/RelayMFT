package mft;

import com.rabbitmq.client.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mockito.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:control;MODE=MSSQLServer","relay.scheduler=false"})
class JobControlTest {
 @Autowired Engine e;
 @Autowired Jobs console;
 final TestingAuthenticationToken admin=new TestingAuthenticationToken("boss","","ROLE_ADMIN"),operator=new TestingAuthenticationToken("op","","ROLE_OPERATOR");
 final Jobs.Decision cancel=new Jobs.Decision("CANCEL","wrong destination");
 String base;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("control").resolve("files"));
  base=UUID.randomUUID().toString().substring(0,8);
  if(!e.catalog.exists("default-rabbit"))e.catalog.insert("default-rabbit","rabbit",Map.of("HOST","localhost","PORT","5672","USER","u","PASSWORD","p","TLS","false"));
 }
 Engine.RouteSpec spec(String src,List<String> targets,boolean chunks){
  return new Engine.RouteSpec(src,targets.getFirst(),"PLAIN",30,"*","REMOVE",false,null,null,null,null,0,false,false,targets,chunks);
 }
 TransferWorker worker(String src){
  var row=e.db.queryForMap("select * from routes where source=? and retired=0",src);
  e.db.update("update routes set lease_id='t',lease_until=? where id=?",System.currentTimeMillis()+600000,row.get("ID"));
  return new TransferWorker(e,row,"t");
 }
 void release(long id){e.db.update("update routes set lease_id=null,lease_until=0 where id=?",id);}
 Path put(String folder,String name,byte[] data)throws Exception{
  Path p=e.folder(folder).resolve(name);Files.write(p,data);p.toFile().setLastModified(1000);return p;
 }
 Map<String,Object> job(long route){return e.db.queryForMap("select * from transfer_jobs where route_id=?",route);}
 @Test void cancelUnlocksRouteAndKeepsSource()throws Exception{
  String src="file:in"+base,wrong="file:wrong"+base,right="file:right"+base;
  e.create(spec(src,List.of(wrong),false));
  put(wrong,"a.csv","old".getBytes());Path source=put(src,"a.csv","new".getBytes());
  var w=worker(src);w.discover();w.drain();
  String id=(String)job(w.rid).get("JOB_ID");
  assertEquals("DEAD",job(w.rid).get("STATE"));
  release(w.rid);e.toggle(w.rid);
  assertThrows(Exception.class,()->e.edit(w.rid,spec(src,List.of(right),false)));
  assertThrows(Exception.class,()->console.decide(id,cancel,operator));
  console.decide(id,cancel,admin);
  assertThrows(Exception.class,()->console.decide(id,cancel,admin));
  assertTrue(Files.exists(source));
  e.db.update("update routes set active=1 where id=?",w.rid);
  var again=worker(src);again.discover();again.drain();
  assertEquals("CANCELLED",job(w.rid).get("PHASE"));assertTrue(Files.exists(source));
  release(w.rid);e.db.update("update routes set active=0 where id=?",w.rid);
  e.edit(w.rid,spec(src,List.of(right),false));
  var fixed=worker(src);fixed.discover();fixed.drain();
  assertEquals("new",Files.readString(e.folder(right).resolve("a.csv")));assertFalse(Files.exists(source));
 }
 @Test void cancelledLegPreservesSource()throws Exception{
  for(boolean cancelFirst:new boolean[]{true,false}){
   String k=base+cancelFirst,src="file:m"+k,bad="file:bad"+k,good="file:good"+k;
   e.create(spec(src,cancelFirst?List.of(bad,good):List.of(good,bad),false));
   put(bad,"x.txt","old".getBytes());Path source=put(src,"x.txt","new".getBytes());
   var w=worker(src);w.discover();
   String badId=e.db.queryForObject("select job_id from transfer_jobs where route_id=? and delivery_to=?",String.class,w.rid,bad);
   if(cancelFirst){console.decide(badId,cancel,admin);w.drain();}
   else{w.drain();console.decide(badId,cancel,admin);}
   w.discover();w.drain();
   assertEquals("new",Files.readString(e.folder(good).resolve("x.txt")));
   assertEquals("old",Files.readString(e.folder(bad).resolve("x.txt")));
   assertTrue(Files.exists(source));
   assertEquals(2,e.db.queryForObject("select count(*) from transfer_jobs where route_id=? and state='DONE'",Integer.class,w.rid));
  }
 }
 @Test void runningJobCannotBeCancelled()throws Exception{
  String src="file:run"+base;e.create(spec(src,List.of("file:o"+base),false));put(src,"r",new byte[]{1});
  var w=worker(src);w.discover();String id=(String)job(w.rid).get("JOB_ID");
  e.db.update("update transfer_jobs set state='RUNNING' where job_id=?",id);
  assertThrows(Exception.class,()->console.decide(id,cancel,admin));
 }
 @Test void cancelledUploadUnlocksRoute()throws Exception{
  String src="file:up"+base;e.create(spec(src,List.of("file:d"+base),false));put(src,"u.txt",new byte[]{1});
  var w=worker(src);
  e.db.update("insert into flows(trace_id,actor,item,digest,route_id,received,verified) values(?,?,?,?,?,1,1)","flow-"+base,"c","u.txt",FileOps.hash(new byte[]{1}),w.rid);
  w.discover();release(w.rid);e.toggle(w.rid);
  console.decide((String)job(w.rid).get("JOB_ID"),cancel,admin);
  e.delete(w.rid);
 }
 @Test void chunkTimeoutHealsOrCancels()throws Exception{
  String src="queue:c"+base,out="file:c"+base;e.create(spec(src,List.of(out),false));
  var w=worker(src);byte[] file=new byte[ChunkTransfer.BLOCK+9];new Random(3).nextBytes(file);String id=UUID.randomUUID().toString();
  byte[][] parts={part(id,file,0),part(id,file,1)};
  new ChunkTransfer(w).receive(parts[0]);
  e.jobs.expireChunks(60);assertEquals("READY",job(w.rid).get("STATE"));
  e.db.update("update transfer_jobs set updated_at=updated_at-3700000 where route_id=?",w.rid);
  e.jobs.expireChunks(60);e.jobs.expireChunks(60);
  assertEquals("DEAD",job(w.rid).get("STATE"));assertTrue(job(w.rid).get("FAULT").toString().startsWith("Missing chunks"));
  assertEquals(1,e.db.queryForObject("select count(*) from job_history where job_id=? and action_name='CHUNK_TIMEOUT'",Integer.class,job(w.rid).get("JOB_ID")));
  new ChunkTransfer(w).receive(parts[1]);w.drain();
  assertArrayEquals(file,Files.readAllBytes(e.folder(out).resolve("big.bin")));
  assertEquals("COMPLETE",job(w.rid).get("PHASE"));

  String src2="queue:g"+base;e.create(spec(src2,List.of("file:g"+base,"file:h"+base),false));var v=worker(src2);
  String lost=UUID.randomUUID().toString();new ChunkTransfer(v).receive(part(lost,file,0));
  console.decide(e.db.queryForObject("select group_id from transfer_jobs where route_id=? order by job_id offset 0 rows fetch next 1 rows only",String.class,v.rid),cancel,admin);
  new ChunkTransfer(v).receive(part(lost,file,1));v.drain();
  assertEquals(2,e.db.queryForObject("select count(*) from transfer_jobs where route_id=? and phase='CANCELLED'",Integer.class,v.rid));
  assertEquals(2,e.db.queryForObject("select count(*) from transfer_jobs where route_id=?",Integer.class,v.rid));
  release(v.rid);e.toggle(v.rid);e.delete(v.rid);
 }
 static byte[] part(String id,byte[] file,int n)throws Exception{
  return ChunkTransfer.encode(new ChunkTransfer.Part(id,id,"big.bin",file.length,FileOps.hash(file),n,Arrays.copyOfRange(file,n*ChunkTransfer.BLOCK,Math.min(file.length,(n+1)*ChunkTransfer.BLOCK))));
 }
 @Test void wholeMessageByDefaultAndMissingQueueRetries()throws Exception{
  byte[] file=new byte[2*ChunkTransfer.BLOCK];new Random(5).nextBytes(file);
  for(boolean chunks:new boolean[]{false,true}){
   String src="file:q"+base+chunks,queue="rabbit:Q."+base+chunks;
   e.create(spec(src,List.of(queue),chunks));put(src,"doc.xml",file);
   var connection=mock(Connection.class);var channel=mock(Channel.class);when(connection.createChannel()).thenReturn(channel);
   var missing=new java.io.IOException(new ShutdownSignalException(false,false,new AMQP.Channel.Close.Builder().replyCode(404).replyText("NOT_FOUND").build(),channel));
   when(channel.queueDeclarePassive(anyString())).thenThrow(missing).thenReturn(null);
   try(var brokers=mockStatic(Brokers.class,CALLS_REAL_METHODS)){
    brokers.when(Brokers::rabbit).thenReturn(connection);
    var w=worker(src);w.discover();assertEquals(chunks?"MQ_OUT":"LOCAL",job(w.rid).get("KIND"));
    w.drain();
    assertEquals("RETRY",job(w.rid).get("STATE"));assertEquals(0,job(w.rid).get("ATTEMPTS"));assertEquals("Destination queue missing",job(w.rid).get("FAULT"));
    e.db.update("update transfer_jobs set next_try=0 where route_id=?",w.rid);w.drain();
    assertEquals("COMPLETE",job(w.rid).get("PHASE"));
    var sent=ArgumentCaptor.forClass(byte[].class);
    verify(channel,times(chunks?2:1)).basicPublish(eq(""),eq(queue.substring(7)),eq(true),any(),sent.capture());
    if(chunks)assertEquals(1,ChunkTransfer.decode(sent.getAllValues().getLast()).number());else assertArrayEquals(file,sent.getValue());
   }
  }
 }
}
