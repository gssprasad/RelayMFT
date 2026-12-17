package mft;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static mft.App.check;

@RestController
class Operations {
 static final LongAdder delivered=new LongAdder(),failed=new LongAdder(),bytes=new LongAdder(),millis=new LongAdder();
 final Engine e;
 final javax.sql.DataSource source;
 @Value("${relay.metrics-token:}") String token;
 @Value("${relay.min-free-mb:512}") long minimum;
 volatile long beat=System.currentTimeMillis(),cachedUntil;
 volatile String cached="";
 Operations(Engine engine,javax.sql.DataSource source){e=engine;this.source=source;}
 @Scheduled(fixedDelay=5000) void beat(){beat=System.currentTimeMillis();}
 @GetMapping("/health/live") ResponseEntity<Map<String,Object>> live(){
  boolean ok=System.currentTimeMillis()-beat<120_000;
  return ResponseEntity.status(ok?200:503).body(Map.of("status",ok?"UP":"DOWN"));
 }
 @GetMapping("/health/ready") ResponseEntity<Map<String,Object>> ready(){
  var parts=new LinkedHashMap<String,Object>();
  boolean db,storage,space;
  try{db=e.db.queryForObject("select 1",Integer.class)==1;}catch(RuntimeException ex){db=false;}
  try{
   Path probe=Files.createTempFile(e.root,".probe-",".tmp");Files.delete(probe);storage=true;
   space=Files.getFileStore(e.root).getUsableSpace()>=minimum*1024*1024;
  }catch(java.io.IOException ex){storage=false;space=false;}
  boolean ok=db&&storage&&space&&!e.runner.closing;
  parts.put("status",ok?"UP":"DOWN");parts.put("database",db);parts.put("storage",storage);parts.put("freeSpace",space);
  return ResponseEntity.status(ok?200:503).body(parts);
 }
 @GetMapping(value="/metrics",produces="text/plain;version=0.0.4;charset=utf-8") String metrics(@RequestHeader(value="Authorization",required=false) String header){
  if(token.length()<16)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  if(header==null||!java.security.MessageDigest.isEqual(header.getBytes(),("Bearer "+token).getBytes()))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
  long now=System.currentTimeMillis();
  if(now>cachedUntil)synchronized(this){if(now>cachedUntil){cached=database(now);cachedUntil=now+10_000;}}
  var out=new StringBuilder(cached);
  line(out,"relay_deliveries_total","counter","Deliveries finished by this instance",delivered.sum());
  line(out,"relay_failures_total","counter","Transfers that stopped for attention on this instance",failed.sum());
  line(out,"relay_delivered_bytes_total","counter","Bytes delivered by this instance",bytes.sum());
  line(out,"relay_delivery_seconds_total","counter","Time from pickup to delivery, summed",millis.sum()/1000.0);
  line(out,"relay_workers_busy","gauge","Busy transfer workers",((java.util.concurrent.ThreadPoolExecutor)e.runner.workers).getActiveCount());
  line(out,"relay_workers_waiting","gauge","Routes waiting for a worker",((java.util.concurrent.ThreadPoolExecutor)e.runner.workers).getQueue().size());
  line(out,"relay_workers_max","gauge","Configured transfer workers",e.workers);
  line(out,"relay_listeners","gauge","Open queue listeners",e.runner.listening.size());
  var memory=Runtime.getRuntime();
  line(out,"relay_heap_used_bytes","gauge","Heap in use",memory.totalMemory()-memory.freeMemory());
  line(out,"relay_heap_max_bytes","gauge","Heap limit",memory.maxMemory());
  if(source instanceof HikariDataSource pool&&pool.getHikariPoolMXBean()!=null){
   line(out,"relay_db_connections_active","gauge","Database connections in use",pool.getHikariPoolMXBean().getActiveConnections());
   line(out,"relay_db_connections_waiting","gauge","Threads waiting for a database connection",pool.getHikariPoolMXBean().getThreadsAwaitingConnection());
  }
  try{line(out,"relay_storage_free_bytes","gauge","Free space for files",Files.getFileStore(e.root).getUsableSpace());}catch(java.io.IOException ex){}
  return out.toString();
 }
 static void head(StringBuilder out,String name,String type,String help){out.append("# HELP ").append(name).append(' ').append(help).append("\n# TYPE ").append(name).append(' ').append(type).append('\n');}
 static void line(StringBuilder out,String name,String type,String help,Number value){head(out,name,type,help);out.append(name).append(' ').append(value).append('\n');}
 String database(long now){
  var out=new StringBuilder();
  head(out,"relay_jobs","gauge","Open transfer jobs by state");
  var counts=new TreeMap<>(Map.of("READY",0L,"RUNNING",0L,"RETRY",0L,"DEAD",0L,"REVIEW",0L));
  for(var row:e.db.queryForList("select state as STATE,count(*) as TOTAL from transfer_jobs where state<>'DONE' group by state"))counts.put((String)row.get("STATE"),((Number)row.get("TOTAL")).longValue());
  counts.forEach((state,total)->out.append("relay_jobs{state=\"").append(state.toLowerCase(Locale.ROOT)).append("\"} ").append(total).append('\n'));
  Long oldest=e.db.queryForObject("select min(j.created_at) from transfer_jobs j join routes r on r.id=j.route_id where r.active=1 and j.state in ('READY','RETRY','RUNNING')",Long.class);
  line(out,"relay_oldest_open_seconds","gauge","Age of the oldest unfinished transfer on an active route",oldest==null?0:(now-oldest)/1000);
  line(out,"relay_routes_active","gauge","Active routes",e.db.queryForObject("select count(*) from routes where active=1 and retired=0",Long.class));
  line(out,"relay_routes_failing","gauge","Active routes that cannot reach their source or target",e.db.queryForObject("select count(*) from routes where active=1 and retired=0 and fault_count>=3",Long.class));
  line(out,"relay_agents_offline","gauge","File transfer agents without contact for 3 minutes",Agents.offline(e.db));
  line(out,"relay_notifications_waiting","gauge","Notifications not yet accepted",e.db.queryForObject("select count(*) from notices",Long.class));
  return out.toString();
 }
 static final Map<String,Integer> MINIMUM=Map.of("history_days",7,"audit_days",30,"archive_days",1);
 int setting(String key){
  var rows=e.db.queryForList("select setting_value from relay_settings where setting_key=?",Long.class,key);
  return rows.isEmpty()?0:rows.getFirst().intValue();
 }
 void put(String key,long value){
  if(e.db.update("update relay_settings set setting_value=? where setting_key=?",value,key)==0)e.db.update("insert into relay_settings(setting_key,setting_value) values(?,?)",key,value);
 }
 @GetMapping("/api/settings") Map<String,Integer> settings(){
  var result=new TreeMap<String,Integer>();MINIMUM.keySet().forEach(k->result.put(k,setting(k)));return result;
 }
 @PostMapping("/api/settings") void save(@RequestBody Map<String,Integer> values){
  check(MINIMUM.keySet().equals(values.keySet()));
  values.forEach((key,days)->check(days!=null&&(days==0||days>=MINIMUM.get(key)&&days<=3650)));
  e.tx.executeWithoutResult(s->{values.forEach(this::put);e.catalog.audit("Change retention","Settings",new TreeMap<>(values).toString());});
 }
 @Scheduled(fixedDelay=600_000,initialDelay=120_000) void scheduled(){if(e.scheduler){sweep();purge();}}
 void sweep(){
  long old=System.currentTimeMillis()-86_400_000L;
  Path spool=StreamCopy.spool(e);
  try{
   if(Files.isDirectory(spool))try(var files=Files.newDirectoryStream(spool)){for(Path p:files){
    String id=p.getFileName().toString().split("\\.")[0];
    if(e.db.queryForObject("select count(*) from transfer_jobs where job_id=? and state<>'DONE'",Integer.class,id)==0&&Files.getLastModifiedTime(p).toMillis()<old)Files.deleteIfExists(p);
   }}
   try(var files=Files.find(e.root,FileOps.DEPTH,(p,a)->a.isRegularFile()&&p.getFileName().toString().matches("\\.upload-[0-9]+\\.tmp")&&a.lastModifiedTime().toMillis()<old)){for(Path p:(Iterable<Path>)files::iterator)Files.deleteIfExists(p);}
  }catch(java.io.IOException|java.io.UncheckedIOException ex){org.slf4j.LoggerFactory.getLogger(Operations.class).warn("Temporary file clean-up stopped: {}",ex.toString());}
 }
 void purge(){
  long now=System.currentTimeMillis();
  int history=setting("history_days"),audit=setting("audit_days"),archive=setting("archive_days");
  if(history+audit+archive==0)return;
  if(e.db.update("update relay_settings set setting_value=? where setting_key='purge_claim' and setting_value<?",now,now-540_000)==0){
   if(e.db.queryForObject("select count(*) from relay_settings where setting_key='purge_claim'",Integer.class)>0)return;
   try{e.db.update("insert into relay_settings(setting_key,setting_value) values('purge_claim',?)",now);}catch(org.springframework.dao.DuplicateKeyException raced){return;}
  }
  long removed=0;
  if(history>0){
   long cut=now-history*86_400_000L;
   for(int n=0;n<40;n++){
    var ids=e.db.queryForList("""
      select top 250 j.job_id from transfer_jobs j join routes r on r.id=j.route_id where j.state='DONE' and j.updated_at<?
      and (r.retired=1 or (r.disposition<>'LEAVE' and j.phase<>'CANCELLED'))
      and not exists(select 1 from transfer_jobs o where o.group_id=j.group_id and (o.state<>'DONE' or o.updated_at>=?)) order by j.updated_at
      """,String.class,cut,cut);
    if(ids.isEmpty())break;
    e.tx.executeWithoutResult(s->{
     for(String table:List.of("job_history","transfer_jobs"))e.db.batchUpdate("delete from "+table+" where job_id=?",ids,250,(ps,id)->ps.setString(1,id));
     for(String table:List.of("chunk_receipts","group_parts"))e.db.batchUpdate("delete from "+table+" where group_id=? and not exists(select 1 from transfer_jobs where group_id=?)",ids,250,(ps,id)->{ps.setString(1,id);ps.setString(2,id);});
    });
    removed+=ids.size();
   }
   drop("events","id","stamp<?",cut);drop("ai_messages","id","stamp<?",cut);drop("ai_suggestions","id","stamp<?",cut);
   for(int n=0;n<40;n++){
    var ids=e.db.queryForList("select top 250 f.trace_id from flows f where f.received<? and not exists(select 1 from transfer_jobs j where j.trace_id=f.trace_id) order by f.received",String.class,cut);
    if(ids.isEmpty())break;
    e.tx.executeWithoutResult(s->{for(String table:List.of("flow_log","flows"))e.db.batchUpdate("delete from "+table+" where trace_id=?",ids,250,(ps,id)->ps.setString(1,id));});
   }
  }
  if(audit>0)drop("file_audit","id","stamp<?",now-audit*86_400_000L);
  int files=archive>0?archive(now-archive*86_400_000L):0;
  if(removed+files>0)org.slf4j.LoggerFactory.getLogger(Operations.class).info("Retention removed {} transfer records and {} archived files",removed,files);
 }
 void drop(String table,String id,String where,long cut){
  for(int n=0;n<40;n++)if(e.db.update("delete from "+table+" where "+id+" in (select top 1000 "+id+" from "+table+" where "+where+" order by "+id+")",cut)==0)break;
 }
 int archive(long cut){
  Path base=e.root.toAbsolutePath().normalize().getParent().resolve("archive");int count=0;
  if(!Files.isDirectory(base,LinkOption.NOFOLLOW_LINKS))return 0;
  try(var routes=Files.newDirectoryStream(base,p->p.getFileName().toString().matches("[0-9]+")&&Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))){
   for(Path route:routes)try(var jobs=Files.newDirectoryStream(route,p->p.getFileName().toString().matches("[0-9a-f-]{36}")&&Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))){
    for(Path job:jobs){
     if(Files.getLastModifiedTime(job,LinkOption.NOFOLLOW_LINKS).toMillis()>=cut)continue;
     List<Path> tree;
     try(var found=Files.walk(job)){tree=new ArrayList<>(found.toList());}
     Collections.reverse(tree);
     for(Path entry:tree){
      if(Files.isRegularFile(entry,LinkOption.NOFOLLOW_LINKS)){Files.delete(entry);count++;}
      else if(Files.isDirectory(entry,LinkOption.NOFOLLOW_LINKS))try{Files.delete(entry);}catch(DirectoryNotEmptyException kept){}
     }
    }
   }
  }catch(java.io.IOException ex){org.slf4j.LoggerFactory.getLogger(Operations.class).warn("Archive retention stopped: {}",ex.toString());}
  return count;
 }
}
