package mft;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import com.rabbitmq.client.AMQP;
import static mft.App.check;

/** Relay wire format v1. The transfer ID is a sender job, not a broker delivery tag. */
final class ChunkTransfer {
 static final int BLOCK=1024*1024, MAGIC=0x524d5101;
 static final long MAX=4L*1024*1024*1024;
 final TransferWorker w;
 final JobStore jobs;
 final org.springframework.jdbc.core.JdbcTemplate db;
 ChunkTransfer(TransferWorker worker){w=worker;jobs=w.jobs;db=w.db;}
 static boolean broker(String value){return value.matches("(ibm|active|rabbit):.*");}
 static boolean supports(Map<String,Object> route){
  return Boolean.TRUE.equals(route.get("RELAY_CHUNKS"))&&!"DECRYPT".equals(route.get("MODE"))&&!route.get("MODE").toString().startsWith("PGP_DECRYPT:")&&Catalog.targets(route).stream().allMatch(ChunkTransfer::broker);
 }
 record Part(String id,String trace,String name,long length,String digest,int number,byte[] body){}
 static byte[] encode(Part p)throws Exception{
  var buf=new ByteArrayOutputStream();
  try(var out=new DataOutputStream(buf)){
   out.writeInt(MAGIC);out.writeUTF(p.id);out.writeUTF(p.trace);out.writeUTF(p.name);
   out.writeLong(p.length);out.writeUTF(p.digest);out.writeInt(p.number);out.writeUTF(FileOps.hash(p.body));out.write(p.body);
  }
  return buf.toByteArray();
 }
 static Part decode(byte[] wire)throws Exception{
  try(var in=new DataInputStream(new ByteArrayInputStream(wire))){
   check(in.readInt()==MAGIC);
   String id=in.readUTF(),trace=in.readUTF(),name=in.readUTF();FileOps.validate(name);
   check(UUID.fromString(id).toString().equals(id)&&UUID.fromString(trace).toString().equals(trace));
   long length=in.readLong();String digest=in.readUTF();int number=in.readInt();String hash=in.readUTF();
   check(length>0&&length<=MAX&&number>=0&&number*(long)BLOCK<length&&digest.matches("[0-9a-f]{64}"));
   check(in.available()==Math.min(BLOCK,length-number*(long)BLOCK));
   byte[] body=in.readAllBytes();check(FileOps.hash(body).equals(hash));
   return new Part(id,trace,name,length,digest,number,body);
  }
 }
 interface Publisher{void write(byte[] body,int index)throws Exception;}
 void send(Map<String,Object> job)throws Exception{
  String id=(String)job.get("JOB_ID"),trace=(String)job.get("TRACE_ID"),name=(String)job.get("ITEM");
  long size=(Long)job.get("INPUT_BYTES");
  var source=w.engine.folder(w.src).resolve(name);
  if(!"CLEANUP".equals(job.get("PHASE"))){
   check(TransferWorker.generation(source).equals(job.get("SOURCE_REF")));
   var binding=w.engine.catalog.resolve(w.dest);
   try(var scope=binding.open()){
    if(binding.protocol().equals("rabbit")){
     try(var connection=Brokers.rabbit();var channel=connection.createChannel()){
      Brokers.declared(channel,binding.address());channel.confirmSelect();
      var returned=new java.util.concurrent.atomic.AtomicBoolean();
      channel.addReturnListener(r->returned.set(true));
      transmit(job,source,(body,n)->{
       var props=new AMQP.BasicProperties.Builder().messageId(id+"-"+n).correlationId(trace).deliveryMode(2)
         .headers(Map.of("RelayChunk",1)).build();
       channel.basicPublish("",binding.address(),true,props,body);channel.waitForConfirmsOrDie(30000);
       if(returned.get())throw new IOException("Unroutable chunk");
      });
     }
    }else{
     try(var connection=Brokers.jms(binding.protocol());var session=connection.createSession(true,jakarta.jms.Session.SESSION_TRANSACTED);
         var out=session.createProducer(session.createQueue(binding.address()))){
      out.setDeliveryMode(jakarta.jms.DeliveryMode.PERSISTENT);
      transmit(job,source,(body,n)->{
       var msg=session.createBytesMessage();msg.writeBytes(body);msg.setIntProperty("RelayChunk",1);
       msg.setJMSCorrelationID(trace);out.send(msg);session.commit();
      });
     }
    }
   }
   receipt(job,name,"Queue confirmed all chunks");
  }
  w.fence();
  if(!w.leave()&&jobs.last(id)&&Files.exists(source,LinkOption.NOFOLLOW_LINKS)&&TransferWorker.generation(source).equals(job.get("SOURCE_REF"))){
   try(var folder=new StreamFolder(w.engine,w.src)){
    check(job.get("DIGEST").equals(new StreamCopy(w).digest(folder,name,size,false)));
   }
   w.fence();check(TransferWorker.generation(source).equals(job.get("SOURCE_REF")));
   if(w.marker())Files.deleteIfExists(source.resolveSibling(name+".ready"));
   if("ARCHIVE".equals(w.route.get("DISPOSITION"))){
    Path dir=w.engine.root.getParent().resolve("archive").resolve(""+w.rid).resolve(id);
    Files.move(source,Files.createDirectories(dir).resolve(name));
   }else Files.delete(source);
  }
  jobs.finish(id);
 }
 void transmit(Map<String,Object> job,Path source,Publisher out)throws Exception{
  String id=(String)job.get("JOB_ID"),trace=(String)job.get("TRACE_ID"),name=(String)job.get("ITEM");
  long size=(Long)job.get("INPUT_BYTES"),offset=size<100_000_000L?0:(Long)job.get("STREAM_BYTES");
  var control=new StreamCopy(w);
  String mode=w.route.get("MODE").toString();
  var pgp=mode.startsWith("PGP_ENCRYPT:")?OpenPgp.load(w.engine,mode):null;
  jobs.log(id,offset>0?"RESUME":"CHUNKING","worker","Starting at byte "+offset+" of "+size);
  try(var in=FileChannel.open(source,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
   in.position(offset);
   while(offset<size){
    int n=(int)(offset/BLOCK);
    byte[] bytes=new byte[(int)Math.min(BLOCK,size-offset)];
    var buf=ByteBuffer.wrap(bytes);while(buf.hasRemaining())if(in.read(buf)<0)throw new EOFException();
    var wire=encode(new Part(id,trace,name,size,(String)job.get("DIGEST"),n,bytes));
    if("ENCRYPT".equals(w.route.get("MODE")))wire=PayloadKeys.chunk(w.engine,wire,true);
    if(pgp!=null)wire=OpenPgp.encrypt(pgp,wire);
    control.pace(bytes.length);w.fence();
    if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
    check(TransferWorker.generation(source).equals(job.get("SOURCE_REF")));
    out.write(wire,n);offset+=bytes.length;
    if(size>=100_000_000L||offset==size)control.progress(id,offset);
    if((n+1)%128==0)jobs.log(id,"CHECKPOINT","worker","Confirmed "+offset+" bytes");
   }
  }
 }
 void receipt(Map<String,Object> job,String output,String detail){
  String id=(String)job.get("JOB_ID"),trace=(String)job.get("TRACE_ID");
  w.engine.tx.executeWithoutResult(s->{
   w.fence();long now=System.currentTimeMillis();
   db.update("update transfer_jobs set phase='CLEANUP',updated_at=? where job_id=?",now,id);
   db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'DELIVERED',?)",now,w.rid,output,job.get("INPUT_BYTES"));
   db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",now,"Route #"+w.rid,job.get("KIND"),w.src+" → "+w.dest,output,job.get("DIGEST"));
   if(jobs.last(id)&&db.update("update flows set confirmed=?,problem=null where trace_id=? and route_id=?",now,trace,w.rid)>0)TraceLog.add(db,trace,"CONFIRMED",detail);
   jobs.log(id,"RECEIPT","worker",detail);
  });
 }
 Path partial(String group)throws IOException{
  return Files.createDirectories(w.engine.root.getParent().resolve("mq-parts")).resolve(group+".part");
 }
 void receive(byte[] wire)throws Exception{
  Part p;
  try{
   check(wire.length<=BLOCK+2048&&Catalog.targets(w.route).stream().allMatch(t->t.startsWith("file:")));
   String mode=w.route.get("MODE").toString();
   check(!"ENCRYPT".equals(mode)&&!mode.startsWith("PGP_ENCRYPT:"));
   if(mode.startsWith("PGP_DECRYPT:")){
    if(w.pgpReader==null)w.pgpReader=OpenPgp.load(w.engine,mode);
    wire=OpenPgp.decrypt(w.pgpReader,wire);
   }
   p=decode("DECRYPT".equals(w.route.get("MODE"))?PayloadKeys.chunk(w.engine,wire,false):wire);
  }catch(Exception invalid){w.quarantine(wire,"Invalid chunk, receiver mode or destination");return;}
  w.fence();
  String group;
  try{
   group=w.engine.tx.execute(s->{
    try{
     String key=jobs.stage(w.route,"MQ_IN",p.name,null,p.id,p.trace,p.digest,p.length);
     db.update("update transfer_jobs set phase='ASSEMBLING',next_try=? where group_id=? and phase='SEND' and state='READY' and stream_bytes=0",Long.MAX_VALUE,key);
     return key;
    }catch(JobStore.IdentityConflict ex){throw ex;}catch(Exception ex){throw new IllegalStateException(ex);}
   });
  }catch(JobStore.IdentityConflict conflict){w.quarantine(wire,"Conflicting transfer identity");return;}
  var row=db.queryForMap("select item,input_bytes,trace_id,phase from transfer_jobs where job_id=?",group);
  if(!p.name.equals(row.get("ITEM"))||!p.trace.equals(row.get("TRACE_ID"))||p.length!=(Long)row.get("INPUT_BYTES")){
   w.quarantine(wire,"Conflicting chunk manifest");return;
  }
  String hash=FileOps.hash(p.body);
  var old=db.queryForList("select part_hash from chunk_receipts where group_id=? and part_no=?",String.class,group,p.number);
  if(!old.isEmpty()){
   if(!old.getFirst().equals(hash))w.quarantine(wire,"Conflicting chunk replay");
   return;
  }
  if("CANCELLED".equals(row.get("PHASE")))return;
  if(!"ASSEMBLING".equals(row.get("PHASE"))){w.quarantine(wire,"Unexpected chunk");return;}
  try(var out=FileChannel.open(partial(group),StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
   out.position((long)p.number*BLOCK);
   var buf=ByteBuffer.wrap(p.body);while(buf.hasRemaining())out.write(buf);
   out.force(true);
  }
  w.engine.tx.executeWithoutResult(s->{
   w.fence();
   db.update("insert into chunk_receipts(group_id,part_no,part_hash) values(?,?,?)",group,p.number,hash);
   db.update("update transfer_jobs set stream_bytes=stream_bytes+?,updated_at=?,state='READY',fault=null,next_try=? where group_id=? and phase='ASSEMBLING'",p.body.length,System.currentTimeMillis(),Long.MAX_VALUE,group);
   if(db.update("update transfer_jobs set phase='SEND',next_try=0 where group_id=? and stream_bytes=input_bytes and phase='ASSEMBLING'",group)>0)
    jobs.log(group,"ASSEMBLED","worker","All parts persisted · verifying SHA-256");
  });
 }
 void publish(Map<String,Object> job)throws Exception{
  String group=(String)job.get("GROUP_ID"),id=(String)job.get("JOB_ID"),name=w.target(job.get("ITEM").toString(),id);
  Path part=partial(group),dest=w.engine.folder(w.dest).resolve(name);
  if(!"CLEANUP".equals(job.get("PHASE"))){
   var digest=MessageDigest.getInstance("SHA-256");
   try(var in=new java.security.DigestInputStream(Files.newInputStream(part,LinkOption.NOFOLLOW_LINKS),digest)){
    check(in.transferTo(OutputStream.nullOutputStream())==(Long)job.get("INPUT_BYTES"));
   }
   if(!HexFormat.of().formatHex(digest.digest()).equals(job.get("DIGEST")))throw new java.security.DigestException();
   w.fence();
   if(w.options.overwrite()){
    Path link=dest.resolveSibling(".relay-"+id);Files.deleteIfExists(link);Files.createLink(link,part);
    Files.move(link,dest,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);Files.deleteIfExists(link);
   }else try{Files.createLink(dest,part);}catch(FileAlreadyExistsException ex){
    if(Files.isSymbolicLink(dest)||!Files.isSameFile(dest,part))throw ex;
   }
   receipt(job,name,"Reassembled and verified SHA-256");
  }
  w.fence();if(jobs.last(id))Files.deleteIfExists(part);
  jobs.finish(id);
 }
}
