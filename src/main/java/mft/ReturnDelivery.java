package mft;
import java.nio.file.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Continue a gateway upload through a paired RabbitMQ decryption route. */
final class ReturnDelivery {
 final Engine engine;
 final JdbcTemplate db;
 final FileOps files;
 ReturnDelivery(Engine engine){this.engine=engine;db=engine.db;files=new FileOps(engine);}
 interface Ack { void send() throws Exception; }
 void poll(Map<String,Object> route,TransferWorker worker)throws Exception{
  var binding=engine.catalog.resolve(route.get("SOURCE").toString());
  String queue=binding.address();
  try(var scope=binding.open();var connection=Brokers.rabbit();var channel=connection.createChannel()){
   for(int i=0;i<50;i++){
    var message=channel.basicGet(queue,false);
    if(message==null)return;
    handle(route,worker,message.getProps(),message.getBody(),()->channel.basicAck(message.getEnvelope().getDeliveryTag(),false));
   }
  }
 }
 void handle(Map<String,Object> route,TransferWorker worker,com.rabbitmq.client.AMQP.BasicProperties properties,byte[] body,Ack ack)throws Exception{
    var props=properties;
    var headers=props.getHeaders();
    if(headers!=null&&headers.containsKey("RelayChunk")){
     new ChunkTransfer(worker).receive(body);
     ack.send();
     return;
    }
    String trace=props.getMessageId();
    String item=headers==null?null:Objects.toString(headers.get("MftFilename"),null);
    if(trace==null||!trace.matches("[a-fA-F0-9-]{36}")||!FileOps.valid(item)||trace.length()>36||body.length>FileOps.MAX+PayloadKeys.OVERHEAD)
    {
     worker.quarantine(body,"Invalid RabbitMQ return envelope");
     ack.send();
     return;
    }
    // A fast receiver may observe the message before the producer commits its receipt.
    if(db.queryForObject("select count(*) from flows where trace_id=? and confirmed is null",Integer.class,trace)>0)return;

    if(db.queryForObject("select count(*) from flows where trace_id=?",Integer.class,trace)==0
       &&db.queryForObject("select count(*) from transfer_jobs j join routes r on j.route_id=r.id where j.trace_id=? and r.mode='ENCRYPT' and j.delivery_to=?",Integer.class,trace,route.get("SOURCE"))>0){
     try{engine.jobs.enqueue(route,"BROKER",item,body,trace,trace);}
     catch(JobStore.IdentityConflict conflict){worker.quarantine(body,"Conflicting broker identity");}
     ack.send();return;
    }
    String job;
    try{job=engine.jobs.enqueue(route,"RETURN",item,body,trace,trace);}
    catch(JobStore.IdentityConflict conflict){worker.quarantine(body,"Conflicting return identity");ack.send();return;}
    var old=db.queryForMap("select state,digest,item from transfer_jobs where job_id=?",job);
    if(!FileOps.hash(body).equals(old.get("DIGEST"))||!item.equals(old.get("ITEM")))
     {worker.quarantine(body,"Conflicting return metadata");ack.send();return;}
    if("DONE".equals(old.get("STATE"))){
     ack.send();
     if(db.queryForObject("select count(*) from flow_log where trace_id=? and stage='ACK_SENT'",Integer.class,trace)==0){
      TraceLog.add(db,trace,"ACK_SENT","Redelivery acknowledged using committed receipt");
      db.update("update flows set problem=null where trace_id=?",trace);
     }
     engine.jobs.log(job,"DUPLICATE","worker","Redelivery acknowledged without writing");
     return;
    }
    String state=worker.run(job,ack);
    if(state.equals("DEAD")){
     // The encrypted SQL dead letter is now responsible for replay. Never discard a failed body.
     if(db.update("update transfer_jobs set phase='QUARANTINE' where job_id=? and state='DEAD' and snapshot_data is not null",job)!=1)return;
     engine.jobs.log(job,"QUARANTINED","worker","Retained encrypted message for operator replay");
     ack.send();
     TraceLog.add(db,trace,"QUARANTINED","Broker message moved to persistent dead letters");
    }else if(!state.equals("DONE"))return;
 }
 void accept(Map<String,Object> route,String trace,String name,byte[] encrypted,Ack ack)throws Exception{
  accept(route,trace,name,encrypted,ack,()->{});
 }
 void accept(Map<String,Object> route,String trace,String name,byte[] encrypted,Ack ack,Runnable complete)throws Exception{
  String dest=route.get("DEST").toString();
  var rows=db.queryForList("select f.item as ITEM,f.digest as DIGEST,f.actor as ACTOR,r.dest,r.targets from flows f join routes r on f.route_id=r.id where f.trace_id=? and r.mode='ENCRYPT' and f.confirmed is not null",trace);
  if(rows.size()==1&&Catalog.targets(rows.getFirst()).stream().noneMatch(x->engine.catalog.canonical(x).equals(engine.catalog.canonical(route.get("SOURCE").toString()))))throw new IllegalStateException("Wrong queue");
  if(rows.size()!=1)throw new IllegalStateException("Missing upload correlation");
  var upload=rows.getFirst();
  String stage="CONSUME";
  try{
   TraceLog.add(db,trace,"CONSUMED","Route #"+route.get("ID")+" · RabbitMQ · "+encrypted.length+" encrypted bytes");
   FileOps.validate(name);
   if(!name.equals(upload.get("ITEM"))||encrypted.length<28||encrypted.length>FileOps.MAX+PayloadKeys.OVERHEAD)throw new IllegalArgumentException("Invalid message metadata");
   var aliases=db.queryForList("select virtual_name from mounts where account_name=? and location=? and permission in ('DOWNLOAD','BOTH','FULL') order by virtual_name",String.class,upload.get("ACTOR"),dest);
   if(aliases.isEmpty())throw new IllegalStateException("No download permission");
   stage="DECRYPT";
   byte[] plain=engine.transform(encrypted,"DECRYPT");
   String hash=FileOps.hash(plain);
   if(!hash.equals(upload.get("DIGEST")))throw new java.security.DigestException("Upload checksum mismatch");
   TraceLog.add(db,trace,"DECRYPTED","AES-GCM authenticated · original SHA-256 matched · "+plain.length+" bytes");
   stage="SAVE";
   String output=TransferWorker.version(route,name,trace);
   boolean exists=Files.exists(engine.folder(dest).resolve(output),LinkOption.NOFOLLOW_LINKS);
   if(!exists)files.write(dest,output,plain);
   if(!hash.equals(FileOps.hash(files.read(dest,output))))throw new FileAlreadyExistsException(name);
   engine.tx.executeWithoutResult(s->{
    db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",System.currentTimeMillis(),"Route #"+route.get("ID"),"DECRYPT",route.get("SOURCE")+" → "+dest,output,hash);
    db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'DELIVERED',?)",System.currentTimeMillis(),route.get("ID"),output,encrypted.length);
    TraceLog.add(db,trace,"SAVED",(exists?"Verified identical file in ":"Saved and verified in ")+aliases.getFirst()+" · SHA-256 "+hash);
    db.update("update flows set output_item=?,receiver_id=? where trace_id=?",output,route.get("ID"),trace);
    complete.run();
    db.update("update flows set problem=null where trace_id=?",trace);
   });
   stage="ACK";
   if(ack!=null)ack.send();
   TraceLog.add(db,trace,"ACK_SENT",ack==null?"Recovered from durable dead letter · original message quarantined":"Consumer acknowledgement sent after file verification");
  }catch(Exception error){
   String detail=stage+" · "+error.getClass().getSimpleName()+" · route #"+route.get("ID")+" requires review";
   TraceLog.add(db,trace,stage+"_FAILED",detail);
   db.update("update flows set problem=? where trace_id=?",detail,trace);
   throw error;
  }
 }
}
