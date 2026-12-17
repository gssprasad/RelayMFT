package mft;
import java.nio.file.*;
import java.util.*;
import java.security.SecureRandom;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.apache.camel.*;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.annotation.*;
import static mft.App.check;

@RestController
class Engine {
 final JdbcTemplate db;
 final TransactionTemplate tx;
 final CamelContext camel=new DefaultCamelContext();
 ProducerTemplate producer;
 Path root=Path.of("data/files");
 final byte[] key=Base64.getDecoder().decode(System.getenv("MFT_KEY"));
 Engine(JdbcTemplate db,TransactionTemplate tx){this.db=db;this.tx=tx;}
 WatchService watcher;
 final Set<Path> watched=new HashSet<>();
 void watch(String source)throws Exception{
  if(source.startsWith("file:")){
   Path dir=folder(source);
   if(watched.add(dir))dir.register(watcher,StandardWatchEventKinds.ENTRY_CREATE,StandardWatchEventKinds.ENTRY_MODIFY);
  }
 }
 JobStore jobs;
 Catalog catalog;
 RouteRunner runner;
 Notices notices;
 @org.springframework.beans.factory.annotation.Value("${relay.max-attempts:5}") int maxAttempts;
 @org.springframework.beans.factory.annotation.Value("${relay.workers:4}") int workers;
 @org.springframework.beans.factory.annotation.Value("${relay.chunk-timeout-minutes:60}") int chunkTimeout;
 @org.springframework.beans.factory.annotation.Value("${relay.scheduler:true}") boolean scheduler;
 @PostConstruct void start()throws Exception{
  check(maxAttempts>=1&&maxAttempts<=20&&workers>=1&&workers<=64&&chunkTimeout>=1);
  notices=new Notices(db);
  jobs=new JobStore(this);
  catalog=new Catalog(this);catalog.bootstrap();
  runner=new RouteRunner(this);
  check(key.length==32);
  Files.createDirectories(root);
  watcher=FileSystems.getDefault().newWatchService();
  for(String src:db.queryForList("select source from routes where retired=0 and cron_expr is null and (seconds=0 or watch_arrivals=1)",String.class))watch(src);
  camel.addRoutes(new RouteBuilder(){public void configure(){
   from("direct:transfer").routeId("managed-delivery")
    .process(exchange->{
     var m=exchange.getMessage();
     m.setBody(transform(m.getBody(byte[].class),m.getHeader("mode",String.class),m.getHeader("iv",byte[].class)));
    });
  }});
  camel.start();producer=camel.createProducerTemplate();
  Thread.startVirtualThread(()->{
   try{
    while(true){
     WatchKey k=watcher.take();k.pollEvents();k.reset();
     Thread.sleep(2100);
     try{if(scheduler)runner.submit("file:"+((Path)k.watchable()).getFileName());}
     catch(RuntimeException error){org.slf4j.LoggerFactory.getLogger(Engine.class).warn("Arrival check deferred to next scan",error);}
    }
   }catch(InterruptedException|ClosedWatchServiceException done){return;}
  });
 }
 @PreDestroy void close()throws Exception{watcher.close();runner.close();camel.stop();}
 byte[] transform(byte[] b,String mode)throws Exception{
  return transform(b,mode,new SecureRandom().generateSeed(12));
 }
 byte[] transform(byte[] b,String mode,byte[] nonce)throws Exception{
  if(mode.equals("PLAIN"))return b;
  if(mode.startsWith("PGP_"))return OpenPgp.apply(this,mode,b);
  check(mode.equals("ENCRYPT")||mode.equals("DECRYPT"));
  if(mode.equals("DECRYPT")&&b.length<28)throw new java.security.GeneralSecurityException("Invalid envelope");
  boolean enc=mode.equals("ENCRYPT");
  var managed=PayloadKeys.apply(this,b,enc,false,nonce);
  if(managed!=null)return managed;
  byte[] iv=enc?nonce:Arrays.copyOf(b,12);
  Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
  c.init(enc?1:2,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
  if(!enc)return c.doFinal(b,12,b.length-12);
  return java.nio.ByteBuffer.allocate(b.length+28).put(iv).put(c.doFinal(b)).array();
 }
 Path folder(String endpoint)throws Exception{
  Path p=root.resolve(endpoint.substring(5));
  if(Files.isSymbolicLink(p))throw new java.io.IOException();
  return Files.createDirectories(p);
 }
 record RouteSpec(String source,String dest,String mode,int seconds,String mask,String disposition,boolean watchArrivals,String cron,String zone,java.time.LocalDate startDate,java.time.LocalDate endDate,long rateKib,boolean markerRequired,boolean versionFiles,List<String> destinations,boolean relayChunks,int priority,RouteOptions options){
  RouteSpec(String source,String dest,String mode,int seconds,String mask,String disposition,boolean watch,String cron,String zone,java.time.LocalDate start,java.time.LocalDate end,long rate,boolean marker,boolean version,List<String> destinations,boolean chunks){
   this(source,dest,mode,seconds,mask,disposition,watch,cron,zone,start,end,rate,marker,version,destinations,chunks,0,null);
  }
  RouteSpec(String source,String dest,String mode,int seconds,String mask,String disposition,boolean watch,String cron,String zone,java.time.LocalDate start,java.time.LocalDate end,long rate,boolean marker,boolean version,List<String> destinations){
   this(source,dest,mode,seconds,mask,disposition,watch,cron,zone,start,end,rate,marker,version,destinations,false);
  }
  RouteSpec(String source,String dest,String mode,int seconds,String mask,String disposition,boolean watch,String cron,String zone,java.time.LocalDate start,java.time.LocalDate end,long rate,boolean marker,boolean version){
   this(source,dest,mode,seconds,mask,disposition,watch,cron,zone,start,end,rate,marker,version,null);
  }
  RouteSpec(String source,String dest,String mode,int seconds,String mask,String disposition,boolean watch,String cron,String zone,java.time.LocalDate start,java.time.LocalDate end,long rate){
   this(source,dest,mode,seconds,mask,disposition,watch,cron,zone,start,end,rate,false,false);
  }
  RouteSpec(String source,String dest,String mode,int seconds,String mask,String disposition){this(source,dest,mode,seconds,mask,disposition,false,null,null,null,null,0);}
  RouteSpec(String source,String dest,String mode,int seconds){this(source,dest,mode,seconds,"*","REMOVE");}
 }
 boolean matches(Map<String,Object> route,String item){
  String mask=(String)route.get("MASK");
  if(Boolean.TRUE.equals(route.get("MARKER_REQUIRED"))&&item.endsWith(".ready"))return false;
  return FileSystems.getDefault().getPathMatcher("glob:"+mask).matches(Path.of(item).getFileName());
 }
 @PostMapping("/api/routes") synchronized void create(@RequestBody RouteSpec r)throws Exception{
  var targets=r.destinations==null?List.of(r.dest):r.destinations;
  check(!targets.isEmpty()&&targets.size()<=24&&targets.getFirst().equals(r.dest)&&new HashSet<>(targets).size()==targets.size());
  var endpoints=new ArrayList<>(targets);endpoints.add(r.source);
  for(String x:endpoints){
   check(x!=null&&x.matches("(file|queue|ftps|sftp):[A-Za-z0-9_-]{1,64}|(ibm|rabbit|active):[A-Za-z0-9_.-]{1,100}|(ibm|rabbit|active|ftp|ftps|sftp):[a-z0-9_-]{1,32}/[a-z0-9_-]{1,32}"));
   if(x.startsWith("file:"))folder(x);
   else if(!x.startsWith("queue:"))catalog.resolve(x);
  }
  check(!r.markerRequired||Catalog.folder(r.source));
  check(!r.versionFiles||targets.stream().allMatch(Catalog::folder));
  boolean stream=endpoints.stream().allMatch(Catalog::folder)&&"PLAIN".equals(r.mode);
  boolean chunks=r.relayChunks&&r.source.startsWith("file:")&&targets.stream().allMatch(ChunkTransfer::broker)&&!"DECRYPT".equals(r.mode)&&!r.mode.startsWith("PGP_DECRYPT:");
  stream=stream||chunks;
  check(r.rateKib>=0&&r.rateKib<=1048576&&(stream||r.rateKib==0));
  check(r.seconds>=0);
  if(r.mode.startsWith("PGP_"))OpenPgp.load(this,r.mode);
  else check(Set.of("ENCRYPT","DECRYPT","PLAIN").contains(r.mode));

  String mask=r.mask==null?"*":r.mask;
  String disposition=r.disposition==null?"REMOVE":r.disposition;
  check(mask.matches("[A-Za-z0-9_.?* -]{1,100}")&&mask.chars().filter(c->c=='*').count()<=3);
  check(disposition.equals("REMOVE")||disposition.equals("ARCHIVE")&&r.source.startsWith("file:")||disposition.equals("LEAVE")&&Catalog.folder(r.source));
  var options=r.options==null?RouteOptions.NONE:r.options;
  options.validate(r.source,targets,r.mode,chunks,this);
  check(!options.overwrite()||!r.versionFiles);
  check(!options.subfolders()||r.rateKib==0);
  check(r.priority>=0&&r.priority<=9&&(!options.text()||r.rateKib==0));
  check(Catalog.folder(r.source)||mask.equals("*"));
  var graph=new HashMap<String,List<String>>();
  for(var row:db.queryForList("select source,dest,targets from routes where retired=0"))
   graph.put(catalog.canonical(row.get("SOURCE").toString()),Catalog.targets(row).stream().map(catalog::canonical).toList());
  String origin=catalog.canonical(r.source);
  check(!graph.containsKey(origin));
  var unique=targets.stream().map(catalog::canonical).distinct().toList();
  check(unique.size()==targets.size());
  var pending=new ArrayDeque<>(unique);var visited=new HashSet<String>();
  while(!pending.isEmpty()){
   var next=pending.remove();check(!next.equals(origin));
   if(visited.add(next))pending.addAll(graph.getOrDefault(next,List.of()));
  }
  check(!r.watchArrivals||r.source.startsWith("file:"));
  var t=new Timing(r.seconds,r.watchArrivals,r.cron,r.zone,r.startDate,r.endDate);
  long first=t.first();
  if(r.cron==null&&(r.seconds==0||r.watchArrivals))watch(r.source);
  db.update("insert into routes(source,dest,mode,seconds,mask,disposition,watch_arrivals,cron_expr,zone_id,start_on,end_on,due,rate_kib,marker_required,version_files,targets,relay_chunks,priority,options_data) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",r.source,r.dest,r.mode,r.seconds,mask,disposition,r.watchArrivals,t.cron(),t.zone(),Objects.toString(t.startDate(),null),Objects.toString(t.endDate(),null),first,r.rateKib,r.markerRequired,r.versionFiles,String.join(",",targets),chunks,r.priority,options.json());
  catalog.audit("Create route",r.source,String.join(",",targets));
 }
 // Retain the old route ID for receipts and audits. Never redirect a staged job.
 void retire(long id){
  int changed=db.update("""
    update routes set retired=1 where id=? and active=0 and retired=0 and lease_until=0
    and not exists(select 1 from transfer_jobs where route_id=? and state<>'DONE' and phase<>'REJECTED')
    and not exists(select 1 from flows f where f.route_id=? and f.verified is not null and f.confirmed is null
     and not exists(select 1 from transfer_jobs j where j.trace_id=f.trace_id and j.route_id=f.route_id and j.phase='CANCELLED'))
    """,id,id,id);
  if(changed!=1)throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT);
 }
 @PostMapping("/api/routes/{id}/delete") synchronized void delete(@PathVariable long id){retire(id);catalog.audit("Delete route","Routes","#"+id);}
 @PostMapping("/api/routes/{id}/edit") synchronized void edit(@PathVariable long id,@RequestBody RouteSpec r){
  tx.executeWithoutResult(s->{
   retire(id);
   try{create(r);}catch(RuntimeException ex){throw ex;}catch(Exception ex){throw new IllegalStateException(ex);}
   check(db.update("update routes set active=0,due=0 where source=? and retired=0",r.source)==1);
   catalog.audit("Edit route",r.source,"Replaced #"+id);
  });
 }
 @PostMapping("/api/schedule/preview") List<Long> preview(@RequestBody Timing t){
  return t.upcoming(System.currentTimeMillis(),5);
 }
 @PostMapping("/api/routes/{id}/schedule") synchronized void editTime(@PathVariable long id,@RequestBody Timing t)throws Exception{
  String source=db.queryForObject("select source from routes where id=? and retired=0",String.class,id);
  check(!t.watchArrivals()||source.startsWith("file:"));
  long due=t.first();
  if(t.cron()==null&&(t.seconds()==0||t.watchArrivals()))watch(source);
  db.update("update routes set seconds=?,watch_arrivals=?,cron_expr=?,zone_id=?,start_on=?,end_on=?,due=? where id=?",t.seconds(),t.watchArrivals(),t.cron(),t.zone(),Objects.toString(t.startDate(),null),Objects.toString(t.endDate(),null),due,id);
  catalog.audit("Edit schedule",source,"#"+id);
 }
 @PostMapping("/api/routes/{id}") synchronized void toggle(@PathVariable long id){
  var row=db.queryForMap("select * from routes where id=? and retired=0",id);
  long due=Boolean.TRUE.equals(row.get("ACTIVE"))?0:Timing.from(row).first();
  db.update("update routes set active=case when active=1 then 0 else 1 end,due=? where id=? and retired=0",due,id);
  catalog.audit(Boolean.TRUE.equals(row.get("ACTIVE"))?"Pause route":"Resume route",(String)row.get("SOURCE"),"#"+id);
 }
 @Scheduled(fixedDelay=1000,initialDelay=1500) void schedule(){if(scheduler)runner.submit(null);}
 @Scheduled(fixedDelay=60000,initialDelay=60000) void expireChunks(){if(scheduler)jobs.expireChunks(chunkTimeout);}
 @Scheduled(fixedDelay=2000,initialDelay=5000) void dispatchNotices(){if(scheduler&&notices.sender!=null)notices.dispatch();}
 void tick(){runner.runInline();}
 record Packet(long id,String item,byte[] body){}
}
