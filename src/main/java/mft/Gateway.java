package mft;

import java.nio.file.*;
import java.util.*;
import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.net.*;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static mft.App.check;

@RestController
class Gateway {
 final JdbcTemplate db;
 final FileOps files;
 Gateway(JdbcTemplate db,FileOps files){this.db=db;this.files=files;}
 @Bean WebServerFactoryCustomizer<TomcatServletWebServerFactory> gatewayPort(){
  return factory->{
   if(!"true".equals(System.getenv("RELAY_GATEWAY")))return;
   var c=new Connector("org.apache.coyote.http11.Http11NioProtocol");
   c.setPort(9443);c.setSecure(true);c.setScheme("https");c.setProperty("SSLEnabled","true");
   var host=new SSLHostConfig();host.setProtocols("TLSv1.2,+TLSv1.3");
   var cert=new SSLHostConfigCertificate(host,SSLHostConfigCertificate.Type.RSA);
   cert.setCertificateFile("/run/relay/gateway.crt");cert.setCertificateKeyFile("/run/relay/gateway.key");
   host.addCertificate(cert);c.addSslHostConfig(host);factory.addAdditionalConnectors(c);
  };
 }
 @Bean @Order(1) SecurityFilterChain clientChain(HttpSecurity h)throws Exception{
  var csrf=new CookieCsrfTokenRepository();
  csrf.setCookieName("RELAY_CLIENT_CSRF");csrf.setCookieCustomizer(c->c.secure(true).httpOnly(true).sameSite("Strict").path("/"));
  return h.securityMatcher(req->req.getLocalPort()==9443)
   .addFilterBefore(App.tokenHeader("X-XSRF-TOKEN"),CsrfFilter.class)
   .headers(App::headers)
   .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
   .requestCache(c->c.disable()).logout(l->l.disable())
   .csrf(c->c.csrfTokenRepository(csrf))
   .authorizeHttpRequests(a->a.requestMatchers("/","/portal.html","/portal.js","/flow.js","/style.css","/brand.svg","/fonts/**","/client/**").hasRole("CLIENT").anyRequest().denyAll())
   .httpBasic(b->b.realmName("Relay client gateway")).build();
 }
 @GetMapping(value="/",produces="text/html") String home(jakarta.servlet.http.HttpServletRequest request)throws Exception{
  String file=request.getLocalPort()==9443?"portal.html":"index.html";
  return new org.springframework.core.io.ClassPathResource("static/"+file).getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
 }
 @GetMapping("/api/mounts") Object mounts(){return db.queryForList("select * from mounts order by account_name,virtual_name");}
 record Mount(String account,String alias,String location,String permission){}
 @PostMapping("/api/mounts") void mount(@RequestBody Mount m)throws Exception{
  check(m.alias.matches("[A-Za-z0-9_-]{1,64}")&&Set.of("UPLOAD","DOWNLOAD","BOTH","FULL").contains(m.permission)&&(!m.permission.equals("FULL")||m.location.startsWith("file:")));
  check(db.queryForObject("select count(*) from authorities where username=? and authority='ROLE_CLIENT'",Integer.class,m.account)==1);
  if(FileOps.remote(m.location))files.engine.catalog.resolve(m.location);else files.engine.folder(m.location);
  db.update("insert into mounts(account_name,virtual_name,location,permission) values(?,?,?,?)",m.account,m.alias,m.location,m.permission);
  files.engine.catalog.audit("Grant folder access",m.location,m.account+" · "+m.alias+" · "+m.permission);
 }
 @PostMapping("/api/mounts/{id}/revoke") void revoke(@PathVariable long id){if(db.update("delete from mounts where id=?",id)>0)files.engine.catalog.audit("Revoke folder access","Gateway","#"+id);}
 String resolve(Authentication a,String folder,String action){
  var paths=db.queryForList("select location from mounts where account_name=? and virtual_name=? and permission in (?, 'BOTH','FULL') and (?<>'FULL' or permission='FULL')",String.class,a.getName(),folder,action,action);
  if(paths.size()!=1)throw new ResponseStatusException(HttpStatus.FORBIDDEN);
  return paths.getFirst();
 }
 @GetMapping("/client/state") Object state(Authentication a,CsrfToken token){
  return Map.of("user",a.getName(),"token",token.getToken(),"folders",db.queryForList("select virtual_name as VIRTUAL_NAME,permission as PERMISSION from mounts where account_name=? order by virtual_name",a.getName()),
   "activity",db.queryForList("select top 100 stamp as STAMP,operation as OPERATION,item as ITEM,sha256 as SHA256 from file_audit where actor=? order by id desc",a.getName()));
 }
 record Item(String name,long size,boolean dir){}
 record Change(String folder,String path,String name,String target){}
 Path place(String location,String path)throws Exception{
  if(path==null||path.isBlank())return null;
  check(location.startsWith("file:")&&path.length()<=500);
  Path dir=files.engine.folder(location);
  for(String part:path.split("/")){
   FileOps.validate(part);dir=dir.resolve(part);
   if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  }
  return dir;
 }
 static String shown(String location,String path){return path==null||path.isBlank()?location:location+"/"+path;}
 @GetMapping("/client/files") Object list(Authentication a,@RequestParam String folder,@RequestParam(required=false) String path)throws Exception{
  String location=resolve(a,folder,"DOWNLOAD");
  if(FileOps.remote(location)){check(path==null||path.isBlank());return files.list(location).stream().map(x->new Item(x.name(),x.size(),false)).toList();}
  Path dir=place(location,path);if(dir==null)dir=files.engine.folder(location);
  var result=new ArrayList<Item>();
  try(var entries=Files.list(dir)){for(Path p:entries.toList()){
   String name=p.getFileName().toString();if(!FileOps.valid(name))continue;
   if(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))result.add(new Item(name,0,true));
   else if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))result.add(new Item(name,Files.size(p),false));
  }}
  result.sort(Comparator.comparing((Item x)->!x.dir).thenComparing(Item::name,String.CASE_INSENSITIVE_ORDER));
  return result;
 }
 Path managed(Authentication a,Change c)throws Exception{
  String location=resolve(a,c.folder,"FULL");check(location.startsWith("file:"));FileOps.validate(c.name);
  Path dir=place(location,c.path);return (dir==null?files.engine.folder(location):dir).resolve(c.name);
 }
 @PostMapping("/client/folder") void folder(Authentication a,@RequestBody Change c)throws Exception{
  Path p=managed(a,c);check(p.getNameCount()-files.engine.root.getNameCount()<=12);
  try{Files.createDirectory(p);}catch(FileAlreadyExistsException ex){throw new ResponseStatusException(HttpStatus.CONFLICT);}
  files.record("Create folder",shown(resolve(a,c.folder,"FULL"),c.path),c.name,"");
 }
 @PostMapping("/client/delete") void delete(Authentication a,@RequestBody Change c)throws Exception{
  String location=resolve(a,c.folder,"FULL");Path p=managed(a,c);
  synchronized(FileOps.lock(location,c.name)){
   if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))throw new ResponseStatusException(HttpStatus.NOT_FOUND);
   try{Files.delete(p);}catch(DirectoryNotEmptyException ex){throw new ResponseStatusException(HttpStatus.CONFLICT);}
  }
  files.record("Delete",shown(location,c.path),c.name,"");
 }
 @PostMapping("/client/rename") void rename(Authentication a,@RequestBody Change c)throws Exception{
  String location=resolve(a,c.folder,"FULL");Path p=managed(a,c);FileOps.validate(c.target);Path to=p.resolveSibling(c.target);
  synchronized(FileOps.lock(location,c.target)){
   if(Files.notExists(p,LinkOption.NOFOLLOW_LINKS))throw new ResponseStatusException(HttpStatus.NOT_FOUND);
   check(!Files.isSymbolicLink(p));
   if(Files.exists(to,LinkOption.NOFOLLOW_LINKS))throw new ResponseStatusException(HttpStatus.CONFLICT);
   Files.move(p,to);
  }
  files.record("Rename",shown(location,c.path),c.name+" → "+c.target,"");
 }
 @GetMapping("/client/download") void get(Authentication a,@RequestParam String folder,@RequestParam String name,
   @RequestParam(required=false) String path,@RequestParam(required=false) String traceId,jakarta.servlet.http.HttpServletRequest request,
   jakarta.servlet.http.HttpServletResponse response)throws Exception{
  String location=resolve(a,folder,"DOWNLOAD"),actor=a.getName();
  Path dir=place(location,path);
  String query="""
   select distinct f.trace_id from flows f join routes r on r.id=f.route_id
   join routes ret on (ret.id=f.receiver_id or (f.receiver_id is null and ret.retired=0 and ret.source=r.dest)) join flow_log l on l.trace_id=f.trace_id
   where f.actor=? and coalesce(f.output_item,f.item)=? and ret.dest=? and l.stage='SAVED'
   """;
  String id=null;
  if(dir==null&&!db.queryForList(query,String.class,actor,name,location).isEmpty()){
   var md=java.security.MessageDigest.getInstance("SHA-256");
   try(var content=files.open(location,null,name,0);var in=new java.security.DigestInputStream(content.body(),md)){in.transferTo(java.io.OutputStream.nullOutputStream());}
   String digest=HexFormat.of().formatHex(md.digest());
   var matches=db.queryForList("select top 1 f.trace_id from flows f where f.digest=? and f.trace_id in ("+query+") "+(traceId==null?"":"and f.trace_id=? ")+"order by f.received desc",String.class,traceId==null?new Object[]{digest,actor,name,location}:new Object[]{digest,actor,name,location,traceId});
   id=matches.isEmpty()?null:matches.getFirst();
  }
  if(traceId!=null&&id==null)throw new ResponseStatusException(HttpStatus.CONFLICT);
  final String trace=id;String detail=actor+" · "+folder;
  String digest;
  try{digest=files.transfer(location,dir,name,request,response,()->{if(trace!=null)TraceLog.add(db,trace,"DOWNLOAD_STARTED",detail);});}
  catch(java.io.IOException ex){
   if(trace!=null)TraceLog.add(db,trace,"DOWNLOAD_FAILED",detail+" · "+ex.getClass().getSimpleName());
   throw ex;
  }
  if(digest==null)return;
  files.engine.tx.executeWithoutResult(status->{
   db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",System.currentTimeMillis(),actor,digest.isEmpty()?"Partial download":"Download",shown(location,path),name,digest);
   if(trace!=null&&!digest.isEmpty())TraceLog.add(db,trace,"DOWNLOADED",detail+" · response sent · SHA-256 "+digest);
  });
 }
 @PostMapping("/client/upload") void put(Authentication a,@RequestParam String folder,@RequestParam(required=false) String path,@RequestParam MultipartFile file)throws Exception{
  String location=resolve(a,folder,"UPLOAD");Path dir=place(location,path);
  synchronized(FileOps.lock(location,file.getOriginalFilename())){
   String id=received(a.getName(),file.getOriginalFilename(),location,folder,path,"Gateway received "+file.getSize()+" bytes from "+a.getName());
   try{
    String digest=files.store(location,dir,file);
    files.record("Upload",shown(location,path),file.getOriginalFilename(),digest);
    verified(id,file.getOriginalFilename(),location,dir==null,digest);
   }catch(Exception ex){
    rejected(id,ex);
    if(ex instanceof FileAlreadyExistsException)throw new ResponseStatusException(HttpStatus.CONFLICT);
    throw ex;
   }
  }
 }
 String received(String actor,String name,String location,String folder,String path,String detail){
  String id=UUID.randomUUID().toString(),item=name==null||name.length()>200?"Invalid filename":name;
  boolean top=path==null||path.isBlank();
  db.update("insert into flows(trace_id,actor,item,location,label_name,received) values(?,?,?,?,?,?)",id,actor,item,location,top||folder.length()+path.length()>62?folder:folder+"/"+path,System.currentTimeMillis());
  TraceLog.add(db,id,"RECEIVED",detail);return id;
 }
 void verified(String id,String name,String location,boolean top,String digest){
  var routes=db.queryForList("select * from routes where retired=0 and source=?",location);
  var route=routes.stream().filter(r->top&&files.engine.matches(r,name)).findFirst().orElse(null);
  String service=route==null?null:route.get("DEST").toString().split(":")[0];
  db.update("update flows set item=?,verified=?,digest=?,route_id=?,service=? where trace_id=?",name,System.currentTimeMillis(),digest,route==null?null:route.get("ID"),service,id);
  TraceLog.add(db,id,"VERIFIED","SHA-256 "+digest);
  if(route!=null)TraceLog.add(db,id,"WAITING","Route #"+route.get("ID")+" · "+route.get("MODE"));
  else TraceLog.add(db,id,"STORED","No matching route");
 }
 void rejected(String id,Exception ex){
  boolean taken=ex instanceof FileAlreadyExistsException;
  TraceLog.add(db,id,"UPLOAD_FAILED",taken?"Duplicate filename":"Upload rejected · "+ex.getClass().getSimpleName());
  db.update("update flows set problem=? where trace_id=?",taken?"This file already exists. Choose another name.":ex instanceof java.io.EOFException?"The connection closed before the upload finished.":"Upload failed. Check the filename, size and folder.",id);
 }
 static final String VIEW="select top 100 f.TRACE_ID,f.ACTOR,f.ITEM,f.OUTPUT_ITEM,(select max(l.stamp) from flow_log l where l.trace_id=f.trace_id and l.stage='DOWNLOADED') as DOWNLOADED,(select count(*) from flow_log l where l.trace_id=f.trace_id and l.stage='DOWNLOADED') as DOWNLOAD_COUNT,(select max(l.stamp) from flow_log l where l.trace_id=f.trace_id and l.stage='DOWNLOAD_FAILED') as DOWNLOAD_FAILED,f.LABEL_NAME,f.RECEIVED,f.VERIFIED,f.DISPATCHED,f.CONFIRMED,f.PROBLEM,f.SERVICE,f.ROUTE_ID,r.ACTIVE,ret.id as RETURN_ID,(select min(m.virtual_name) from mounts m where m.location=ret.dest and m.account_name=f.actor and m.permission in ('DOWNLOAD','BOTH','FULL')) as OUTPUT_FOLDER,ret.active as RETURN_ACTIVE,r.mode as PAYLOAD_MODE,(select max(l.stamp) from flow_log l where l.trace_id=f.trace_id and l.stage='CONSUMED') as CONSUMED,(select max(l.stamp) from flow_log l where l.trace_id=f.trace_id and l.stage='DECRYPTED') as DECRYPTED,(select max(l.stamp) from flow_log l where l.trace_id=f.trace_id and l.stage='SAVED') as SAVED,(select max(l.stamp) from flow_log l where l.trace_id=f.trace_id and l.stage='ACK_SENT') as ACK_SENT from flows f left join routes r on f.route_id=r.id left join routes ret on (ret.id=f.receiver_id or (f.receiver_id is null and ret.retired=0 and ret.source=r.dest)) and ret.mode='DECRYPT' and ret.dest like 'file:%' and f.service='rabbit' and r.mode='ENCRYPT' ";
 @GetMapping({"/client/flows/{id}","/api/flows/{id}"}) Object history(@PathVariable String id,Authentication a,jakarta.servlet.http.HttpServletRequest request){
  String q="select l.STAMP,l.STAGE,l.DETAIL from flow_log l join flows f on f.trace_id=l.trace_id where l.trace_id=?";
  if(request.getLocalPort()==9443)return db.queryForList(q+" and f.actor=? order by l.id",id,a.getName());
  return db.queryForList(q+" order by l.id",id);
 }
 @GetMapping("/client/flows") Object mine(Authentication a){
  return db.queryForList(VIEW+"where f.actor=? order by f.received desc",a.getName());
 }
 @GetMapping("/api/flows") Object all(){
  return db.queryForList(VIEW+"order by f.received desc");

 }
}
