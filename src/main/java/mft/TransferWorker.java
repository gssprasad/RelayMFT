package mft;

import java.util.*;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.TransientDataAccessException;
import static mft.App.check;

/** One leased route per worker. Network I/O happens outside database transactions. */
final class TransferWorker {
 final Engine engine;
 OpenPgp.Material pgpReader;
 final JobStore jobs;
 final JdbcTemplate db;
 final Map<String,Object> route;
 final long rid;
 final String src,dest,lease;
 final FileOps files;
 final RouteOptions options;
 TransferWorker(Engine e,Map<String,Object> route,String lease){
  engine=e;jobs=e.jobs;db=e.db;this.route=route;this.lease=lease;
  rid=(Long)route.get("ID");src=(String)route.get("SOURCE");dest=(String)route.get("DEST");
  files=new FileOps(e);options=RouteOptions.of(route);
 }
 void fence(){
  if(db.queryForObject("select count(*) from routes where id=? and lease_id=? and lease_until>?",Integer.class,rid,lease,System.currentTimeMillis())!=1)
   throw new IllegalStateException("Lease lost");
 }
 static String generation(Path p)throws IOException{
  var a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
  if(!a.isRegularFile())throw new IOException("Expected regular file");
  return a.fileKey()+"|"+a.creationTime()+"|"+a.lastModifiedTime()+"|"+a.size();
 }
 boolean multi(){return Catalog.targets(route).size()>1;}
 boolean leave(){return "LEAVE".equals(route.get("DISPOSITION"));}
 String unfinished(){return leave()?"1=1":"(state<>'DONE' or phase='CANCELLED')";}
 Brokers.Groups joiner(){return options.merge()?this::join:null;}
 void join(Brokers.Group group,String name,byte[] body,String identity)throws Exception{
  fence();
  String ref=FileOps.hash(group.id().getBytes(java.nio.charset.StandardCharsets.UTF_8)),message=Objects.toString(identity,"");
  byte[] mark=RouteOptions.bytes(options.joinWith());
  if(group.seq()<1||group.seq()>RouteOptions.MAX_PARTS){quarantine(body,"Invalid message group sequence");return;}
  String find="select job_id,phase,stream_bytes from transfer_jobs where route_id=? and kind='GROUP' and source_ref=? and job_id=group_id";
  var found=db.queryForList(find,rid,ref);
  if(!found.isEmpty()){
   var job=found.getFirst();
   if("CANCELLED".equals(job.get("PHASE")))return;
   var old=db.queryForList("select message_id from group_parts where group_id=? and seq=?",String.class,job.get("JOB_ID"),group.seq());
   if(!old.isEmpty()){if(message.isEmpty()||!message.equals(old.getFirst()))quarantine(body,"Conflicting message in group");return;}
   if(!"ASSEMBLING".equals(job.get("PHASE"))){quarantine(body,"Message group already delivered");return;}
   if((Long)job.get("STREAM_BYTES")+body.length+mark.length>FileOps.MAX){quarantine(body,"Message group exceeds 16 MiB");return;}
  }
  engine.tx.executeWithoutResult(s->{
   try{
    fence();
    String id;
    if(found.isEmpty()){
     id=jobs.stage(route,"GROUP",FileOps.valid(name)?name:"group-"+ref.substring(0,16)+".dat",null,ref,null,FileOps.hash(new byte[0]),0);
     db.update("update transfer_jobs set phase='ASSEMBLING' where group_id=?",id);
    }else id=(String)found.getFirst().get("JOB_ID");
    db.update("insert into group_parts(group_id,seq,message_id,is_last,sealed) values(?,?,?,?,?)",id,group.seq(),message,group.last(),jobs.crypt("group/"+id+"/"+group.seq(),body,true));
    db.update("update transfer_jobs set stream_bytes=stream_bytes+?,state='READY',fault=null,next_try=?,updated_at=? where group_id=? and phase='ASSEMBLING'",body.length+mark.length,Long.MAX_VALUE,System.currentTimeMillis(),id);
    var totals=db.queryForMap("select count(*) as PARTS,max(case when is_last=1 then seq else 0 end) as LAST_SEQ,max(seq) as TOP_SEQ from group_parts where group_id=?",id);
    int parts=((Number)totals.get("PARTS")).intValue(),end=((Number)totals.get("LAST_SEQ")).intValue(),top=((Number)totals.get("TOP_SEQ")).intValue();
    if(end==0||parts!=end||top!=end)return;
    var bodies=new ArrayList<byte[]>();
    for(var part:db.query("select seq,sealed from group_parts where group_id=? order by seq",(rs,n)->Map.entry(rs.getInt(1),rs.getBytes(2)),id))bodies.add(jobs.crypt("group/"+id+"/"+part.getKey(),part.getValue(),false));
    byte[] whole=RouteOptions.join(bodies,mark);String digest=FileOps.hash(whole);
    for(String leg:db.queryForList("select job_id from transfer_jobs where group_id=? and phase='ASSEMBLING'",String.class,id))
     db.update("update transfer_jobs set snapshot_data=?,digest=?,input_bytes=?,stream_bytes=?,phase='SEND',next_try=0 where job_id=?",jobs.crypt(leg,whole,true),digest,(long)whole.length,(long)whole.length,leg);
    db.update("update group_parts set sealed=null where group_id=?",id);
    jobs.log(id,"ASSEMBLED","worker","Joined "+parts+" messages · "+whole.length+" bytes");
   }catch(RuntimeException ex){throw ex;}catch(Exception ex){throw new IllegalStateException(ex);}
  });
 }
 boolean canStream(){
  return !options.text()&&route.get("MODE").toString().matches("PLAIN|PGP_.*")&&Catalog.folder(src)&&Catalog.targets(route).stream().allMatch(Catalog::folder);
 }
 void discover()throws Exception{
  fence();
  if(canStream()&&"PLAIN".equals(route.get("MODE"))&&(src.startsWith("sftp:")||Catalog.targets(route).stream().anyMatch(t->t.startsWith("sftp:"))||((Number)route.get("RATE_KIB")).longValue()>0)){
   new StreamCopy(this).discover();return;
  }
  if(src.startsWith("file:")){
   int count=0;
   Path base=engine.folder(src);
   try(var stream=options.subfolders()?Files.walk(base,FileOps.DEPTH):Files.list(base)){
    for(var p:(Iterable<Path>)stream::iterator){
     String name=base.relativize(p).toString();
     if(name.length()>200||!FileOps.validPath(name)||!engine.matches(route,name)||!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))continue;
     if(Files.getLastModifiedTime(p).toMillis()>System.currentTimeMillis()-options.settleSeconds()*1000L)continue;
     if(marker()&&!Files.isRegularFile(p.resolveSibling(p.getFileName()+".ready"),LinkOption.NOFOLLOW_LINKS))continue;
     String ref=generation(p);
     if(db.queryForObject("select count(*) from transfer_jobs where route_id=? and item=? and source_ref=? and "+unfinished(),Integer.class,rid,name,ref)>0)continue;
     if(Files.size(p)>ChunkTransfer.BLOCK&&ChunkTransfer.supports(route)){
      if(Files.size(p)>ChunkTransfer.MAX){rejectLarge(name,ref);continue;}
      try(var source=new StreamFolder(engine,src)){
       var hash=new StreamCopy(this).digest(source,name,Files.size(p),false);
       if(ref.equals(generation(p)))jobs.stage(route,"MQ_OUT",name,null,ref,null,hash,Files.size(p));
      }
      if(++count>=10)break;
      continue;
     }
     if(Files.size(p)>FileOps.MAX&&canStream()){
      try(var source=new StreamFolder(engine,src)){new StreamCopy(this).stage(source,name);}
      if(++count>=50)break;
      continue;
     }
     if(Files.size(p)>FileOps.MAX){rejectLarge(name,ref);continue;}
     byte[] input=files.load(src,name);
     if(!ref.equals(generation(p)))continue;
     synchronized(FileOps.lock(src,name)){
      if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||!ref.equals(generation(p)))continue;
      jobs.enqueue(route,"LOCAL",name,input,ref,null);
     }
     if(++count>=50)break;
    }
   }
  }else if(src.matches("ftps?:.*")){
   try(var ftp=files.connect(src)){
    var listing=ftp.list();
    var names=new HashSet<String>();
    listing.forEach(x->names.add(x.name()));
    int staged=0;
    for(var f:listing){
     if(!engine.matches(route,f.name())||marker()&&!names.contains(f.name()+".ready"))continue;
     if(staged>=50)break;
     if(db.queryForObject("select count(*) from transfer_jobs where route_id=? and item=? and state<>'DONE' and phase<>'REJECTED'",Integer.class,rid,f.name())>0)continue;
     if(f.size()>FileOps.MAX&&canStream()){
      try(var source=new StreamFolder(engine,src)){if(new StreamCopy(this).stage(source,f.name()))staged++;}
      continue;
     }
     if(f.size()>FileOps.MAX){
      if(db.queryForObject("select count(*) from transfer_jobs where route_id=? and item=? and phase in ('REJECTED','CANCELLED') and input_bytes=?",Integer.class,rid,f.name(),f.size())==0)reject(f.name(),"FTPS","oversize-"+f.size(),f.size());continue;}
     String version=ftp.versions.get(f.name());
     if(db.queryForObject("select count(*) from transfer_jobs where route_id=? and item=? and source_ref like ? and "+(leave()?"1=1":"phase='CANCELLED'"),Integer.class,rid,f.name(),version+"|%")>0)continue;
     staged++;
     byte[] data=ftp.read(f.name());check(data.length==f.size());
     jobs.enqueue(route,"FTPS",f.name(),data,version+"|"+UUID.randomUUID(),null);
    }
   }
  }else if(src.startsWith("sftp:")){
   try(var source=new StreamFolder(engine,src)){
    int count=0;
    for(String name:source.names(options.subfolders())){
     if(!engine.matches(route,name)||marker()&&source.info(name+".ready")==null)continue;
     var info=source.info(name);
     if(info==null||info.modified()>System.currentTimeMillis()-options.settleSeconds()*1000L)continue;
     if(db.queryForObject("select count(*) from transfer_jobs where route_id=? and item=? and source_ref=? and "+unfinished(),Integer.class,rid,name,info.generation())>0)continue;
     if(info.size()>FileOps.MAX&&canStream()){if(new StreamCopy(this).stage(source,name)&&++count>=50)break;continue;}
     if(info.size()>FileOps.MAX){reject(name,"SFTP",info.generation(),info.size());continue;}
     var body=source.bounded(name);
     if(info.equals(source.info(name))&&info.size()==body.length)jobs.enqueue(route,"SFTP",name,body,info.generation(),null);
     if(++count>=50)break;
    }
   }
  }else if(src.startsWith("queue:")){
   var ids=db.queryForList("select top 50 m.id from messages m where m.queue=? and not exists (select 1 from transfer_jobs j where j.route_id=? and j.source_ref=cast(m.id as varchar(32))) order by m.id",Long.class,src,rid);
   for(var mid:ids){
    if(db.queryForObject("select count(*) from transfer_jobs where route_id=? and source_ref=?",Integer.class,rid,mid.toString())>0)continue;
    var item=db.queryForObject("select item,payload from messages where id=?",(rs,n)->new Engine.Packet(mid,rs.getString(1),rs.getBytes(2)),mid);
    jobs.enqueue(route,"SQL",item.item(),item.body(),mid.toString(),null);
   }
  }else if(paired()){
   new ReturnDelivery(engine).poll(route,this);
  }else{
   var binding=engine.catalog.resolve(src);
   try(var scope=binding.open()){Brokers.receiveTracked(binding.physical(),this::incoming,FileOps.MAX+("DECRYPT".equals(route.get("MODE"))?PayloadKeys.OVERHEAD:0),this::quarantine,new ChunkTransfer(this)::receive,joiner());}
  }
 }
 boolean paired(){return src.startsWith("rabbit:")&&"DECRYPT".equals(route.get("MODE"))&&dest.startsWith("file:")&&
      db.queryForList("select dest,targets from routes where retired=0 and mode='ENCRYPT'").stream().flatMap(r->Catalog.targets(r).stream()).anyMatch(x->engine.catalog.canonical(x).equals(engine.catalog.canonical(src)));}
 void incoming(String name,byte[] body,String identity)throws Exception{
    fence();
    String ref=identity==null?UUID.randomUUID().toString():identity;
    try{jobs.enqueue(route,"BROKER",name,body,ref,null);}catch(JobStore.IdentityConflict conflict){quarantine(body,"Conflicting broker identity");}
   }
 void quarantine(byte[] body,String reason){
  engine.tx.executeWithoutResult(s->{
   fence();
   try{
    String ref=UUID.randomUUID().toString();
    String id=jobs.enqueue(route,"INVALID","invalid-"+ref+".bin",body,ref,ref);
    db.update("update transfer_jobs set state='DEAD',phase='REJECTED',fault=? where job_id=?",reason,id);
    jobs.log(id,"QUARANTINED","worker",reason);
    db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'FAILED',?)",System.currentTimeMillis(),rid,reason,body.length);
    engine.notices.job(id,"DEAD");
   }catch(Exception ex){throw new IllegalStateException(ex);}
  });
 }
 void rejectLarge(String name,String ref)throws Exception{
  reject(name,"LOCAL",ref,Files.size(engine.folder(src).resolve(name)));
 }
 boolean marker(){return Boolean.TRUE.equals(route.get("MARKER_REQUIRED"));}
 String target(String name,String id){
  return version(route,name,id);
 }
 static String version(Map<String,Object> route,String name,String id){
  if(!Boolean.TRUE.equals(route.get("VERSION_FILES")))return name;
  check(id.matches("[a-fA-F0-9-]{36}"));
  int slash=name.lastIndexOf('/')+1;
  if(slash>0)return name.substring(0,slash)+version(route,name.substring(slash),id);
  int dot=name.lastIndexOf('.');
  String ext=dot>0&&name.length()-dot<=32?name.substring(dot):"";
  String base=name.substring(0,name.length()-ext.length());
  return base.substring(0,Math.min(base.length(),163-ext.length()))+"-"+id+ext;
 }
 void reject(String name,String kind,String ref,long size){
  engine.tx.executeWithoutResult(s->{
   try{
    String id=jobs.enqueue(route,kind,name,new byte[0],ref,null);
    db.update("update transfer_jobs set state='DEAD',phase='REJECTED',fault='Input exceeds 16 MiB',input_bytes=?,snapshot_data=null where group_id=?",size,id);
    jobs.log(id,"REJECTED","worker","Oversized input retained at source");
    engine.notices.job(id,"DEAD");
   }catch(Exception ex){throw new IllegalStateException(ex);}
  });
 }
 void recover(){
  // An expired lease does not prove whether an external publish succeeded.
  for(var row:db.queryForList("select job_id,phase from transfer_jobs where route_id=? and state='RUNNING'",rid)){
   String id=(String)row.get("JOB_ID");
   boolean uncertain="PUBLISHING".equals(row.get("PHASE"));
   engine.tx.executeWithoutResult(s->{
    fence();
    db.update("update transfer_jobs set state=?,next_try=0,updated_at=?,fault=? where job_id=? and state='RUNNING'",uncertain?"REVIEW":"READY",System.currentTimeMillis(),uncertain?"External receipt unknown":"Recovered expired worker lease",id);
    if(uncertain){
     var trace=db.queryForObject("select trace_id from transfer_jobs where job_id=?",String.class,id);
     if(db.update("update flows set problem='REVIEW · external receipt unknown' where trace_id=?",trace)>0)
      TraceLog.add(db,trace,"REVIEW","Check the destination receipt before authorizing another send");
    }
    jobs.log(id,uncertain?"REVIEW":"RECOVERED","system","Interrupted at "+row.get("PHASE"));
    if(uncertain)engine.notices.job(id,"REVIEW");
   });
  }
 }
 void drain(){
  var ids=db.queryForList("select top 50 job_id from transfer_jobs where route_id=? and state in ('READY','RETRY') and next_try<=? and (kind<>'RETURN' or phase='QUARANTINE') order by created_at,job_id",String.class,rid,System.currentTimeMillis());
  try(var links=Brokers.reuse()){for(String id:ids){
   String outcome=run(id,null);
   if(!multi()&&(outcome.equals("RETRY")||outcome.equals("REVIEW"))&&!dest.startsWith("file:")&&!dest.startsWith("queue:")){
    var job=db.queryForMap("select fault,attempts from transfer_jobs where job_id=?",id);
    int attempt=(Integer)job.get("ATTEMPTS");
    db.update("update routes set fault_count=fault_count+1,blocked_until=case when blocked_until>? then blocked_until else ? end,last_fault=? where id=? and lease_id=?",System.currentTimeMillis(),System.currentTimeMillis()+JobStore.backoff(attempt),job.get("FAULT"),rid,lease);
    break;
   }
  }}
 }
 String run(String id,ReturnDelivery.Ack ack){
  fence();
  String target=db.queryForObject("select delivery_to from transfer_jobs where job_id=? and route_id=?",String.class,id,rid);
  if(target!=null&&!target.equals(dest)){
   check(Catalog.targets(route).contains(target));
   var leg=new HashMap<>(route);leg.put("DEST",target);
   return new TransferWorker(engine,leg,lease).run(id,ack);
  }
  long now=System.currentTimeMillis();
  int claimed=db.update("update transfer_jobs set state='RUNNING',attempts=attempts+1,updated_at=? where job_id=? and route_id=? and state in ('READY','RETRY') and next_try<=? and exists(select 1 from routes where id=? and lease_id=?)",now,id,rid,now,rid,lease);
  if(claimed==0)return db.queryForObject("select state from transfer_jobs where job_id=?",String.class,id);
  var job=db.queryForMap("select "+JobStore.FIELDS+",source_ref,output_iv from transfer_jobs where job_id=?",id);
  int attempt=(Integer)job.get("ATTEMPTS");
  String trace=(String)job.get("TRACE_ID"),name=(String)job.get("ITEM");
  jobs.log(id,"CLAIMED","worker","Attempt "+attempt+" · "+job.get("PHASE"));
  try{
   if(options.beforeCall()!=null&&"SEND".equals(job.get("PHASE"))&&!"RETURN".equals(job.get("KIND")))engine.notices.before(route,job,options.beforeCall());
   if("MQ_OUT".equals(job.get("KIND"))){new ChunkTransfer(this).send(job);return "DONE";}
   if("MQ_IN".equals(job.get("KIND"))){new ChunkTransfer(this).publish(job);return "DONE";}
   if("STREAM".equals(job.get("KIND"))){new StreamCopy(this).run(job);return "DONE";}
   byte[] input=jobs.payload(id);
   check(FileOps.hash(input).equals(job.get("DIGEST")));
   if("RETURN".equals(job.get("KIND"))){
    new ReturnDelivery(engine).accept(route,trace,name,input,ack,()->{fence();jobs.finish(id);});
    return "DONE";
   }
   if(!"CLEANUP".equals(job.get("PHASE"))){
    send(job,input);
   }
   fence();
   cleanup(job,input);
   jobs.finish(id);
   return "DONE";
  }catch(Exception failure){
   fence();
   var latest=db.queryForMap("select state,phase from transfer_jobs where job_id=?",id);
   if("DONE".equals(latest.get("STATE"))){
    jobs.log(id,"ACK_UNCERTAIN","worker","Delivery persisted · awaiting broker redelivery");
    throw new IllegalStateException("Acknowledgement uncertain",failure);
   }
   Throwable cause=failure;
   while(cause.getCause()!=null)cause=cause.getCause();
   if(cause instanceof Brokers.MissingQueue){
    long at=System.currentTimeMillis();
    engine.tx.executeWithoutResult(s->{
     fence();
     db.update("update transfer_jobs set state='RETRY',attempts=attempts-1,next_try=?,updated_at=?,fault='Destination queue missing' where job_id=?",at+30000,at,id);
     if(!multi())db.update("update routes set blocked_until=?,last_fault='Destination queue missing' where id=?",at+30000,rid);
     if(db.update("update flows set problem='RETRY · destination queue missing' where trace_id=?",trace)>0)
      TraceLog.add(db,trace,"DELIVERY_FAILED","RETRY · destination queue missing");
     jobs.log(id,"RETRY","worker","Destination queue missing · waiting 30 seconds");
    });
    return "RETRY";
   }
   boolean unknown="PUBLISHING".equals(latest.get("PHASE"));
   boolean retryable=cause instanceof com.jcraft.jsch.JSchException||cause instanceof com.jcraft.jsch.SftpException||cause instanceof IOException||cause instanceof java.util.concurrent.TimeoutException||
     failure instanceof jakarta.jms.JMSException||cause instanceof jakarta.jms.JMSException||failure instanceof TransientDataAccessException;
   if(cause instanceof FileAlreadyExistsException||cause instanceof AccessDeniedException||cause instanceof java.nio.charset.CharacterCodingException)retryable=false;
   String state=unknown?"REVIEW":retryable&&attempt<engine.maxAttempts?"RETRY":"DEAD";
   String error=cause.getClass().getSimpleName()+" · "+latest.get("PHASE");
   String fault=(error+JobStore.describe(failure));
   String full=fault.length()>200?fault.substring(0,200):fault;
   String step="RETURN".equals(job.get("KIND"))?(cause instanceof FileAlreadyExistsException?"SAVE · ":cause instanceof java.security.GeneralSecurityException?"DECRYPT · ":"CONSUME · "):"";
   long at=System.currentTimeMillis();
   long next=state.equals("RETRY")?at+JobStore.backoff(attempt):0;
   engine.tx.executeWithoutResult(s->{
    fence();
    db.update("update transfer_jobs set state=?,fault=?,updated_at=?,next_try=? where job_id=?",state,full,at,next,id);
    jobs.log(id,state,"worker",full);
    db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'FAILED',0)",at,rid,name+" · "+error);
    if(!state.equals("RETRY"))engine.notices.job(id,state);
    if(db.update("update flows set problem=? where trace_id=?",step+state+" · "+error,trace)>0)
     TraceLog.add(db,trace,"DELIVERY_FAILED",state+" · "+error);
   });
   return state;
  }
 }
 void send(Map<String,Object> job,byte[] input)throws Exception{
  String trace=(String)job.get("TRACE_ID"),id=(String)job.get("JOB_ID"),item=(String)job.get("ITEM");
  item=target(item,id);
  final String published=item;
  boolean tracked=db.update("update flows set dispatched=? where trace_id=? and route_id=?",System.currentTimeMillis(),trace,rid)>0;
  if(tracked)TraceLog.add(db,trace,"DISPATCHED","Route #"+rid+" · "+route.get("MODE")+" · attempt "+job.get("ATTEMPTS"));
  byte[] changed=engine.producer.requestBodyAndHeaders("direct:transfer",input,Map.of("mode",route.get("MODE"),"iv",job.get("OUTPUT_IV")),byte[].class);
  byte[] output=options.text()?options.convert(changed,ChunkTransfer.broker(dest)):changed;
  if(route.get("MODE").toString().startsWith("PGP_")){
   check(output.length<=FileOps.MAX);
   jobs.log(id,"OPENPGP","worker",route.get("MODE")+" · "+output.length+" bytes");
  }
  fence();
  if(dest.startsWith("file:")){
   var dir=engine.folder(dest);
   var temp=dir.resolve(".relay-"+id);
   check(options.subfolders()||FileOps.valid(item));
   var target=FileOps.inside(dir,item,true);
   boolean replace=options.overwrite();
   if(!replace&&Files.exists(target,LinkOption.NOFOLLOW_LINKS)&&!Files.exists(temp,LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(item);
   if(!Files.exists(temp,LinkOption.NOFOLLOW_LINKS))Files.write(temp,output,StandardOpenOption.CREATE_NEW);
   if(!Files.isRegularFile(temp,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid staging entry");
   if(Files.size(temp)!=output.length||!Arrays.equals(output,Files.readAllBytes(temp))){
    if(!replace&&Files.exists(target,LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(item);
    Files.delete(temp);
    throw new IOException("Partial staging file removed, retry from spool");
   }
   if(replace)Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
   else if(!Files.exists(target,LinkOption.NOFOLLOW_LINKS))Files.createLink(target,temp);
   else if(Files.isSymbolicLink(target)||!Files.isSameFile(target,temp))throw new FileAlreadyExistsException(item);
  }else if(dest.startsWith("sftp:")){
   try(var out=new StreamFolder(engine,dest)){
    String tmp=".relay-"+id;
    if(!options.overwrite()&&out.info(item)!=null)throw new FileAlreadyExistsException(item);
    if(out.info(tmp)!=null)out.remove(tmp);
    try(var writer=out.append(tmp)){writer.write(output);}
    if(!Arrays.equals(output,out.bounded(tmp)))throw new IOException("SFTP verification failed");
    publishing(id);
    out.publish(tmp,item,options.overwrite());
   }
  }else if(dest.matches("ftps?:.*")){
   final String wanted=item;
   try(var ftp=files.connect(dest)){
    if(!options.overwrite()&&ftp.list().stream().anyMatch(f->f.name().equalsIgnoreCase(wanted)))throw new FileAlreadyExistsException(item);
    publishing(id);
    ftp.write(item,output,options.overwrite());
   }
  }else if(!dest.startsWith("queue:")){
   var binding=engine.catalog.resolve(dest);
   try(var scope=binding.open()){
    var parts=options.parts(output);
    Brokers.send(binding.physical(),item,parts,trace,new Brokers.Format(options.plainMq(),options.text(),!options.split().equals("NONE"),options.mftProperties()),()->publishing(id));
    if(parts.size()>1)jobs.log(id,"SPLIT","worker",parts.size()+" messages sent as one group");
   }
  }
  engine.tx.executeWithoutResult(s->{
   fence();
   if(dest.startsWith("queue:"))db.update("insert into messages(queue,item,payload) values(?,?,?)",dest,published,output);

   long now=System.currentTimeMillis();
   db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",now,"Route #"+rid,route.get("MODE").toString().split(":")[0],src+" → "+dest,published,job.get("DIGEST"));
   db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'DELIVERED',?)",now,rid,published,input.length);
   if(tracked&&!jobs.last(id))TraceLog.add(db,trace,"DESTINATION",dest+" delivered");
   if(tracked&&jobs.last(id)){
    db.update("update flows set confirmed=?,problem=null where trace_id=?",now,trace);
    TraceLog.add(db,trace,"CONFIRMED",dest.startsWith("rabbit:")?"RabbitMQ publisher confirmation received":"Destination accepted delivery");
   }
   db.update("update transfer_jobs set phase='CLEANUP',updated_at=? where job_id=?",now,id);
   jobs.log(id,"RECEIPT","worker","Destination committed · cleanup only");
  });
 }
 void publishing(String id){
  fence();
  check(db.update("update transfer_jobs set phase='PUBLISHING' where job_id=? and state='RUNNING'",id)==1);
  jobs.log(id,"PUBLISHING","worker","External send started");
 }
 void cleanup(Map<String,Object> job,byte[] input)throws Exception{
  String name=job.get("ITEM").toString();
  if(dest.startsWith("file:"))Files.deleteIfExists(engine.folder(dest).resolve(".relay-"+job.get("JOB_ID")));
  if(dest.startsWith("sftp:"))try(var out=new StreamFolder(engine,dest)){
   String tmp=".relay-"+job.get("JOB_ID");if(out.info(tmp)!=null)out.remove(tmp);
  }
  if(leave()||!jobs.last(job.get("JOB_ID").toString()))return;
  if("SQL".equals(job.get("KIND")))db.update("delete from messages where id=? and queue=?",Long.parseLong(job.get("SOURCE_REF").toString()),src);
  if(src.startsWith("sftp:")){
   try(var source=new StreamFolder(engine,src)){
    var before=source.info(name);
    if(before!=null&&before.generation().equals(job.get("SOURCE_REF"))&&Arrays.equals(input,source.bounded(name))&&before.equals(source.info(name))){
     fence();if(marker()&&source.info(name+".ready")!=null)source.remove(name+".ready");source.remove(name);
    }
   }
  }else if(src.startsWith("file:")){
   Path p=FileOps.inside(engine.folder(src),name,false);
   if(Files.notExists(p,LinkOption.NOFOLLOW_LINKS))return;
   if(!generation(p).equals(job.get("SOURCE_REF"))||!Arrays.equals(files.load(src,name),input)){
    jobs.log(job.get("JOB_ID").toString(),"SOURCE_CHANGED","worker","New source generation preserved");return;
   }
   if(marker())Files.deleteIfExists(p.resolveSibling(p.getFileName()+".ready"));
   if("ARCHIVE".equals(route.get("DISPOSITION"))){
    Path archive=engine.root.getParent().resolve("archive").resolve(Long.toString(rid)).resolve(job.get("JOB_ID").toString());
    Files.createDirectories(archive.resolve(name).getParent());
    Files.move(p,archive.resolve(name));
   }else Files.delete(p);
  }else if(src.matches("ftps?:.*")){
   try(var ftp=files.connect(src)){
    if(ftp.list().stream().anyMatch(f->name.equals(f.name()))&&Arrays.equals(ftp.read(name),input)){if(marker()&&ftp.list().stream().anyMatch(f->(name+".ready").equals(f.name())))check(ftp.ftp.deleteFile(name+".ready"));check(ftp.ftp.deleteFile(name));}
   }
  }
 }
}
