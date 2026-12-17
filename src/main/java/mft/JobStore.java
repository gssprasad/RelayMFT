package mft;

import java.util.*;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DuplicateKeyException;

/** SQL is the source of truth. The spool is sealed with a separate, derived AES key. */
final class JobStore {
 static final class IdentityConflict extends IllegalStateException {}
 final JdbcTemplate db;
 final TransactionTemplate tx;
 final SecretKeySpec spoolKey;
 final Notices notices;
 private final SecureRandom random=new SecureRandom();
 static final String FIELDS="JOB_ID,ROUTE_ID,TRACE_ID,ITEM,DIGEST,INPUT_BYTES,STATE,PHASE,ATTEMPTS,NEXT_TRY,CREATED_AT,UPDATED_AT,FAULT,KIND,STREAM_BYTES,DELIVERY_TO,GROUP_ID";
 JobStore(Engine engine)throws Exception{
  db=engine.db;tx=engine.tx;notices=engine.notices;
  var mac=javax.crypto.Mac.getInstance("HmacSHA256");
  mac.init(new SecretKeySpec(engine.key,"HmacSHA256"));
  spoolKey=new SecretKeySpec(mac.doFinal("Relay/2/job-spool/v1".getBytes(StandardCharsets.UTF_8)),"AES");
 }
 byte[] crypt(String id,byte[] bytes,boolean seal)throws Exception{
  byte[] nonce=seal?random.generateSeed(12):Arrays.copyOf(bytes,12);
  var c=Cipher.getInstance("AES/GCM/NoPadding");
  c.init(seal?Cipher.ENCRYPT_MODE:Cipher.DECRYPT_MODE,spoolKey,new GCMParameterSpec(128,nonce));
  c.updateAAD(id.getBytes(StandardCharsets.UTF_8));
  if(!seal)return c.doFinal(bytes,12,bytes.length-12);
  return java.nio.ByteBuffer.allocate(bytes.length+28).put(nonce).put(c.doFinal(bytes)).array();
 }
 void log(String job,String action,String actor,String detail){
  db.update("insert into job_history(job_id,stamp,action_name,actor,detail) values(?,?,?,?,?)",job,System.currentTimeMillis(),action,actor,detail);
  org.slf4j.LoggerFactory.getLogger("relay.jobs").info("job={} action={} actor={} detail={}",job,action,actor,detail);
 }
 String enqueue(Map<String,Object> route,String kind,String name,byte[] bytes,String ref,String trace)throws Exception{
  return stage(route,kind,name,bytes,ref,trace,FileOps.hash(bytes),bytes.length);
 }
 String stage(Map<String,Object> route,String kind,String name,byte[] bytes,String ref,String trace,String digest,long length)throws Exception{
  long rid=(Long)route.get("ID");

  boolean message=kind.equals("MQ_IN")||kind.equals("BROKER")||kind.equals("RETURN");
  if(message&&ref.length()>512)throw new IllegalArgumentException("Invalid message identity");
  String identity=rid+"|"+kind+"|"+(message?ref:name+"|"+ref+"|"+digest);
  String dedup=FileOps.hash(identity.getBytes(StandardCharsets.UTF_8));
  var prior=db.queryForList("select job_id from transfer_jobs where dedup_key=?",String.class,dedup);
  if(!prior.isEmpty()){
   String existing=prior.getFirst();
   if(message&&!digest.equals(db.queryForObject("select digest from transfer_jobs where job_id=?",String.class,existing)))
    throw new IdentityConflict();
   return existing;
  }
  String id=UUID.randomUUID().toString();
  var flows=db.queryForList("select top 1 trace_id from flows where route_id=? and item=? and digest=? and confirmed is null order by received desc",String.class,rid,name,digest);
  String correlation=trace!=null?trace:flows.isEmpty()?id:flows.getFirst();
  var destinations=kind.equals("INVALID")?List.of(route.get("DEST").toString()):Catalog.targets(route);
  long now=System.currentTimeMillis();
  try{
   tx.executeWithoutResult(s->{
    for(String dest:destinations){
     boolean first=dest.equals(destinations.getFirst());
     String child=first?id:UUID.randomUUID().toString();
     try{
      byte[] sealed=bytes==null?null:crypt(child,bytes,true);
      String childKey=first?dedup:FileOps.hash((dedup+"|"+dest).getBytes(StandardCharsets.UTF_8));
      String childKind=!first&&kind.equals("RETURN")?"BROKER":kind;
      db.update("insert into transfer_jobs(job_id,route_id,trace_id,item,dedup_key,source_ref,digest,input_bytes,state,phase,next_try,created_at,updated_at,snapshot_data,output_iv,kind,delivery_to,group_id) values(?,?,?,?,?,?,?,?,'READY','SEND',?,?,?,?,?,?,?,?)",
     child,rid,correlation,name,childKey,ref,digest,length,now,now,now,new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.VARBINARY,sealed),random.generateSeed(12),childKind,dest,id);
      log(child,"STAGED","system",dest+" · "+length+" bytes"+(bytes==null?" · stream":" · encrypted snapshot"));
     }catch(org.springframework.dao.DataAccessException ex){throw ex;}
      catch(Exception ex){throw new IllegalStateException(ex);}
    }
   });
   return id;
  }catch(DuplicateKeyException duplicate){
   return db.queryForObject("select job_id from transfer_jobs where dedup_key=?",String.class,dedup);
  }
 }
 byte[] payload(String id)throws Exception{
  byte[] bytes=db.queryForObject("select snapshot_data from transfer_jobs where job_id=?",(rs,n)->rs.getBytes(1),id);
  return crypt(id,bytes,false);
 }
 static String describe(Throwable failure){
  String text=null;Throwable cause=failure;
  for(;cause!=null;cause=cause.getCause()){
   String message=cause.getMessage();
   if(message!=null&&!message.isBlank())text=message;
   if(cause.getCause()==cause)break;
  }
  if(text==null)return "";
  text=text.replaceAll("[\\p{Cntrl}\\s]+"," ").trim();
  return " · "+(text.length()>150?text.substring(0,150):text);
 }
 static long backoff(int attempt){
  return Math.min(300_000L,5000L << Math.min(6,Math.max(0,attempt-1)));
 }
 boolean last(String id){
  return db.queryForObject("select count(*) from transfer_jobs where group_id=(select group_id from transfer_jobs where job_id=?) and job_id<>? and (state<>'DONE' or phase='CANCELLED')",Integer.class,id,id)==0;
 }
 void expireChunks(int minutes){
  long now=System.currentTimeMillis(),limit=now-minutes*60_000L;
  for(var row:db.queryForList("select job_id,route_id,trace_id,item,stream_bytes,input_bytes from transfer_jobs where state='READY' and phase='ASSEMBLING' and updated_at<?",limit)){
   String id=(String)row.get("JOB_ID"),fault="Missing chunks · received "+row.get("STREAM_BYTES")+((Long)row.get("INPUT_BYTES")>0?" of "+row.get("INPUT_BYTES"):"")+" bytes";
   tx.executeWithoutResult(s->{
    if(db.update("update transfer_jobs set state='DEAD',fault=? where job_id=? and state='READY' and phase='ASSEMBLING' and updated_at<?",fault,id,limit)==0)return;
    log(id,"CHUNK_TIMEOUT","system",fault+" · no chunk for "+minutes+" minutes");
    db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'FAILED',0)",now,row.get("ROUTE_ID"),row.get("ITEM")+" · Missing chunks");
    if(db.update("update flows set problem=? where trace_id=?","DEAD · "+fault,row.get("TRACE_ID"))>0)
     TraceLog.add(db,(String)row.get("TRACE_ID"),"DELIVERY_FAILED","DEAD · "+fault);
    notices.job(id,"DEAD");
   });
  }
 }
 void finish(String id){
  tx.executeWithoutResult(s->{
   App.check(db.update("update transfer_jobs set state='DONE',phase='COMPLETE',snapshot_data=null,updated_at=?,fault=null where job_id=? and state='RUNNING'",System.currentTimeMillis(),id)==1);
   log(id,"DONE","worker","Receipt committed · spool released");
   if(last(id))notices.job(id,"DELIVERED");
   var job=db.queryForMap("select input_bytes,created_at from transfer_jobs where job_id=?",id);
   Operations.delivered.increment();Operations.bytes.add((Long)job.get("INPUT_BYTES"));Operations.millis.add(System.currentTimeMillis()-(Long)job.get("CREATED_AT"));
  });
 }
}
