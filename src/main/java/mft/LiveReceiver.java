package mft;

import java.util.*;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/** One leased subscription per route. The watchdog checks SQL state, never queue depth. */
final class LiveReceiver {
 final RouteRunner runner;
 final TransferWorker w;
 final int limit;
 volatile Exception failure;
 volatile boolean stopping;
 LiveReceiver(RouteRunner runner,TransferWorker worker){
  this.runner=runner;w=worker;limit=FileOps.MAX+("DECRYPT".equals(w.route.get("MODE"))?PayloadKeys.OVERHEAD:0);
 }
 static boolean enabled(Map<String,Object> route){
  return ChunkTransfer.broker((String)route.get("SOURCE"))&&route.get("CRON_EXPR")==null&&Integer.valueOf(0).equals(route.get("SECONDS"));
 }
 void listen()throws Exception{
  var binding=w.engine.catalog.resolve(w.src);
  try(var scope=binding.open()){
   if(binding.protocol().equals("rabbit"))rabbit(binding.address());
   else jms(binding);
  }finally{runner.listening.remove(w.rid);}
 }
 void supervise()throws Exception{
  w.fence();runner.listening.add(w.rid);
  w.db.update("update routes set fault_count=0,blocked_until=0,last_fault=null where id=? and lease_id=?",w.rid,w.lease);
  try{
   while(!runner.closing){
    if(failure!=null)throw failure;
    if(w.db.queryForObject("select count(*) from routes where id=? and active=1 and seconds=0 and cron_expr is null and lease_id=? and lease_until>?",Integer.class,w.rid,w.lease,System.currentTimeMillis())==0)break;
    synchronized(this){w.drain();}
    Thread.sleep(500);
   }
  }finally{stopping=true;}
 }
 void ready()throws IOException{
  if(stopping||runner.closing||failure!=null)throw new IOException("Listener stopping");
  w.fence();
 }
 void jms(Catalog.Binding binding)throws Exception{
  try(var connection=Brokers.jms(binding.protocol());var session=connection.createSession(true,jakarta.jms.Session.SESSION_TRANSACTED);
      var consumer=session.createConsumer(session.createQueue(binding.address()))){
   connection.setExceptionListener(ex->failure=ex);
   consumer.setMessageListener(message->{
    synchronized(this){
     try{
      ready();
      Brokers.processJms(session,message,binding.address(),w::incoming,limit,w::quarantine,new ChunkTransfer(w)::receive,w.joiner());
      if(!message.propertyExists("RelayChunk")||hasReadyFile())w.drain();
     }catch(Exception error){
      failure=error;
      try{session.rollback();}catch(Exception ignored){}
     }
    }
   });
   connection.start();supervise();
  }
 }
 boolean hasReadyFile(){
  return w.db.queryForObject("select count(*) from transfer_jobs where route_id=? and state='READY' and next_try=0",Integer.class,w.rid)>0;
 }
 void rabbit(String queue)throws Exception{
  boolean paired=w.paired();
  try(var connection=Brokers.rabbit();var channel=connection.createChannel()){
   channel.basicQos(1);
   channel.addShutdownListener(reason->{if(!stopping)failure=new IOException("Closed subscription");});
   channel.basicConsume(queue,false,(tag,delivery)->{
    synchronized(this){
     long seq=delivery.getEnvelope().getDeliveryTag();var acked=new AtomicBoolean();
     ReturnDelivery.Ack ack=()->{channel.basicAck(seq,false);acked.set(true);};
     try{
      ready();var props=delivery.getProperties();var headers=props.getHeaders();var body=delivery.getBody();
      boolean chunk=headers!=null&&headers.containsKey("RelayChunk");
      if(chunk){new ChunkTransfer(w).receive(body);ack.send();}
      else if(paired){
       new ReturnDelivery(w.engine).handle(w.route,w,props,body,ack);
       if(!acked.get()){Thread.sleep(250);channel.basicNack(seq,false,true);return;}
      }else{
       Object name=headers==null?null:headers.get("MftFilename");
       if(Brokers.malformed(name,body.length,limit,props.getMessageId()))w.quarantine(body,"Invalid RabbitMQ envelope");
       else if(w.joiner()!=null&&Brokers.group(headers)!=null)w.join(Brokers.group(headers),Objects.toString(headers.get("MftOriginal"),Objects.toString(name,null)),body,props.getMessageId());
       else w.incoming(Brokers.filename(name),body,props.getMessageId());
       ack.send();
      }
      if(!chunk||hasReadyFile())w.drain();
     }catch(Exception error){failure=error;}
    }
   },tag->failure=new IOException("Subscription cancelled"));
   supervise();
  }finally{synchronized(this){stopping=true;}}
 }
}
