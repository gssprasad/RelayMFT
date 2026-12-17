package mft;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

final class Notices {
 static final int ATTEMPTS=6;
 interface Sender{int post(String call,String body)throws Exception;}
 final JdbcTemplate db;
 volatile Sender sender;
 Notices(JdbcTemplate db){this.db=db;}
 boolean usable(String call){
  return sender!=null&&call.matches("[a-z0-9][a-z0-9_-]{0,31}")&&db.queryForObject("select count(*) from api_calls where call_id=?",Integer.class,call)>0;
 }
 void job(String id,String event){
  if(!event.equals("DELIVERED"))Operations.failed.increment();
  var rows=db.queryForList("select j.job_id,j.trace_id,j.item,j.input_bytes,j.digest,j.delivery_to,j.fault,r.id as route_id,r.source,r.dest,r.options_data from transfer_jobs j join routes r on r.id=j.route_id where j.job_id=?",id);
  if(rows.isEmpty())return;
  var row=rows.getFirst();
  var body=new LinkedHashMap<String,Object>();
  boolean ok=event.equals("DELIVERED");
  body.put("text","Relay: "+row.get("ITEM")+(ok?" delivered":" "+event.toLowerCase(Locale.ROOT)+" · "+row.get("FAULT"))+" · "+row.get("SOURCE")+" → "+(ok?row.get("DEST"):row.get("DELIVERY_TO")));
  body.put("event",event);body.put("jobId",row.get("JOB_ID"));body.put("transactionId",row.get("TRACE_ID"));
  body.put("routeId",row.get("ROUTE_ID"));body.put("source",row.get("SOURCE"));body.put("destination",ok?row.get("DEST"):row.get("DELIVERY_TO"));
  body.put("file",row.get("ITEM"));body.put("bytes",row.get("INPUT_BYTES"));body.put("sha256",row.get("DIGEST"));
  body.put("error",ok?null:row.get("FAULT"));body.put("time",java.time.Instant.now().toString());
  queue(row,ok,body);
 }
 void before(Map<String,Object> route,Map<String,Object> job,String call)throws Exception{
  var body=new LinkedHashMap<String,Object>();
  body.put("text","Relay: about to send "+job.get("ITEM")+" · "+route.get("SOURCE")+" → "+job.get("DELIVERY_TO"));body.put("event","BEFORE_TRANSFER");
  body.put("jobId",job.get("JOB_ID"));body.put("transactionId",job.get("TRACE_ID"));body.put("routeId",route.get("ID"));body.put("source",route.get("SOURCE"));body.put("destination",job.get("DELIVERY_TO"));
  body.put("file",job.get("ITEM"));body.put("bytes",job.get("INPUT_BYTES"));body.put("sha256",job.get("DIGEST"));body.put("attempt",job.get("ATTEMPTS"));body.put("time",java.time.Instant.now().toString());
  int status=sender==null?0:sender.post(call,RouteOptions.JSON.writeValueAsString(body));
  if(status<200||status>=300)throw new java.io.IOException(status==0?"The pre-transfer call "+call+" could not be reached":"The pre-transfer call "+call+" answered HTTP "+status);
 }
 void route(long id,String fault){
  var row=db.queryForMap("select id as route_id,source,dest,options_data from routes where id=?",id);
  var body=new LinkedHashMap<String,Object>();
  body.put("text","Relay: cannot check "+row.get("SOURCE")+" · "+fault);body.put("event","SOURCE_UNAVAILABLE");
  body.put("routeId",id);body.put("source",row.get("SOURCE"));body.put("destination",row.get("DEST"));body.put("error",fault);body.put("time",java.time.Instant.now().toString());
  queue(row,false,body);
 }
 private void queue(Map<String,Object> row,boolean ok,Map<String,Object> body){
  var options=RouteOptions.of(row);
  String call=ok?options.onSuccess():options.onFailure();
  if(call==null)return;
  try{db.update("insert into notices(call_id,route_id,body,attempts,next_try) values(?,?,?,0,0)",call,row.get("ROUTE_ID"),RouteOptions.JSON.writeValueAsString(body));}
  catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new IllegalStateException(ex);}
 }
 void dispatch(){
  long now=System.currentTimeMillis();
  for(var row:db.queryForList("select top 20 id,call_id,route_id,body,attempts from notices where next_try<=? order by id",now)){
   int attempt=(Integer)row.get("ATTEMPTS");
   if(db.update("update notices set attempts=attempts+1,next_try=? where id=? and attempts=?",now+120_000,row.get("ID"),attempt)!=1)continue;
   Thread.startVirtualThread(()->deliver(row,attempt+1));
  }
 }
 void deliver(Map<String,Object> row,int attempt){
  int status=0;
  try{status=sender.post((String)row.get("CALL_ID"),(String)row.get("BODY"));}catch(Exception failed){}
  if(status>=200&&status<300){db.update("delete from notices where id=?",row.get("ID"));return;}
  if(attempt<ATTEMPTS){db.update("update notices set next_try=? where id=?",System.currentTimeMillis()+JobStore.backoff(attempt),row.get("ID"));return;}
  db.update("insert into events(stamp,route,item,status,bytes) values(?,?,?,'FAILED',0)",System.currentTimeMillis(),row.get("ROUTE_ID"),"Notification "+row.get("CALL_ID")+" failed · HTTP "+status);
  db.update("delete from notices where id=?",row.get("ID"));
 }
}
