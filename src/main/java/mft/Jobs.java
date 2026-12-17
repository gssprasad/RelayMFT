package mft;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.Authentication;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/jobs")
class Jobs {
 final Engine engine;
 Jobs(Engine engine){this.engine=engine;}
 @GetMapping Object list(@RequestParam(defaultValue="ALL") String state,@RequestParam(defaultValue="") String q,
                        @RequestParam(defaultValue="0") int offset){
  App.check(offset>=0&&q.length()<=200);
  String filter=" where (job_id like ? or trace_id like ? or item like ?)";
  List<Object> params=new ArrayList<>(Collections.nCopies(3,"%"+q+"%"));
  if(state.equals("ATTENTION"))filter+=" and state in ('DEAD','REVIEW','RETRY')";
  else if(state.equals("CANCELLED"))filter+=" and phase='CANCELLED'";
  else if(!state.equals("ALL")){filter+=" and state=? and phase<>'CANCELLED'";params.add(state);}
  int count=engine.db.queryForObject("select count(*) from transfer_jobs"+filter,Integer.class,params.toArray());
  params.add(offset);
  var rows=engine.db.queryForList("select "+JobStore.FIELDS+" from transfer_jobs"+filter+" order by updated_at desc,job_id offset ? rows fetch next 25 rows only",params.toArray());
  return Map.of("rows",rows,"count",count,"workers",engine.workers,"limit",engine.maxAttempts,
   "stats",engine.db.queryForList("select case when phase='CANCELLED' then 'CANCELLED' else state end as STATE,count(*) as TOTAL from transfer_jobs group by case when phase='CANCELLED' then 'CANCELLED' else state end"),
   "blocked",engine.db.queryForList("select ID,SOURCE,BLOCKED_UNTIL,LAST_FAULT,FAULT_COUNT from routes where active=1 and fault_count>0"));
 }
 static final String PROBLEMS="(e.item like 'Source check%' or e.item like 'Notification %')";
 String path(String endpoint,String name,Map<String,String> addresses){
  String address=Catalog.address(endpoint);
  if(endpoint.startsWith("file:"))return engine.root.toAbsolutePath().normalize().resolve(address)+"/"+name;
  if(endpoint.contains("/"))address=addresses.getOrDefault(address,address);
  return Catalog.folder(endpoint)?address+(address.endsWith("/")?"":"/")+name:address;
 }
 @GetMapping("/activity") Object activity(@RequestParam(defaultValue="") String q){
  App.check(q.length()<=200);
  String like="%"+q+"%";
  var addresses=new HashMap<String,String>();
  engine.db.query("select server_id,location_id,address_name from relay_locations",(org.springframework.jdbc.core.RowCallbackHandler)rs->addresses.put(rs.getString(1)+"/"+rs.getString(2),rs.getString(3)));
  var jobs=engine.db.queryForList("select top 200 "+Arrays.stream(JobStore.FIELDS.split(",")).map(f->"j."+f).collect(java.util.stream.Collectors.joining(","))+
   ",r.SOURCE,r.MODE,r.RETIRED,r.ACTIVE,r.VERSION_FILES from transfer_jobs j join routes r on r.id=j.route_id where j.item like ? or r.source like ? or j.delivery_to like ? or j.job_id like ? or j.trace_id like ? or j.fault like ? order by j.updated_at desc,j.job_id",
   like,like,like,like,like,like);
  for(var row:jobs){
   String item=(String)row.get("ITEM"),target=Objects.toString(row.get("DELIVERY_TO"),"");
   String saved=Catalog.folder(target)?TransferWorker.version(row,item,(String)row.get("JOB_ID")):item;
   row.put("SAVED_AS",saved);
   row.put("SOURCE_PATH",path((String)row.get("SOURCE"),item,addresses));
   row.put("TARGET_PATH",target.isEmpty()?"":path(target,saved,addresses));
  }
  long since=System.currentTimeMillis()-7*86_400_000L;
  var problems=engine.db.queryForList("select top 50 e.ROUTE as ROUTE_ID,e.ITEM,max(e.stamp) as LAST_SEEN,min(e.stamp) as FIRST_SEEN,count(*) as TIMES,r.SOURCE,r.DEST,r.TARGETS,r.RETIRED,r.ACTIVE,r.FAULT_COUNT from events e join routes r on r.id=e.route where "+PROBLEMS+" and e.stamp>? and (e.item like ? or r.source like ?) group by e.route,e.item,r.source,r.dest,r.targets,r.retired,r.active,r.fault_count order by max(e.stamp) desc",since,like,like);
  for(var row:problems)row.put("SOURCE_PATH",path((String)row.get("SOURCE"),"",addresses).replaceAll("(?<=.)/$",""));
  return Map.of("jobs",jobs,"problems",problems);
 }
 @GetMapping("/{id}") Object history(@PathVariable String id){
  return engine.db.queryForList("select STAMP,ACTION_NAME,ACTOR,DETAIL from job_history where job_id=? order by id",id);
 }
 record Batch(List<String> ids,String reason){}
 @PostMapping("/bulk-retry") void bulk(@RequestBody Batch request,Authentication auth){
  App.check(request.ids()!=null&&!request.ids().isEmpty()&&request.ids().size()<=25);
  engine.tx.executeWithoutResult(s->{
   for(String id:new LinkedHashSet<>(request.ids()))decide(id,new Decision("RETRY",request.reason()),auth);
  });
 }
 record Decision(String action,String reason){}
 @PostMapping("/{id}") void decide(@PathVariable String id,@RequestBody Decision request,Authentication auth){
  App.check(request.reason()!=null&&request.reason().trim().length()>=4&&request.reason().length()<=180);
  String action=request.action();
  boolean review=Set.of("CONFIRM_RECEIPT","CONFIRM_ABSENT").contains(action);
  if(review&&auth.getAuthorities().stream().noneMatch(a->a.getAuthority().equals("ROLE_ADMIN")))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
  boolean cancel="CANCEL".equals(action);
  if(cancel&&auth.getAuthorities().stream().noneMatch(a->a.getAuthority().equals("ROLE_ADMIN")))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
  App.check(review||cancel||"RETRY".equals(action));
  String reason=request.reason().trim().replaceAll("[\\p{Cntrl}]"," ");
  if(cancel)cancel(id,auth.getName(),reason);else replay(id,action,auth.getName(),reason);
 }
 void cancel(String id,String actor,String reason){
  engine.tx.executeWithoutResult(s->{
   var ids=engine.db.queryForList("select j.job_id from transfer_jobs j join transfer_jobs c on c.job_id=? where j.job_id=c.job_id or (c.phase='ASSEMBLING' and j.phase='ASSEMBLING' and j.group_id=c.group_id)",String.class,id);
   long now=System.currentTimeMillis();
   for(String item:ids){
    if(engine.db.update("update transfer_jobs set state='DONE',phase='CANCELLED',next_try=0,updated_at=?,fault='Cancelled by administrator' where job_id=? and state in ('READY','RETRY','DEAD','REVIEW')",now,item)!=1)
     throw new ResponseStatusException(HttpStatus.CONFLICT,"Job is running or already closed");
    engine.jobs.log(item,"CANCELLED",actor,reason);
   }
   if(ids.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND);
   String trace=engine.db.queryForObject("select trace_id from transfer_jobs where job_id=?",String.class,id);
   if(engine.db.update("update flows set problem='CANCELLED · by administrator' where trace_id=? and confirmed is null",trace)>0)
    TraceLog.add(engine.db,trace,"CANCELLED","Transfer cancelled by administrator");
  });
 }
 void replay(String id,String action,String actor,String reason){
  engine.tx.executeWithoutResult(s->{
   boolean review=!"RETRY".equals(action);
   boolean received="CONFIRM_RECEIPT".equals(action);
   String clause=review?"state='REVIEW' and phase='PUBLISHING'":"state in ('DEAD','RETRY') and phase in ('SEND','LINKING','CLEANUP','QUARANTINE')";
   String phase=review?(received?"'CLEANUP'":"'SEND'"):"phase";
   long now=System.currentTimeMillis();
   int n=engine.db.update("update transfer_jobs set state='READY',attempts=0,phase="+phase+",fault=null,next_try=0,updated_at=? where job_id=? and (snapshot_data is not null or kind in ('STREAM','MQ_OUT','MQ_IN')) and "+clause,now,id);
   if(n!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"Job already changed or cannot be replayed");
   var row=engine.db.queryForMap("select trace_id,route_id,item,input_bytes from transfer_jobs where job_id=?",id);
   String trace=(String)row.get("TRACE_ID");
   engine.jobs.log(id,action,actor,reason);
   if(received){
    if(engine.jobs.last(id))engine.db.update("update flows set confirmed=? where trace_id=? and route_id=?",now,trace,row.get("ROUTE_ID"));
    engine.db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'DELIVERED',?)",now,row.get("ROUTE_ID"),row.get("ITEM"),row.get("INPUT_BYTES"));
   }
   if(engine.db.update("update flows set problem=null where trace_id=?",trace)>0)
    TraceLog.add(engine.db,trace,action,"Operator requested "+(received?"receipt reconciliation":"recovery"));
  });
 }
}
