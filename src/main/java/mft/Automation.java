package mft;

import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static mft.App.check;

@RestController
class Automation {
 static final long DAY=86_400_000L;
 final Engine e;
 final SecureRandom random=new SecureRandom();
 Automation(Engine e){this.e=e;}
 @Bean @Order(2) SecurityFilterChain automationChain(HttpSecurity h)throws Exception{
  return h.securityMatcher("/automation/**").headers(App::headers).csrf(c->c.disable()).requestCache(c->c.disable()).logout(l->l.disable())
   .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)).authorizeHttpRequests(a->a.anyRequest().permitAll()).build();
 }
 static String digest(String token){try{return FileOps.hash(token.getBytes(StandardCharsets.UTF_8));}catch(Exception ex){throw new IllegalStateException(ex);}}
 record Caller(String name,Set<String> sources){
  void allow(String source){if(sources!=null&&!sources.contains(source))throw new ResponseStatusException(HttpStatus.FORBIDDEN);}
 }
 Caller caller(String header){
  long now=System.currentTimeMillis();
  var rows=header==null||!header.startsWith("Bearer ")?List.<Map<String,Object>>of():
   e.db.queryForList("select token_id,sources,used_ms from automation_tokens where digest=? and (expires_ms=0 or expires_ms>?)",digest(header.substring(7).trim()),now);
  if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
  var row=rows.getFirst();
  if(row.get("USED_MS")==null||(Long)row.get("USED_MS")<now-60_000)e.db.update("update automation_tokens set used_ms=? where token_id=?",now,row.get("TOKEN_ID"));
  return new Caller((String)row.get("TOKEN_ID"),row.get("SOURCES")==null?null:Set.of(row.get("SOURCES").toString().split(",")));
 }
 record Start(String source){}
 @PostMapping("/automation/run") ResponseEntity<Object> run(@RequestHeader(value="Authorization",required=false) String token,@RequestBody Start start){
  var caller=caller(token);check(start.source!=null);caller.allow(start.source);
  var rows=e.db.queryForList("select id,active from routes where source=? and retired=0",start.source);
  if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  long now=System.currentTimeMillis();
  if(!Boolean.TRUE.equals(rows.getFirst().get("ACTIVE"))||e.db.update("update routes set due=0 where id=? and active=1 and retired=0",rows.getFirst().get("ID"))!=1)
   throw new ResponseStatusException(HttpStatus.CONFLICT);
  e.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,'Start route',?,?,'')",now,"token:"+caller.name,start.source,"#"+rows.getFirst().get("ID"));
  return ResponseEntity.accepted().body(Map.of("source",start.source,"requested",now));
 }
 static String word(String state,String phase){
  return "CANCELLED".equals(phase)?"CANCELLED":switch(state){case "DONE"->"DELIVERED";case "DEAD"->"FAILED";case "REVIEW"->"REVIEW";case "RETRY"->"RETRYING";case "RUNNING"->"SENDING";default->"WAITING";};
 }
 @GetMapping("/automation/transfers") Object transfers(@RequestHeader(value="Authorization",required=false) String token,@RequestParam String source,@RequestParam(defaultValue="0") long since,@RequestParam(defaultValue="") String name){
  caller(token).allow(source);
  return e.db.query("select top 200 j.job_id,j.item,j.delivery_to,j.state,j.phase,j.input_bytes,j.digest,j.created_at,j.updated_at,j.fault from transfer_jobs j join routes r on r.id=j.route_id where r.source=? and j.created_at>=? and (?='' or j.item=?) order by j.created_at desc,j.job_id",(rs,n)->{
   var row=new LinkedHashMap<String,Object>();
   row.put("id",rs.getString(1));row.put("name",rs.getString(2));row.put("destination",rs.getString(3));row.put("state",word(rs.getString(4),rs.getString(5)));
   row.put("bytes",rs.getLong(6));row.put("sha256",rs.getString(7));row.put("created",rs.getLong(8));row.put("updated",rs.getLong(9));row.put("error",rs.getString(10));return row;
  },source,since,name,name);
 }
 @GetMapping("/api/automation-tokens") Object list(){return e.db.queryForList("select TOKEN_ID,SOURCES,CREATED_MS,EXPIRES_MS,USED_MS from automation_tokens order by token_id");}
 record Request(String name,List<String> sources,int days){}
 @PostMapping("/api/automation-tokens") Object create(@RequestBody Request r){
  check(r.name!=null&&r.name.matches("[a-z0-9][a-z0-9_-]{1,31}")&&r.days>=0&&r.days<=730);
  boolean all=r.sources==null;
  check(all||!r.sources.isEmpty()&&r.sources.stream().allMatch(s->s!=null&&s.matches("[A-Za-z0-9_.:/-]{1,100}")));
  String sources=all?null:String.join(",",new TreeSet<>(r.sources));
  check(all||sources.length()<=2000);
  byte[] raw=new byte[32];random.nextBytes(raw);
  String secret="relay_"+Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
  long now=System.currentTimeMillis();
  try{e.db.update("insert into automation_tokens(token_id,digest,sources,created_ms,expires_ms) values(?,?,?,?,?)",r.name,digest(secret),sources,now,r.days==0?0:now+r.days*DAY);}
  catch(org.springframework.dao.DuplicateKeyException taken){throw new ResponseStatusException(HttpStatus.CONFLICT);}
  e.catalog.audit("Create token","Automation",r.name+" · "+(all?"all routes":r.sources.size()+" routes"));
  return Map.of("token",secret);
 }
 @PostMapping("/api/automation-tokens/{name}/delete") void remove(@PathVariable String name){
  check(e.db.update("delete from automation_tokens where token_id=?",name)==1);e.catalog.audit("Remove token","Automation",name);
 }
}
