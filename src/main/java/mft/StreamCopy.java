package mft;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static mft.App.check;

final class StreamCopy {
 private final TransferWorker w;
 private final long rate;
 private long next;
 StreamCopy(TransferWorker worker){
  w=worker;
  rate=((Number)w.route.get("RATE_KIB")).longValue()*1024;
 }
 // Pace each block, including verification reads on remote endpoints.
 void pace(int bytes)throws InterruptedException{
  if(rate==0)return;
  long now=System.nanoTime();
  next=Math.max(now,next)+bytes*1_000_000_000L/rate;
  java.util.concurrent.TimeUnit.NANOSECONDS.sleep(next-now);
 }
 String digest(StreamFolder folder,String name,long size,boolean remote)throws Exception{
  var md=MessageDigest.getInstance("SHA-256");
  try(var in=folder.read(name,0)){
   byte[] buf=new byte[(int)(rate==0?65536:Math.min(rate,65536))];
   long total=0;
   for(int n;(n=in.read(buf))!=-1;){
    if(remote)pace(n);
    total+=n;
    if(total>size)throw new IOException("File grew");
    md.update(buf,0,n);
   }
   if(total!=size)throw new EOFException();
  }
  return HexFormat.of().formatHex(md.digest());
 }
 void discover()throws Exception{
  try(var source=new StreamFolder(w.engine,w.src)){
   int queued=0;
   for(String name:source.names(w.options.subfolders())){
    if(w.engine.matches(w.route,name)&&stage(source,name)&&++queued>=10)break;
   }
  }
 }
 boolean stage(StreamFolder source,String name)throws Exception{
  if(w.marker()&&source.info(name+".ready")==null)return false;
  var info=source.info(name);
  if(info==null||info.modified()>System.currentTimeMillis()-w.options.settleSeconds()*1000L)return false;
  if(w.db.queryForObject("select count(*) from transfer_jobs where route_id=? and item=? and source_ref=? and "+w.unfinished(),Integer.class,w.rid,name,info.generation())>0)return false;
  String hash=digest(source,name,info.size(),!w.src.startsWith("file:"));
  w.fence();
  if(!info.equals(source.info(name)))return false;
  w.jobs.stage(w.route,"STREAM",name,null,info.generation(),null,hash,info.size());
  return true;
 }
 void progress(String id,long bytes){
  w.fence();
  check(w.db.update("update transfer_jobs set stream_bytes=?,updated_at=? where job_id=? and state='RUNNING'",bytes,System.currentTimeMillis(),id)==1);
 }
 void run(Map<String,Object> job)throws Exception{
  String id=(String)job.get("JOB_ID"),name=(String)job.get("ITEM"),hash=(String)job.get("DIGEST");
  String ref=(String)job.get("SOURCE_REF"),temp=".relay-"+id;
  long size=(Long)job.get("INPUT_BYTES");
  check(w.options.subfolders()?FileOps.validPath(name):FileOps.valid(name));
  String output=w.target(name,id);
  Path made=null;
  try(var source=new StreamFolder(w.engine,w.src);var dest=new StreamFolder(w.engine,w.dest)){
   final long inputSize=size;final String inputHash=hash;
   if(!"CLEANUP".equals(job.get("PHASE"))){
    var original=source.info(name);
    if(original==null||!ref.equals(original.generation()))throw new IllegalStateException("SourceChanged");
    if(!"PLAIN".equals(w.route.get("MODE"))){
     made=convert(source,name,id,size,hash);size=Files.size(made);hash=made.getFileName().toString().substring(id.length()+1);
    }
    final long sent=size;final String sentHash=hash;final Path from=made;
    var part=dest.info(temp);
    var target=dest.info(output);
    boolean linking="LINKING".equals(job.get("PHASE")),replace=w.options.overwrite();
    if(target!=null&&!linking&&!replace)throw new FileAlreadyExistsException(name);
    if(target==null||replace&&!(linking&&target.size()==size&&hash.equals(digest(dest,output,size,!w.dest.startsWith("file:"))))){
     if(part!=null&&size<100_000_000L&&! "LINKING".equals(job.get("PHASE"))){
      w.fence();dest.remove(temp);part=null;
      w.jobs.log(id,"RESTART","worker","Below 100 MB · starting from zero");
     }
     long offset=part==null?0:part.size();
     if(offset>size)throw new IOException("Partial file too long");
     if(offset>0)w.jobs.log(id,"RESUME","worker","Continuing at byte "+offset);
     progress(id,offset);
     long last=System.nanoTime();
     if(offset<size||part==null){
      try(var in=from==null?source.read(name,offset):new StreamFolder.Local(from).read(offset);var out=dest.append(temp)){
       byte[] block=new byte[(int)(rate==0?65536:Math.min(rate,65536))];
       while(offset<size){
        int n=in.read(block,0,(int)Math.min(size-offset,block.length));
        if(n<0)throw new EOFException();
        pace(n);
        out.write(block,0,n);
        offset+=n;
        if(System.nanoTime()-last>1_000_000_000L){if(size>=100_000_000L)progress(id,offset);else w.fence();last=System.nanoTime();}
       }
      }
     }
     progress(id,size);
     if(!hash.equals(digest(dest,temp,size,!w.dest.startsWith("file:")))){
      w.fence();dest.remove(temp);progress(id,0);throw new IOException("Staged digest mismatch");
     }
     check(original.equals(source.info(name)));
     w.fence();
     w.db.update("update transfer_jobs set phase='LINKING' where job_id=?",id);
     dest.publish(temp,output,replace);
    }else if(target.size()!=size||!hash.equals(digest(dest,output,size,!w.dest.startsWith("file:"))))throw new FileAlreadyExistsException(name);
    w.engine.tx.executeWithoutResult(s->{
     w.fence();
     long now=System.currentTimeMillis();
     w.db.update("update transfer_jobs set phase='CLEANUP',updated_at=? where job_id=?",now,id);
     w.db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'DELIVERED',?)",now,w.rid,output,inputSize);
     w.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",now,"Route #"+w.rid,"STREAM",w.src+" → "+w.dest,output,inputHash);
     String trace=(String)job.get("TRACE_ID");
     if(w.jobs.last(id)&&w.db.update("update flows set confirmed=?,problem=null where trace_id=?",now,trace)>0)TraceLog.add(w.db,trace,"CONFIRMED","Stream verified and published");
     w.jobs.log(id,"RECEIPT","worker","SHA-256 verified · "+sent+" bytes"+(from==null?"":" · delivered content "+sentHash));
    });
   }
   size=inputSize;hash=inputHash;
   w.fence();
   if(dest.info(temp)!=null)dest.remove(temp);
   if(w.leave()||!w.jobs.last(id)){w.jobs.finish(id);return;}
   var current=source.info(name);
   if(current!=null&&ref.equals(current.generation())&&hash.equals(digest(source,name,size,!w.src.startsWith("file:")))&&current.equals(source.info(name))){
    w.fence();
    if(w.marker()&&source.info(name+".ready")!=null)source.remove(name+".ready");
    if("ARCHIVE".equals(w.route.get("DISPOSITION"))){
     var path=w.engine.root.getParent().resolve("archive").resolve(""+w.rid).resolve(id);
     Files.createDirectories(path.resolve(name).getParent());
     Files.move(source.local(name),path.resolve(name));
    }else source.remove(name);
   }else if(current!=null)w.jobs.log(id,"SOURCE_CHANGED","worker","Replacement preserved");
   w.jobs.finish(id);
  }
  clear(w.engine,id);
 }
 static Path spool(Engine engine){return engine.root.toAbsolutePath().normalize().getParent().resolve("spool");}
 static void clear(Engine engine,String id)throws IOException{
  Path dir=spool(engine);if(!Files.isDirectory(dir))return;
  try(var old=Files.newDirectoryStream(dir,id+".*")){for(Path p:old)Files.deleteIfExists(p);}
 }
 Path convert(StreamFolder source,String name,String id,long size,String hash)throws Exception{
  Path dir=Files.createDirectories(spool(w.engine));
  try{Files.setPosixFilePermissions(dir,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));}catch(UnsupportedOperationException ignored){}
  try(var old=Files.newDirectoryStream(dir,id+".*")){for(Path p:old)if(p.getFileName().toString().matches("[0-9a-f-]{36}\\.[0-9a-f]{64}"))return p;}
  Path part=dir.resolve(id+".part");
  var read=MessageDigest.getInstance("SHA-256");var written=MessageDigest.getInstance("SHA-256");
  try(var raw=new java.security.DigestInputStream(source.read(name,0),read);
      var in=new FilterInputStream(raw){long last=System.nanoTime();@Override public int read(byte[] b,int off,int len)throws IOException{
       if(System.nanoTime()-last>2_000_000_000L){w.fence();last=System.nanoTime();}
       int n=super.read(b,off,len);if(n>0)try{pace(n);}catch(InterruptedException stop){Thread.currentThread().interrupt();throw new InterruptedIOException();}return n;}};
      var out=new java.security.DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(part),65536),written)){
   OpenPgp.stream(w.engine,w.route.get("MODE").toString(),in,size,out);
   in.transferTo(OutputStream.nullOutputStream());
  }
  if(!hash.equals(HexFormat.of().formatHex(read.digest())))throw new IOException("The source changed while it was converted");
  Path done=dir.resolve(id+"."+HexFormat.of().formatHex(written.digest()));
  Files.move(part,done,StandardCopyOption.ATOMIC_MOVE);
  w.jobs.log(id,"OPENPGP","worker",w.route.get("MODE")+" · "+Files.size(done)+" bytes");
  return done;
 }
}
