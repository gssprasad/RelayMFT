package mft;
import java.nio.file.*;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.*;
import static mft.App.check;

@RestController
@RequestMapping("/api/files")
class FileOps {
 static String hash(byte[] data)throws Exception{return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));}
 void recordAction(String action,String endpoint,String item,byte[] bytes)throws Exception{
  String actor=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication().getName();
  engine.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",System.currentTimeMillis(),actor,action,endpoint,item,hash(bytes));
 }
 record Filter(String where,List<Object> values){}
 static Filter filter(String q,long from,long to,long before){
  var where=new StringBuilder("stamp>=? and stamp<?");var values=new ArrayList<Object>(List.of(from,to==0?Long.MAX_VALUE:to));
  if(before>0){where.append(" and id<?");values.add(before);}
  if(q!=null&&!q.isBlank()){
   check(q.length()<=200);String like="%"+q.strip().toLowerCase(Locale.ROOT).replaceAll("([\\\\%_\\[])","\\\\$1")+"%";
   where.append(" and (lower(actor) like ? escape '\\' or lower(operation) like ? escape '\\' or lower(endpoint) like ? escape '\\' or lower(item) like ? escape '\\' or lower(sha256) like ? escape '\\')");
   for(int i=0;i<5;i++)values.add(like);
  }
  return new Filter(where.toString(),values);
 }
 @GetMapping("/audit") Object audit(@RequestParam(required=false) String q,@RequestParam(defaultValue="0") long from,@RequestParam(defaultValue="0") long to,@RequestParam(defaultValue="0") long before){
  var f=filter(q,from,to,before);return engine.db.queryForList("select top 200 * from file_audit where "+f.where+" order by id desc",f.values.toArray());
 }
 static String cell(String value){
  String text=value==null?"":value;
  if(!text.isEmpty()&&"=+-@\t\r".indexOf(text.charAt(0))>=0)text="'"+text;
  return '"'+text.replace("\"","\"\"")+'"';
 }
 @GetMapping("/audit/export") void export(@RequestParam(required=false) String q,@RequestParam(defaultValue="0") long from,@RequestParam(defaultValue="0") long to,jakarta.servlet.http.HttpServletResponse response)throws Exception{
  var f=filter(q,from,to,0);
  response.setContentType("text/csv;charset=UTF-8");response.setHeader("Content-Disposition","attachment; filename=\"relay-audit.csv\"");
  engine.catalog.audit("Export audit","Audit",q==null?"":q);
  var out=response.getWriter();out.write("\uFEFFid,time_utc,actor,operation,location,item,sha256\r\n");
  engine.db.query("select top 500000 id,stamp,actor,operation,endpoint,item,sha256 from file_audit where "+f.where+" order by id desc",rs->{
   out.write(rs.getLong(1)+","+java.time.Instant.ofEpochMilli(rs.getLong(2)));
   for(int i=3;i<=7;i++)out.write(","+cell(rs.getString(i)));
   out.write("\r\n");
  },f.values.toArray());
  out.flush();
 }
 static final int MAX=16*1024*1024;
 private static final Object[] locks=java.util.stream.IntStream.range(0,1024).mapToObj(i->new Object()).toArray();
 static Object lock(String folder,String name){return locks[Objects.hash(folder,name)&1023];}
 final Engine engine;
 FileOps(Engine engine){this.engine=engine;}
 record Entry(String name,long size){}
 static boolean valid(String s){return Names.valid(s);}
 static void validate(String s){check(valid(s));}
 static final int DEPTH=16;
 static boolean validPath(String s){
  if(s==null||s.length()>255)return false;
  var parts=s.split("/",-1);
  return parts.length<=DEPTH&&Arrays.stream(parts).allMatch(FileOps::valid);
 }
 static Path inside(Path dir,String name,boolean create)throws java.io.IOException{
  check(validPath(name));
  var parts=name.split("/");Path p=dir;
  for(int i=0;i<parts.length-1;i++){
   p=p.resolve(parts[i]);
   if(create&&Files.notExists(p,LinkOption.NOFOLLOW_LINKS))try{Files.createDirectory(p);}catch(FileAlreadyExistsException raced){}
   if(Files.exists(p,LinkOption.NOFOLLOW_LINKS)&&!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))throw new AccessDeniedException(name);
  }
  return p.resolve(parts[parts.length-1]);
 }
 static boolean remote(String folder){check(folder.matches("(file|ftps|sftp):[A-Za-z0-9_-]{1,64}|(ftp|ftps|sftp):[a-z0-9_-]{1,32}/[a-z0-9_-]{1,32}"));return !folder.startsWith("file:");}
 Remote connect(String folder)throws Exception{
  var binding=engine.catalog.resolve(folder);
  try(var scope=binding.open()){
   var r=new Remote(binding.protocol());try{r.folder(binding.address());return r;}catch(Exception e){r.close();throw e;}
  }
 }
 @GetMapping("/folders") List<String> folders()throws Exception{
  var result=new ArrayList<String>();
  try(var paths=Files.list(engine.root)){paths.filter(p->Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)).map(p->"file:"+p.getFileName()).sorted().forEach(result::add);}
  for(var loc:engine.db.queryForList("select s.protocol,l.server_id,l.location_id from relay_locations l join relay_servers s on l.server_id=s.server_id where s.protocol in ('ftp','ftps','sftp')"))
   result.add(loc.get("PROTOCOL")+":"+loc.get("SERVER_ID")+"/"+loc.get("LOCATION_ID"));
  return result;
 }
 @GetMapping List<Entry> list(@RequestParam String folder)throws Exception{
  if(remote(folder)&&folder.startsWith("sftp:"))try(var r=new StreamFolder(engine,folder)){
   var entries=new ArrayList<Entry>();for(String name:r.names()){var info=r.info(name);if(info!=null)entries.add(new Entry(name,info.size()));}return entries;
  }
  if(remote(folder))try(var r=connect(folder)){return r.list();}
  var dir=engine.folder(folder);var result=new ArrayList<Entry>();
  try(var paths=Files.list(dir)){for(var p:paths.toList()){
   String name=p.getFileName().toString();
   if(valid(name)&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))result.add(new Entry(name,Files.size(p)));
  }}return result;
 }
 byte[] read(String folder,String name)throws Exception{
  validate(name);
  return load(folder,name);
 }
 byte[] load(String folder,String name)throws Exception{
  if(remote(folder)&&folder.startsWith("sftp:"))try(var r=new StreamFolder(engine,folder)){
   var info=r.info(name);check(info!=null&&info.size()<=MAX);byte[] body=r.bounded(name);check(body.length==info.size());return body;
  }
  if(remote(folder))try(var r=connect(folder)){return r.read(name);}
  var p=inside(engine.folder(folder),name,false);
  check(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&Files.size(p)<=MAX);
  try(var in=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)){var data=in.readNBytes(MAX+1);check(data.length<=MAX);return data;}
 }
 void write(String folder,String name,byte[] data)throws Exception{
  validate(name);check(data.length<=MAX);
  if(remote(folder)&&folder.startsWith("sftp:"))try(var r=new StreamFolder(engine,folder)){
   if(r.info(name)!=null)throw new FileAlreadyExistsException(name);
   String temp=".relay-"+UUID.randomUUID();
   try{
    try(var out=r.append(temp)){out.write(data);}
    check(Arrays.equals(data,r.bounded(temp)));r.publish(temp,name,false);
   }finally{if(r.info(temp)!=null)r.remove(temp);}
   return;
  }
  if(remote(folder)){try(var r=connect(folder)){r.write(name,data);}return;}
  var dir=engine.folder(folder);var tmp=Files.createTempFile(dir,".upload-",".tmp");
  try{Files.write(tmp,data);check(hash(data).equals(hash(Files.readAllBytes(tmp))));Files.createLink(dir.resolve(name),tmp);}finally{Files.deleteIfExists(tmp);}
 }
 String store(String folder,Path directory,MultipartFile file)throws Exception{
  String name=file.getOriginalFilename();validate(name);
  var md=java.security.MessageDigest.getInstance("SHA-256");
  if(remote(folder))try(var r=new StreamFolder(engine,folder)){
   if(r.info(name)!=null)throw new FileAlreadyExistsException(name);
   String temp=".relay-"+UUID.randomUUID();
   try{
    try(var in=new java.security.DigestInputStream(file.getInputStream(),md);var out=r.append(temp)){in.transferTo(out);}
    byte[] sent=md.digest();
    try(var in=new java.security.DigestInputStream(r.read(temp,0),md)){in.transferTo(java.io.OutputStream.nullOutputStream());}
    if(!Arrays.equals(sent,md.digest()))throw new java.io.IOException("Upload verification failed");
    r.publish(temp,name,false);return HexFormat.of().formatHex(sent);
   }finally{if(r.info(temp)!=null)r.remove(temp);}
  }
  Path dir=directory==null?engine.folder(folder):directory,tmp=Files.createTempFile(dir,".upload-",".tmp");
  try{
   long size;
   try(var in=new java.security.DigestInputStream(file.getInputStream(),md)){size=Files.copy(in,tmp,StandardCopyOption.REPLACE_EXISTING);}
   check(size==file.getSize());
   Files.createLink(dir.resolve(name),tmp);
   return HexFormat.of().formatHex(md.digest());
  }finally{Files.deleteIfExists(tmp);}
 }
 record Content(java.io.InputStream body,long size,AutoCloseable owner) implements AutoCloseable{
  public void close()throws Exception{try{body.close();}finally{if(owner!=null)owner.close();}}
 }
 Content open(String folder,Path directory,String name,long offset)throws Exception{
  validate(name);
  if(remote(folder)){
   var r=new StreamFolder(engine,folder);
   try{var info=r.info(name);check(info!=null&&offset<=info.size());return new Content(r.read(name,offset),info.size(),r);}catch(Exception ex){r.close();throw ex;}
  }
  Path p=(directory==null?engine.folder(folder):directory).resolve(name);
  check(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&offset<=Files.size(p));
  var channel=Files.newByteChannel(p,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
  return new Content(java.nio.channels.Channels.newInputStream(channel.position(offset)),channel.size(),null);
 }
 static long[] range(String header,long size){
  if(header==null)return null;
  var m=java.util.regex.Pattern.compile("bytes=([0-9]{1,18})-([0-9]{0,18})").matcher(header);
  if(!m.matches())return null;
  long from=Long.parseLong(m.group(1)),to=m.group(2).isEmpty()?size-1:Math.min(size-1,Long.parseLong(m.group(2)));
  if(from>=size||to<from)throw new org.springframework.web.server.ResponseStatusException(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
  return new long[]{from,to};
 }
 String transfer(String folder,Path directory,String name,jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response,Runnable started)throws Exception{
  long size;try(var probe=open(folder,directory,name,0)){size=probe.size();}
  long[] part=range(request.getHeader("Range"),size);
  long from=part==null?0:part[0],length=part==null?size:part[1]-from+1;
  response.setContentType("application/octet-stream");response.setContentLengthLong(length);response.setHeader("Accept-Ranges","bytes");
  response.setHeader("Content-Disposition",ContentDisposition.attachment().filename(name,java.nio.charset.StandardCharsets.UTF_8).build().toString());
  if(part!=null){response.setStatus(206);response.setHeader("Content-Range","bytes "+from+"-"+part[1]+"/"+size);}
  if("HEAD".equals(request.getMethod()))return null;
  started.run();
  var md=java.security.MessageDigest.getInstance("SHA-256");
  try(var content=open(folder,directory,name,from)){
   var out=response.getOutputStream();byte[] buffer=new byte[65536];long left=length;
   while(left>0){
    int n=content.body().read(buffer,0,(int)Math.min(buffer.length,left));
    if(n<0)throw new java.io.EOFException();
    md.update(buffer,0,n);out.write(buffer,0,n);left-=n;
   }
  }
  response.flushBuffer();
  return part==null?HexFormat.of().formatHex(md.digest()):"";
 }
 void remove(String folder,String name)throws Exception{
  validate(name);
  if(!remote(folder)){Path p=engine.folder(folder).resolve(name);check(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS));Files.delete(p);return;}
  if(folder.startsWith("sftp:")){try(var r=new StreamFolder(engine,folder)){check(r.info(name)!=null);r.remove(name);}return;}
  try(var r=connect(folder)){check(r.ftp.deleteFile(name));}
 }
 void record(String action,String folder,String name,String digest){
  String actor=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication().getName();
  engine.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",System.currentTimeMillis(),actor,action,folder,name,digest);
 }
 record Target(String folder,String name){}
 @PostMapping("/delete") void delete(@RequestBody Target target)throws Exception{
  synchronized(lock(target.folder,target.name)){remove(target.folder,target.name);record("Delete",target.folder,target.name,"");}
 }
 @PostMapping void upload(@RequestParam String folder,@RequestParam MultipartFile file)throws Exception{
  synchronized(lock(folder,file.getOriginalFilename())){record("Upload",folder,file.getOriginalFilename(),store(folder,null,file));}
 }
 @GetMapping("/download") void download(@RequestParam String folder,@RequestParam String name,jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response)throws Exception{
  String digest=transfer(folder,null,name,request,response,()->{});
  if(digest!=null)record(digest.isEmpty()?"Partial download":"Download",folder,name,digest);
 }
 record Copy(String source,String dest,String name,String target){}
 @PostMapping("/copy") void copy(@RequestBody Copy c)throws Exception{
  synchronized(lock(c.dest,c.target)){var b=read(c.source,c.name);write(c.dest,c.target,b);recordAction("Copy",c.source+"/"+c.name+" → "+c.dest,c.target,b);}
 }
}
