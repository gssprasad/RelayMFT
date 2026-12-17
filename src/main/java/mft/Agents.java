package mft;

import com.fasterxml.jackson.core.type.TypeReference;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.util.zip.*;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.*;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static mft.App.check;

/** File transfer agents that are set up here and run on other machines. */
@RestController
@RequestMapping("/api/agents")
class Agents {
 static final String DESK="_agent";
 static final long CODE_LIFE=86_400_000L,QUIET=180_000L;
 final Engine e;
 final Gateway gateway;
 final Accounts accounts;
 final java.security.SecureRandom random=new java.security.SecureRandom();
 Agents(Engine e,Gateway gateway,JdbcUserDetailsManager accounts){this.e=e;this.gateway=gateway;this.accounts=(Accounts)accounts;}
 record Folder(String direction,String local,String location,boolean keep){
  String alias(){return location.substring("file:".length());}
  boolean sends(){return direction.equals("SEND");}
 }
 record Request(String name,List<Folder> folders){}
 String secret(int bytes){byte[] raw=new byte[bytes];random.nextBytes(raw);return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);}
 static List<Folder> folders(Object json){
  try{return RouteOptions.JSON.readValue(json.toString(),new TypeReference<List<Folder>>(){});}catch(IOException bad){throw new IllegalStateException("Unreadable agent folders",bad);}
 }
 static int offline(org.springframework.jdbc.core.JdbcTemplate db){return db.queryForObject("select count(*) from transfer_agents where joined_ms is not null and seen_ms<?",Integer.class,System.currentTimeMillis()-QUIET);}
 Map<String,Object> row(String name){
  var rows=e.db.queryForList("select * from transfer_agents where agent_name=?",name);
  if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND);
  return rows.getFirst();
 }
 boolean exists(String name){return name!=null&&name.length()<=40&&e.db.queryForObject("select count(*) from transfer_agents where agent_name=?",Integer.class,name)>0;}
 static void validate(List<Folder> folders){
  check(folders!=null&&!folders.isEmpty()&&folders.size()<=20);
  for(var f:folders){
   check(f!=null&&f.direction!=null&&Set.of("SEND","RECEIVE").contains(f.direction)&&f.location!=null&&f.location.matches("file:[A-Za-z0-9_-]{1,64}")&&!f.alias().equals(DESK));
   check(f.local!=null&&f.local.length()<=250&&f.local.matches("(/|[A-Za-z]:[/\\\\]).*")&&f.local.chars().noneMatch(Character::isISOControl)&&!Arrays.asList(f.local.split("[/\\\\]")).contains(".."));
  }
  check(folders.stream().map(f->f.location.toLowerCase(Locale.ROOT)).distinct().count()==folders.size()&&folders.stream().map(Folder::local).distinct().count()==folders.size());
 }
 static String json(Object value){try{return RouteOptions.JSON.writeValueAsString(value);}catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new IllegalStateException(ex);}}
 void grant(String name,List<Folder> folders){
  e.db.update("delete from mounts where account_name=?",name);
  for(var f:folders)try{gateway.mount(new Gateway.Mount(name,f.alias(),f.location,f.sends()?"UPLOAD":"FULL"));}
  catch(RuntimeException ex){throw ex;}catch(Exception ex){throw new IllegalStateException(ex);}
 }
 Map<String,Object> code(String name){
  String code=secret(24);long until=System.currentTimeMillis()+CODE_LIFE;
  check(e.db.update("update transfer_agents set code_digest=?,code_until=? where agent_name=?",Automation.digest(code),until,name)==1);
  return Map.of("code",code,"until",until);
 }
 @GetMapping Object list(){
  long now=System.currentTimeMillis();
  return e.db.queryForList("select * from transfer_agents order by agent_name").stream().map(r->{
   var out=new LinkedHashMap<String,Object>();Long seen=(Long)r.get("SEEN_MS"),joined=(Long)r.get("JOINED_MS");boolean paused=Boolean.TRUE.equals(r.get("PAUSED"));
   out.put("name",r.get("AGENT_NAME"));out.put("folders",folders(r.get("FOLDERS_DATA")));out.put("paused",paused);out.put("created",r.get("CREATED_MS"));
   out.put("joined",joined);out.put("seen",seen);out.put("online",seen!=null&&now-seen<QUIET);
   out.put("codeUntil",(Long)r.get("CODE_UNTIL")>now?r.get("CODE_UNTIL"):null);
   var report=new TreeMap<String,String>();if(r.get("REPORT_DATA")!=null)text(r.get("REPORT_DATA").toString()).forEach((k,v)->report.put(k.toString(),v.toString()));
   out.put("report",report);return out;
  }).toList();
 }
 @PostMapping Object create(@RequestBody Request r){
  check(r.name!=null&&r.name.matches("[a-z][a-z0-9_-]{2,39}"));validate(r.folders);
  if(accounts.userExists(r.name))throw new ResponseStatusException(HttpStatus.CONFLICT);
  return e.tx.execute(s->{
   accounts.createUser(User.withUsername(r.name).password("{bcrypt}"+new BCryptPasswordEncoder().encode(secret(36))).roles("CLIENT").build());
   e.db.update("insert into transfer_agents(agent_name,folders_data,paused,created_ms) values(?,?,0,?)",r.name,json(r.folders),System.currentTimeMillis());
   grant(r.name,r.folders);e.catalog.audit("Create agent","Agents",r.name+" · "+r.folders.size()+" folders");return code(r.name);
  });
 }
 @PostMapping("/{name}") void change(@PathVariable String name,@RequestBody Request r){
  row(name);validate(r.folders);
  e.tx.executeWithoutResult(s->{e.db.update("update transfer_agents set folders_data=? where agent_name=?",json(r.folders),name);grant(name,r.folders);e.catalog.audit("Change agent folders","Agents",name);});
 }
 @PostMapping("/{name}/code") Object renew(@PathVariable String name){row(name);var made=code(name);e.catalog.audit("Create agent install code","Agents",name);return made;}
 @PostMapping("/{name}/pause") void pause(@PathVariable String name){
  boolean paused=Boolean.TRUE.equals(row(name).get("PAUSED"));
  e.db.update("update transfer_agents set paused=? where agent_name=?",!paused,name);e.catalog.audit(paused?"Resume agent":"Pause agent","Agents",name);
 }
 @PostMapping("/{name}/delete") void delete(@PathVariable String name){
  row(name);
  e.tx.executeWithoutResult(s->{
   for(String sql:List.of("delete from mounts where account_name=?","delete from client_keys where account_name=?","delete from login_failures where username=?","delete from transfer_agents where agent_name=?"))e.db.update(sql,name);
   accounts.deleteUser(name);e.catalog.audit("Remove agent","Agents",name);
  });
 }
 boolean joins(String name,String code){
  if(code==null||code.length()>100||!exists(name)||accounts.partner(name)==null)return false;
  return e.db.queryForObject("select count(*) from transfer_agents where agent_name=? and code_digest=? and code_until>?",Integer.class,name,Automation.digest(code),System.currentTimeMillis())>0;
 }
 static Properties text(String value){var p=new Properties();try{p.load(new StringReader(value));}catch(IOException|IllegalArgumentException bad){}return p;}
 static String text(Properties p)throws IOException{var out=new StringWriter();p.store(out,null);return out.toString();}
 byte[] read(String name,String file)throws IOException{
  if(!file.equals("config"))throw new NoSuchFileException(file);
  var row=row(name);var p=new Properties();int n=0;
  p.setProperty("paused",String.valueOf(Boolean.TRUE.equals(row.get("PAUSED"))));
  for(var f:folders(row.get("FOLDERS_DATA"))){
   n++;p.setProperty("folder."+n+".direction",f.direction);p.setProperty("folder."+n+".local",f.local);p.setProperty("folder."+n+".remote","/"+f.alias());p.setProperty("folder."+n+".keep",String.valueOf(f.keep));
  }
  return text(p).getBytes(StandardCharsets.UTF_8);
 }
 void write(String name,String file,byte[] data,boolean joining)throws IOException{
  long now=System.currentTimeMillis();String body=new String(data,StandardCharsets.UTF_8);
  if(joining&&file.equals("key.pub")){
   PartnerSftp.Key key;
   try{key=PartnerSftp.parse(body);}catch(RuntimeException|java.security.GeneralSecurityException bad){throw new AccessDeniedException(file);}
   e.tx.executeWithoutResult(s->{
    if(e.db.update("update transfer_agents set code_digest=null,code_until=0,joined_ms=?,seen_ms=? where agent_name=? and code_digest is not null and code_until>?",now,now,name,now)!=1)throw new IllegalStateException("The install code was already used");
    e.db.update("delete from client_keys where account_name=?",name);
    e.db.update("insert into client_keys(account_name,label_name,key_type,fingerprint,created_ms) values(?,'agent',?,?,?)",name,key.type(),key.fingerprint(),now);
    accounts.audit(name,"Agent installed",key.fingerprint());
   });
   return;
  }
  if(joining||!file.equals("status"))throw new AccessDeniedException(file);
  var sent=text(body);var kept=new Properties();
  for(String key:sent.stringPropertyNames())if(key.matches("version|machine|system|sent|received|moved|error|folder\\.[0-9]{1,2}")){
   String value=sent.getProperty(key).replaceAll("\\p{Cntrl}"," ");kept.setProperty(key,value.substring(0,Math.min(180,value.length())));
  }
  String report=text(kept);
  if(report.length()>3000){kept.stringPropertyNames().stream().filter(k->k.startsWith("folder.")).toList().forEach(kept::remove);report=text(kept);}
  e.db.update("update transfer_agents set seen_ms=?,report_data=? where agent_name=?",now,report,name);
 }
 static InputStream library()throws IOException{
  String at=com.jcraft.jsch.JSch.class.getProtectionDomain().getCodeSource().getLocation().toString();
  if(!at.contains("nested:"))return Files.newInputStream(Path.of(URI.create(at.startsWith("jar:")?at.substring(4).replaceAll("!/$",""):at)));
  String inner=at.substring(at.indexOf("nested:")+7).replaceAll("!/$","");int cut=inner.indexOf("/!");
  var app=new JarFile(java.net.URLDecoder.decode(inner.substring(0,cut),StandardCharsets.UTF_8));
  return new FilterInputStream(app.getInputStream(app.getEntry(inner.substring(cut+2)))){@Override public void close()throws IOException{try{super.close();}finally{app.close();}}};
 }
 static byte[] program()throws IOException{
  var facts=new Manifest();facts.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION,"1.0");
  facts.getMainAttributes().put(Attributes.Name.MAIN_CLASS,"mft.RelayAgent");facts.getMainAttributes().put(Attributes.Name.CLASS_PATH,"jsch.jar");
  var bytes=new ByteArrayOutputStream();
  try(var jar=new JarOutputStream(bytes,facts)){
   var found=new PathMatchingResourcePatternResolver(Agents.class.getClassLoader());
   for(String pattern:List.of("classpath*:mft/RelayAgent*.class","classpath*:mft/Names.class"))for(var part:found.getResources(pattern)){
    jar.putNextEntry(new JarEntry("mft/"+part.getFilename()));try(var in=part.getInputStream()){in.transferTo(jar);}
   }
  }
  return bytes.toByteArray();
 }
 @GetMapping("/package") void download(jakarta.servlet.http.HttpServletResponse response)throws IOException{
  byte[] program=program();
  response.setContentType("application/zip");response.setHeader("Content-Disposition","attachment; filename=\"relay-agent.zip\"");
  try(var zip=new ZipOutputStream(response.getOutputStream())){
   zip.putNextEntry(new ZipEntry("relay-agent/relay-agent.jar"));zip.write(program);
   zip.putNextEntry(new ZipEntry("relay-agent/jsch.jar"));try(var in=library()){in.transferTo(zip);}
   for(String name:List.of("start-agent.sh","start-agent.bat","relay-agent.service","README.txt")){
    zip.putNextEntry(new ZipEntry("relay-agent/"+name));try(var in=Agents.class.getResourceAsStream("/agent/"+name)){in.transferTo(zip);}
   }
  }
 }
}
