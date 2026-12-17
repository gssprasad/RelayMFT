package mft;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:core;MODE=MSSQLServer","relay.scheduler=false"})
class CoreTest {
 @Autowired Engine e;
 @Autowired Jobs console;
 Map<String,Object> route;
 TransferWorker worker;
 long rid;
 @BeforeEach void prepare()throws Exception{
  e.root=Files.createTempDirectory("relay2").resolve("files");
  String folder="file:"+UUID.randomUUID();
  e.create(new Engine.RouteSpec(folder,"queue:out","PLAIN",30));
  route=e.db.queryForMap("select * from routes where source=?",folder);
  rid=(Long)route.get("ID");
  e.db.update("update routes set lease_id='owner',lease_until=? where id=?",System.currentTimeMillis()+60000,rid);
  worker=new TransferWorker(e,route,"owner");
 }
 String stage(String ref)throws Exception{
  return e.jobs.enqueue(route,"LOCAL","order.txt","unique payload".getBytes(),ref,null);
 }
 String status(String job){return e.db.queryForObject("select state from transfer_jobs where job_id=?",String.class,job);}
 @Test void dedupAndSpoolIntegrity()throws Exception{
  String job=stage("first");assertEquals(job,stage("first"));
  assertNotEquals(job,stage("second"));
  byte[] sealed=e.db.queryForObject("select snapshot_data from transfer_jobs where job_id=?",(rs,i)->rs.getBytes(1),job);
  assertFalse(Arrays.equals(sealed,"unique payload".getBytes()));
  assertThrows(javax.crypto.AEADBadTagException.class,()->e.jobs.crypt("wrong-id",sealed,false));
  assertArrayEquals("unique payload".getBytes(),e.jobs.payload(job));
  assertEquals("DONE",worker.run(job,null));assertEquals("DONE",worker.run(job,null));
  assertEquals(1,e.db.queryForObject("select count(*) from events where route=? and status='DELIVERED'",Integer.class,rid));
  assertEquals(0,e.db.queryForObject("select count(*) from transfer_jobs where job_id=? and snapshot_data is not null",Integer.class,job));
 }
 @Test void cleanupCheckpointNeverRepublishes()throws Exception{
  String job=stage("first");
  e.db.update("update transfer_jobs set state='RUNNING',phase='CLEANUP' where job_id=?",job);
  worker.recover();worker.drain();
  assertEquals("DONE",status(job));
  assertEquals(0,e.db.queryForObject("select count(*) from events where route=?",Integer.class,rid));
 }
 @Test void uncertainSendRequiresAdminDecision()throws Exception{
  String job=stage("first");
  e.db.update("update transfer_jobs set state='RUNNING',phase='PUBLISHING' where job_id=?",job);
  worker.recover();worker.drain();assertEquals("REVIEW",status(job));
  var auth=new UsernamePasswordAuthenticationToken("operator",null,List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));
  var decision=new Jobs.Decision("CONFIRM_RECEIPT","Delivery verified");
  assertThrows(ResponseStatusException.class,()->console.decide(job,decision,auth));
  assertThrows(ResponseStatusException.class,()->console.replay(job,"RETRY","op","replay blocked"));
  console.replay(job,"CONFIRM_RECEIPT","admin","Matched destination receipt");
  assertThrows(ResponseStatusException.class,()->console.replay(job,"CONFIRM_RECEIPT","admin","Duplicate submit"));
  worker.drain();assertEquals("DONE",status(job));
  assertEquals(0,e.db.queryForObject("select count(*) from job_history where job_id=? and action_name='RECEIPT'",Integer.class,job));
 }
 @Test void competingClaimsAndStaleLease()throws Exception{
  String job=stage("first");
  e.db.update("update routes set lease_until=0 where id=?",rid);
  assertThrows(IllegalStateException.class,()->worker.run(job,null));
  try(var threads=Executors.newFixedThreadPool(8)){
   var start=new CountDownLatch(1);
   var results=new ArrayList<Future<?>>();
   for(int i=0;i<8;i++)results.add(threads.submit(()->{start.await();e.runner.run(rid,null);return true;}));
   start.countDown();for(var f:results)f.get(10,TimeUnit.SECONDS);
  }
  assertEquals("DONE",status(job));
  assertEquals(1,e.db.queryForObject("select attempts from transfer_jobs where job_id=?",Integer.class,job));
 }
 @Test void interruptedSendRecoveredAndSourceReplacementKept()throws Exception{
  Path p=e.folder((String)route.get("SOURCE")).resolve("order.txt");Files.writeString(p,"unique payload");
  String job=stage(TransferWorker.generation(p));
  Files.writeString(p,"replacement");
  e.db.update("update transfer_jobs set state='RUNNING' where job_id=?",job);
  worker.recover();worker.drain();
  assertEquals("DONE",status(job));assertEquals("replacement",Files.readString(p));
 }
 @Test void retryBudgetAndBackoff()throws Exception{
  assertEquals(5000,JobStore.backoff(1));assertEquals(10000,JobStore.backoff(2));assertEquals(300000,JobStore.backoff(12));
  route.put("DEST","file:retry");
  worker=new TransferWorker(e,route,"owner");
  var dir=e.folder("file:retry");
  String job=stage("temp");
  for(int i=1;i<=e.maxAttempts;i++){
   Files.writeString(dir.resolve(".relay-"+job),"partial");
   e.db.update("update transfer_jobs set next_try=0 where job_id=?",job);
   assertEquals(i==e.maxAttempts?"DEAD":"RETRY",worker.run(job,null));
   if(i<e.maxAttempts)assertEquals("RETRY",worker.run(job,null));
  }
  assertEquals(e.maxAttempts,e.db.queryForObject("select attempts from transfer_jobs where job_id=?",Integer.class,job));
  assertEquals("DEAD",status(job));
 }
}
