package mft;

import java.util.*;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static mft.App.check;

/** SQL holds sealed profiles. Only the current adapter call sees its selected settings. */
final class Catalog {
 static final ThreadLocal<javax.net.ssl.SSLContext> tlsContext=new ThreadLocal<>();
 static final ThreadLocal<Map<String,String>> context=new ThreadLocal<>();
 static final Set<String> keys=Set.of("TRUST_ID","IDENTITY_ID","HOST","PORT","USER","PASSWORD","TLS","VHOST","MANAGER","CHANNEL","CIPHER","PEER","ROOT","HOST_KEYS","PRIVATE_KEY","KEY_PASSPHRASE");
 static final Set<String> privateKeys=Set.of("PASSWORD","PRIVATE_KEY","KEY_PASSPHRASE");
 final Engine e;
 final JdbcTemplate db;
 final com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();
 Catalog(Engine e){this.e=e;db=e.db;}
 static boolean folder(String x){return x.matches("(file|ftp|ftps|sftp):.*");}
 static List<String> targets(Map<String,Object> row){String value=(String)row.get("TARGETS");return value!=null&&value.contains(",")?List.of(value.split(",")):List.of(row.get("DEST").toString());}
 static String type(String endpoint){return endpoint.split(":",2)[0];}
 static String server(String endpoint){return endpoint.contains("/")?endpoint.split(":",2)[1].split("/")[0]:"default-"+type(endpoint);}
 static String address(String endpoint){return endpoint.substring(endpoint.indexOf(':')+1);}
 record Binding(Engine engine,String protocol,String address,Map<String,String> config){
  Scope open()throws Exception{return new Scope(config,Certificates.context(engine,config));}
  String physical(){return protocol+":"+address;}
 }
 static final class Scope implements AutoCloseable {
  final Map<String,String> old=context.get();
  final javax.net.ssl.SSLContext previous=tlsContext.get();
  Scope(Map<String,String> current,javax.net.ssl.SSLContext tls){if(tls==null)tlsContext.remove();else tlsContext.set(tls);if(current==null)context.remove();else context.set(current);}
  public void close(){if(previous==null)tlsContext.remove();else tlsContext.set(previous);if(old==null)context.remove();else context.set(old);}
 }
 boolean exists(String id){return db.queryForObject("select count(*) from relay_servers where server_id=?",Integer.class,id)>0;}
 void bootstrap()throws Exception{
  for(String type:Brokers.kinds){
   String id="default-"+type;
   if(exists(id)||!Brokers.configured(type))continue;
   Map<String,String> props=new HashMap<>();
   for(String key:keys){
    String value=Brokers.env(type,key,null);
    if(value!=null)props.put(key,value);
   }
   if(type.equals("sftp")){
    for(String key:List.of("KNOWN_HOSTS","KEY_FILE")){
     String path=Brokers.env(type,key,null);
     if(path!=null)props.put(key.equals("KEY_FILE")?"PRIVATE_KEY":"HOST_KEYS",java.nio.file.Files.readString(java.nio.file.Path.of(path)));
    }
   }
   props.putIfAbsent("PORT",switch(type){case "ibm"->"1414";case "sftp"->"22";case "ftps"->"21";default->Brokers.tls(type)?"5671":"5672";});
   props.putIfAbsent("TLS","true");
   try{
    insert(id,type,props);
    for(String old:new LinkedHashSet<>(used())){
     if(!old.startsWith(type+":")||old.contains("/"))continue;
     String address=address(old);
     String location=address.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]","-");
     if(!location.matches("[a-z0-9][a-z0-9_-]{0,31}"))location="loc-"+FileOps.hash(address.getBytes(StandardCharsets.UTF_8)).substring(0,10);
     if(db.queryForObject("select count(*) from relay_locations where server_id=? and location_id=?",Integer.class,id,location)>0)
      location="loc-"+FileOps.hash(address.getBytes(StandardCharsets.UTF_8)).substring(0,10);
     db.update("insert into relay_locations(server_id,location_id,address_name) values(?,?,?)",id,location,address);
    }
   }catch(org.springframework.dao.DuplicateKeyException concurrent){}
  }
 }
 byte[] seal(String id,Map<String,String> props)throws Exception{return e.jobs.crypt("profile/"+id,json.writeValueAsBytes(props),true);}
 void insert(String id,String protocol,Map<String,String> props)throws Exception{
  db.update("insert into relay_servers(server_id,protocol,config_data) values(?,?,?)",id,protocol,seal(id,props));
 }
 Binding profile(String id){
  var rows=db.queryForList("select protocol,config_data from relay_servers where server_id=?",id);
  check(rows.size()==1);
  try{
   var row=rows.getFirst();
   byte[] raw=e.jobs.crypt("profile/"+id,(byte[])row.get("CONFIG_DATA"),false);
   return new Binding(e,row.get("PROTOCOL").toString(),"",json.readValue(raw,new com.fasterxml.jackson.core.type.TypeReference<Map<String,String>>(){}));
  }catch(Exception ex){throw new IllegalStateException("Unable to unseal server configuration");}
 }
 Binding resolve(String endpoint){
  String id=server(endpoint),type=type(endpoint);
  var profile=profile(id);check(profile.protocol.equals(type));
  String location=address(endpoint);
  if(endpoint.contains("/")){
   var rows=db.queryForList("select address_name from relay_locations where server_id=? and location_id=?",String.class,id,location.split("/",2)[1]);
   check(rows.size()==1);location=rows.getFirst();
  }
  return new Binding(e,type,location,profile.config);
 }
 String canonical(String endpoint){
  if(!endpoint.contains("/"))return endpoint;
  var b=resolve(endpoint);
  return server(endpoint).equals("default-"+b.protocol)?b.physical():endpoint;
 }
 List<String> used(){
  var all=new ArrayList<String>();
  for(var row:db.queryForList("select source,dest,targets from routes where retired=0")){
   all.add(row.get("SOURCE").toString());all.addAll(targets(row));
  }
  all.addAll(db.queryForList("select location from mounts",String.class));
  return all;
 }
 boolean referenced(String endpoint){
  var refs=used();
  if(refs.contains(endpoint))return true;
  if(!server(endpoint).startsWith("default-"))return false;
  return db.queryForList("select address_name from relay_locations where server_id=? and location_id=?",String.class,server(endpoint),endpoint.split("/")[1]).stream().anyMatch(x->refs.contains(type(endpoint)+":"+x));
 }
 static void conflict(boolean condition){if(condition)throw new ResponseStatusException(HttpStatus.CONFLICT);}
 static void valid(String id){check(id!=null&&id.matches("[a-z0-9][a-z0-9_-]{0,31}"));}
 void audit(String action,String id){audit(action,"Connections",id);}
 void audit(String action,String endpoint,String id){
  var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
  String actor=auth==null?"system":auth.getName();
  db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",System.currentTimeMillis(),actor,action,endpoint,id.length()>500?id.substring(0,500):id,"");
 }
}

