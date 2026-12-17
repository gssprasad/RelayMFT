package mft;

import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Short CAS claims and independent heartbeats keep network calls off the scheduler. */
final class RouteRunner implements AutoCloseable {
 private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RouteRunner.class);
 static final long TTL=60_000L;
 final Engine engine;
 final JdbcTemplate db;
 final ExecutorService workers;
 final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor();
 final ExecutorService subscribers=Executors.newVirtualThreadPerTaskExecutor();
 final Set<Long> listening=ConcurrentHashMap.newKeySet();
 final Set<Long> queued=ConcurrentHashMap.newKeySet();
 final Map<Long,String> owners=new ConcurrentHashMap<>();
 volatile boolean closing;
 RouteRunner(Engine e){
  engine=e;db=e.db;
  workers=new ThreadPoolExecutor(e.workers,e.workers,0,TimeUnit.SECONDS,new PriorityBlockingQueue<>());
  heartbeat.scheduleWithFixedDelay(this::renew,10,10,TimeUnit.SECONDS);
 }
 static final java.util.concurrent.atomic.AtomicLong sequence=new java.util.concurrent.atomic.AtomicLong();
 record Task(int priority,long order,Runnable body) implements Runnable,Comparable<Task>{
  public void run(){body.run();}
  public int compareTo(Task other){return priority==other.priority?Long.compare(order,other.order):Integer.compare(other.priority,priority);}
 }
 void renew(){
  owners.forEach((route,token)->{
   try{
    long now=System.currentTimeMillis();
    db.update("update routes set lease_until=? where id=? and lease_id=? and lease_until>?",now+TTL,route,token,now);
   }catch(Exception ex){LOG.error("Lease renewal failed for route {}",route,ex);}
  });
 }
 List<Long> due(String arrival){
  long now=System.currentTimeMillis();
  if(arrival!=null)return db.queryForList("select id from routes where source=? and active=1 and cron_expr is null and (seconds=0 or watch_arrivals=1) and blocked_until<=?",Long.class,arrival,now);
  return db.queryForList("""
   select r.id from routes r where r.active=1 and r.blocked_until<=? and r.lease_until<=? and
   (r.due<=? or exists (select 1 from transfer_jobs j where j.route_id=r.id and
      (j.state='RUNNING' or (j.state in ('READY','RETRY') and j.next_try<=?)))) order by r.priority desc,r.due,r.id
   """,Long.class,now,now,now,now);
 }
 void submit(String arrival){
  if(closing)return;
  for(long id:due(arrival)){
   if(!queued.add(id))continue;
   var spec=db.queryForMap("select source,seconds,cron_expr,priority from routes where id=?",id);
   (LiveReceiver.enabled(spec)?subscribers:workers).execute(new Task((Integer)spec.get("PRIORITY"),sequence.incrementAndGet(),()->{
    try{if(!closing)run(id,arrival);}
    catch(Exception ex){LOG.error("Worker failed for route {}",id,ex);}
    finally{queued.remove(id);}
   }));
  }
 }
 void runInline(){for(long id:due(null))run(id,null);}
 void run(long id,String arrival){
  String token=UUID.randomUUID().toString();
  long now=System.currentTimeMillis();
  if(db.update("update routes set lease_id=?,lease_until=? where id=? and active=1 and lease_until<=? and blocked_until<=?",token,now+TTL,id,now,now)!=1)return;
  owners.put(id,token);
  try{
   var r=db.queryForMap("select * from routes where id=?",id);
   if(!Boolean.TRUE.equals(r.get("ACTIVE")))return;
   var worker=new TransferWorker(engine,r,token);
   worker.recover();
   if(engine.scheduler&&LiveReceiver.enabled(r)){
    new LiveReceiver(this,worker).listen();return;
   }
   boolean event=arrival!=null&&arrival.equals(r.get("SOURCE"))&&r.get("CRON_EXPR")==null&&
    ((Integer)r.get("SECONDS")==0||Boolean.TRUE.equals(r.get("WATCH_ARRIVALS")));
   boolean scheduled=(Long)r.get("DUE")<=now;
   boolean returnRetry=db.queryForObject("select count(*) from transfer_jobs where route_id=? and kind='RETURN' and state in ('READY','RETRY') and next_try<=?",Integer.class,id,now)>0;
   boolean last=(Long)r.get("DUE")==Long.MAX_VALUE;
   Long next=null;
   if(scheduled&&r.get("CRON_EXPR")!=null){
    var t=Timing.from(r);
    var upcoming=t.upcoming(now,1);
    last=upcoming.isEmpty();
    if(!last)next=upcoming.getFirst();
    if(t.endDate()!=null&&java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.of(t.zone())).toLocalDate().isAfter(t.endDate()))scheduled=false;
   }else if(scheduled)next=now+(Integer)r.get("SECONDS")*1000L;
   // Drain pending snapshots even if the source service is currently offline.
   if(!returnRetry)worker.drain();
   if(db.queryForObject("select blocked_until from routes where id=?",Long.class,id)>System.currentTimeMillis())return;
   if(scheduled||event||returnRetry)worker.discover();
   worker.drain();
   worker.fence();
   if(last){
    int waiting=db.queryForObject("select count(*) from transfer_jobs where route_id=? and state in ('READY','RUNNING','RETRY')",Integer.class,id);
    if(waiting==0)db.update("update routes set active=0,due=0 where id=? and lease_id=?",id,token);
    else db.update("update routes set due=? where id=? and lease_id=?",Long.MAX_VALUE,id,token);
   }
   else if(next!=null)db.update("update routes set due=? where id=? and lease_id=? and due=?",next,id,token,r.get("DUE"));
   db.update("update routes set fault_count=0,blocked_until=0,last_fault=null where id=? and lease_id=? and blocked_until<=?",id,token,now);
  }catch(Exception error){
   if(Database.contention(error)){LOG.info("Route {} will run again after database contention",id);return;}
   Throwable cause=error;while(cause.getCause()!=null)cause=cause.getCause();
   int n=db.queryForObject("select fault_count from routes where id=?",Integer.class,id)+1;
   String reason=cause.getClass().getSimpleName()+(cause instanceof java.sql.SQLException ex?" SQL state "+ex.getSQLState()+" code "+ex.getErrorCode():"");
   long at=System.currentTimeMillis();
   db.update("update routes set fault_count=?,blocked_until=?,last_fault=? where id=? and lease_id=?",n,at+JobStore.backoff(n),reason,id,token);
   db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'FAILED',0)",at,id,"Source check · "+reason+JobStore.describe(error));
   if(n==3)engine.notices.route(id,reason);
   LOG.warn("Route {} check {} failed: {}",id,n,reason);
  }finally{
   owners.remove(id,token);
   db.update("update routes set lease_until=0,lease_id=null where id=? and lease_id=?",id,token);
  }
 }
 public void close(){
  closing=true;workers.shutdown();subscribers.shutdown();
  try{if(!workers.awaitTermination(20,TimeUnit.SECONDS))workers.shutdownNow();}
  catch(InterruptedException ex){workers.shutdownNow();Thread.currentThread().interrupt();}
  try{if(!subscribers.awaitTermination(12,TimeUnit.SECONDS))subscribers.shutdownNow();}catch(InterruptedException ex){Thread.currentThread().interrupt();}
  heartbeat.shutdownNow();
 }
}