@RestController
@RequestMapping("/api")
class ServerApi {
 final Engine e;
 final Catalog c;
 ServerApi(Engine e){this.e=e;c=e.catalog;}
 record Server(String id,String protocol,Map<String,String> settings,boolean editing){}
 record Location(String id,String address,boolean editing){}
 @GetMapping("/locations") Object choices(){
  return e.db.queryForList("select s.SERVER_ID,s.PROTOCOL,l.LOCATION_ID from relay_servers s join relay_locations l on l.server_id=s.server_id order by s.server_id,l.location_id");
 }
 @GetMapping("/servers") Object list(){
  var result=new ArrayList<Object>();
  for(String id:e.db.queryForList("select server_id from relay_servers order by server_id",String.class)){
   var b=c.profile(id);
   var fields=new HashMap<>(b.config());Catalog.privateKeys.forEach(fields::remove);
   result.add(Map.of("id",id,"protocol",b.protocol(),"settings",fields,"key",b.config().containsKey("PRIVATE_KEY"),
    "locations",e.db.queryForList("select LOCATION_ID,ADDRESS_NAME from relay_locations where server_id=? order by location_id",id)));
  }
  return result;
 }
 @PostMapping("/servers") void save(@RequestBody Server req)throws Exception{
  synchronized(e){
   String id=req.id(),t=req.protocol();Catalog.valid(id);
   check(Brokers.kinds.contains(t)||"ftp".equals(t));
   Catalog.conflict(req.editing()!=c.exists(id));
   check(req.settings()!=null&&Catalog.keys.containsAll(req.settings().keySet()));
   var p=new HashMap<>(req.settings());
   p.values().removeIf(x->x==null||x.isBlank());
   check(p.values().stream().allMatch(x->x.length()<=65536));
   String host="[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}";
   check(p.getOrDefault("HOST","").matches(t.equals("ibm")?host+"(\\([0-9]{1,5}\\))?(, ?"+host+"(\\([0-9]{1,5}\\))?){0,9}":host));
   check(p.getOrDefault("PORT","").matches("[0-9]{1,5}"));
   int port=Integer.parseInt(p.get("PORT"));check(port>0&&port<65536);
   check(p.containsKey("USER"));
   for(var entry:p.entrySet())if(!Set.of("HOST_KEYS","PRIVATE_KEY").contains(entry.getKey()))check(!entry.getValue().matches("(?s).*[\\r\\n\\x00].*"));
   if(t.equals("ibm"))check(p.containsKey("CHANNEL")&&p.containsKey("MANAGER")&&("false".equals(p.get("TLS"))||p.containsKey("PEER")));
   if(t.equals("sftp"))check(p.containsKey("HOST_KEYS"));
   else {p.remove("PRIVATE_KEY");p.remove("KEY_PASSPHRASE");}
   if(t.equals("ftp"))p.put("TLS","false");
   if(t.equals("ftps")||t.equals("sftp"))p.put("TLS","true");
   if(req.editing()){
    var old=c.profile(id);check(old.protocol().equals(t));
    boolean same=List.of("HOST","PORT","USER","TLS","HOST_KEYS","VHOST","MANAGER","CHANNEL","ROOT","PEER","CIPHER").stream().allMatch(k->Objects.equals(old.config().get(k),p.get(k)));
    if(!same)Catalog.conflict(c.used().stream().anyMatch(x->Catalog.server(x).equals(id)));
    if(same&&!p.containsKey("PRIVATE_KEY")&&!p.containsKey("PASSWORD"))
     for(String k:Catalog.privateKeys)if(old.config().containsKey(k))p.putIfAbsent(k,old.config().get(k));
   }else check(!id.startsWith("default-"));
   check(p.containsKey("PASSWORD")^p.containsKey("PRIVATE_KEY")||t.equals("ibm")&&p.containsKey("IDENTITY_ID")&&!p.containsKey("PRIVATE_KEY"));
   if(!p.containsKey("PRIVATE_KEY"))p.remove("KEY_PASSPHRASE");
   if(p.containsKey("TRUST_ID")||p.containsKey("IDENTITY_ID")){
    check(!Set.of("ftp","sftp").contains(t)&&!"false".equals(p.get("TLS")));
    try{Certificates.context(e,p);}catch(Exception ex){throw new ResponseStatusException(HttpStatus.BAD_REQUEST);}
   }
   byte[] bytes=c.seal(id,p);
   e.tx.executeWithoutResult(s->{
    if(req.editing())e.db.update("update relay_servers set config_data=? where server_id=?",bytes,id);
    else e.db.update("insert into relay_servers(server_id,protocol,config_data) values(?,?,?)",id,t,bytes);
    c.audit(req.editing()?"Update server":"Create server",id);
   });
  }
 }
 @PostMapping("/servers/{id}/locations") void location(@PathVariable String id,@RequestBody Location req){
  synchronized(e){
   Catalog.valid(id);Catalog.valid(req.id());
   var b=c.profile(id);String path=req.address();
   check(path!=null&&path.length()<=255);
   if(Catalog.folder(b.protocol()+":")){
    check(path.matches("/?[A-Za-z0-9_ .()-]+(/[A-Za-z0-9_ .()-]+)*")||path.equals("/"));
    for(String part:path.split("/"))check(!part.trim().equals("..")&&!part.trim().equals("."));
   }else check(path.matches("[a-zA-Z0-9_.-]{1,200}"));
   String endpoint=b.protocol()+":"+id+"/"+req.id();
   Catalog.conflict(c.referenced(endpoint));
   e.tx.executeWithoutResult(s->{
    if(req.editing())check(e.db.update("update relay_locations set address_name=? where server_id=? and location_id=?",path,id,req.id())==1);
    else e.db.update("insert into relay_locations(server_id,location_id,address_name) values(?,?,?)",id,req.id(),path);
    c.audit("Save location",endpoint);
   });
  }
 }
 @PostMapping("/servers/{id}/locations/{location}/delete") void remove(@PathVariable String id,@PathVariable String location){
  synchronized(e){
   String endpoint=c.profile(id).protocol()+":"+id+"/"+location;
   Catalog.conflict(c.referenced(endpoint));
   e.tx.executeWithoutResult(s->{check(e.db.update("delete from relay_locations where server_id=? and location_id=?",id,location)==1);c.audit("Delete location",endpoint);});
  }
 }
 @PostMapping("/servers/{id}/delete") void delete(@PathVariable String id){
  synchronized(e){
   Catalog.conflict(id.startsWith("default-")||c.used().stream().anyMatch(x->Catalog.server(x).equals(id))||e.db.queryForObject("select count(*) from relay_locations where server_id=?",Integer.class,id)>0);
   e.tx.executeWithoutResult(s->{check(e.db.update("delete from relay_servers where server_id=?",id)==1);c.audit("Delete server",id);});
  }
 }
 @PostMapping({"/servers/{id}/test","/servers/{id}/locations/{loc}/test"}) Object test(@PathVariable String id,@PathVariable(required=false) String loc){
  var server=c.profile(id);var b=loc==null?server:c.resolve(server.protocol()+":"+id+"/"+loc);
  try(var scope=b.open()){
   switch(b.protocol()){
    case "sftp"->{try(var folder=new StreamFolder(null,b.physical())){if(loc!=null)folder.names();}}
    case "ftp","ftps"->{try(var ftp=new Remote(b.protocol())){if(loc!=null){ftp.folder(b.address());ftp.list();}}}
    case "rabbit"->{try(var con=Brokers.rabbit();var channel=con.createChannel()){if(loc!=null)channel.queueDeclarePassive(b.address());}}
    default->{try(var con=Brokers.jms(b.protocol())){con.start();if(loc!=null)try(var session=con.createSession();var browser=session.createBrowser(session.createQueue(b.address()))){browser.getEnumeration().hasMoreElements();}}}
   }
   return Map.of("ok",true);
  }catch(Exception ex){return Map.of("ok",false,"error",ex.getClass().getSimpleName());}
 }
}
