package mft;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/** What an AI agent can look up. Every query is limited to the routes the agent may see, and nothing here returns file contents. */
final class AiTools {
 static final int MOST=14_000;
 static final String ROUTE="{\"type\":\"object\",\"properties\":{\"route_id\":{\"type\":\"integer\"}}}";
 final Engine e;
 final Assistant desk;
 final String agent,chat,actor;
 final Set<String> sources;
 final boolean suggests;
 final ZoneId zone;
 AiTools(Engine e,Assistant desk,String agent,String chat,String actor,Set<String> sources,boolean suggests,ZoneId zone){this.e=e;this.desk=desk;this.agent=agent;this.chat=chat;this.actor=actor;this.sources=sources;this.suggests=suggests;this.zone=zone;}
 static String clean(String text,int most){
  if(text==null)return "";
  String s=text.replaceAll("\\p{Cntrl}"," ").replaceAll("//[^/@\\s]+@","//…@").replaceAll("(?i)(password|passwd|pwd|secret|token|api[-_]?key|authorization|accountkey|sharedaccesskey|sig)(\\s*[=:]\\s*)(bearer\\s+)?[^\\s;,&]+","$1$2…").replaceAll("\\b(sk|relay)[-_][A-Za-z0-9_-]{16,}","…");
  return s.length()>most?s.substring(0,most)+"…":s;
 }
 List<AiClient.Tool> list(){
  var all=new ArrayList<>(List.of(
   new AiClient.Tool("overview","Current totals: routes, transfers by state, last 24 hours, queues waiting.","{\"type\":\"object\",\"properties\":{}}"),
   new AiClient.Tool("list_routes","Routes with their source, destinations, schedule, protection, whether they are active, and the last connection fault.",ROUTE),
   new AiClient.Tool("find_transfers","Find transfers, newest first, at most 40. Use it to see what failed and why.","{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"description\":\"Part of a file name, source, destination, error or ID\"},\"state\":{\"type\":\"string\",\"enum\":[\"FAILED\",\"REVIEW\",\"RETRYING\",\"WAITING\",\"SENDING\",\"DELIVERED\",\"CANCELLED\"]},\"route_id\":{\"type\":\"integer\"},\"hours\":{\"type\":\"integer\",\"description\":\"Only transfers updated in this many past hours\"}}}"),
   new AiClient.Tool("transfer_details","Everything Relay recorded about one transfer, step by step.","{\"type\":\"object\",\"properties\":{\"transfer_id\":{\"type\":\"string\"}},\"required\":[\"transfer_id\"]}"),
   new AiClient.Tool("connection_problems","Sources Relay could not check and notifications it could not send in the last 7 days.","{\"type\":\"object\",\"properties\":{}}"),
   new AiClient.Tool("volume","Delivered and failed counts and bytes per route for each day, to spot missing files or unusual volumes.","{\"type\":\"object\",\"properties\":{\"route_id\":{\"type\":\"integer\"},\"days\":{\"type\":\"integer\",\"description\":\"1 to 31\"}}}")));
  if(sources==null){
   all.add(new AiClient.Tool("list_agents","File transfer agents on other machines: online or not, folders, last contact and errors.","{\"type\":\"object\",\"properties\":{}}"));
   all.add(new AiClient.Tool("list_locations","Saved servers, queues and folders a route can use.","{\"type\":\"object\",\"properties\":{}}"));
  }
  if(suggests)all.add(new AiClient.Tool("suggest_change","Ask a person to approve one change. Nothing changes until they approve it. "+(sources==null?"CREATE_ROUTE adds a paused route. ":"")+"Use RETRY_TRANSFER only when the cause is likely fixed.",
   "{\"type\":\"object\",\"properties\":{\"action\":{\"type\":\"string\",\"enum\":[\"RETRY_TRANSFER\",\"PAUSE_ROUTE\",\"RESUME_ROUTE\""+(sources==null?",\"CREATE_ROUTE\"":"")+"]},\"target\":{\"type\":\"string\",\"description\":\"Transfer ID for RETRY_TRANSFER, route ID for PAUSE_ROUTE and RESUME_ROUTE\"},\"reason\":{\"type\":\"string\",\"description\":\"One or two short sentences for the person who decides\"}"+
   (sources==null?",\"route\":{\"type\":\"object\",\"description\":\"For CREATE_ROUTE\",\"properties\":{\"source\":{\"type\":\"string\",\"description\":\"file:name for a local folder, queue:name, or protocol:server/location from list_locations\"},\"destinations\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"file_mask\":{\"type\":\"string\",\"description\":\"Such as *.xml. Folders only\"},\"check_every_seconds\":{\"type\":\"integer\",\"description\":\"0 means as soon as files arrive\"},\"keep_source_file\":{\"type\":\"boolean\"}},\"required\":[\"source\",\"destinations\"]}":"")+"},\"required\":[\"action\",\"reason\"]}"));
  return all;
 }
 String when(Object ms){return ms==null||((Number)ms).longValue()<=0?null:DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(Instant.ofEpochMilli(((Number)ms).longValue()).atZone(zone));}
 String scope(List<Object> params){
  if(sources==null)return "";
  params.addAll(sources);return " and r.source in ("+String.join(",",Collections.nCopies(sources.size(),"?"))+")";
 }
 static int number(JsonNode in,String key,int fallback,int low,int high){return in.path(key).isNumber()?Math.max(low,Math.min(high,in.path(key).asInt())):fallback;}
 String run(AiClient.Call call){
  Object result;
  try{
   var in=call.input();
   result=switch(call.name()){
    case "overview"->overview();
    case "list_routes"->routes(in);
    case "find_transfers"->transfers(in);
    case "transfer_details"->details(in.path("transfer_id").asText());
    case "connection_problems"->problems();
    case "volume"->volume(in);
    case "list_agents"->sources==null?agents():"Not available";
    case "list_locations"->sources==null?locations():"Not available";
    case "suggest_change"->suggests?desk.suggest(this,in):"Not available";
    default->"There is no such tool";
   };
  }catch(RuntimeException ex){result="This lookup failed. Check the values";}
  String text=result instanceof String s?s:Agents.json(result);
  return text.length()>MOST?text.substring(0,MOST)+"… (shortened, ask for less)":text;
 }
 Object overview(){
  var p=new ArrayList<Object>();String scope=scope(p);var out=new LinkedHashMap<String,Object>();
  out.put("now",when(System.currentTimeMillis()));
  out.put("routes",e.db.queryForMap("select count(*) as TOTAL,sum(case when r.active=1 then 1 else 0 end) as ACTIVE,sum(case when r.active=1 and r.fault_count>0 then 1 else 0 end) as CANNOT_CONNECT from routes r where r.retired=0"+scope,p.toArray()));
  out.put("transfers",e.db.query("select j.state,j.phase,count(*) from transfer_jobs j join routes r on r.id=j.route_id where 1=1"+scope+" group by j.state,j.phase",(rs,n)->Map.entry(Automation.word(rs.getString(1),rs.getString(2)),rs.getLong(3)),p.toArray()).stream().collect(Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue,Long::sum,TreeMap::new)));
  p.addFirst(System.currentTimeMillis()-86_400_000L);
  out.put("last24hours",e.db.queryForList("select v.status as STATUS,count(*) as TOTAL,sum(v.bytes) as BYTES from events v join routes r on r.id=v.route where v.stamp>=?"+scope+" group by v.status",p.toArray()));
  return out;
 }
 Object routes(JsonNode in){
  var p=new ArrayList<Object>();String scope=scope(p);
  if(in.path("route_id").isNumber()){scope+=" and r.id=?";p.add(in.path("route_id").asLong());}
  return e.db.queryForList("select top 100 * from routes r where r.retired=0"+scope+" order by r.id",p.toArray()).stream().map(r->{
   var out=new LinkedHashMap<String,Object>();
   out.put("route_id",r.get("ID"));out.put("source",r.get("SOURCE"));out.put("destinations",Catalog.targets(r));out.put("active",r.get("ACTIVE"));out.put("protection",r.get("MODE").toString().split(":")[0]);out.put("file_mask",r.get("MASK"));
   out.put("schedule",r.get("CRON_EXPR")!=null?"cron "+r.get("CRON_EXPR")+" "+r.get("ZONE_ID"):((Number)r.get("SECONDS")).intValue()>0?"every "+r.get("SECONDS")+" seconds":"on arrival");
   if(((Number)r.get("FAULT_COUNT")).intValue()>0){out.put("failed_checks",r.get("FAULT_COUNT"));out.put("last_fault",clean((String)r.get("LAST_FAULT"),200));}
   return out;
  }).toList();
 }
 Map<String,Object> transfer(Map<String,Object> r){
  var out=new LinkedHashMap<String,Object>();
  out.put("transfer_id",r.get("JOB_ID"));out.put("file",clean((String)r.get("ITEM"),200));out.put("route_id",r.get("ROUTE_ID"));out.put("source",r.get("SOURCE"));out.put("destination",r.get("DELIVERY_TO"));
  out.put("state",Automation.word((String)r.get("STATE"),(String)r.get("PHASE")));out.put("attempts",r.get("ATTEMPTS"));out.put("bytes",r.get("INPUT_BYTES"));out.put("picked_up",when(r.get("CREATED_AT")));out.put("updated",when(r.get("UPDATED_AT")));
  if(r.get("FAULT")!=null)out.put("error",clean((String)r.get("FAULT"),200));
  return out;
 }
 static final String JOB="j.job_id,j.item,j.route_id,r.source,j.delivery_to,j.state,j.phase,j.attempts,j.input_bytes,j.created_at,j.updated_at,j.fault";
 Object transfers(JsonNode in){
  var p=new ArrayList<Object>();String where=scope(p);
  String text=in.path("text").asText("").strip();
  if(!text.isEmpty()){where+=" and (j.item like ? or r.source like ? or j.delivery_to like ? or j.fault like ? or j.job_id like ? or j.trace_id like ?)";p.addAll(Collections.nCopies(6,"%"+(text.length()>150?text.substring(0,150):text)+"%"));}
  where+=switch(in.path("state").asText("")){case "FAILED"->" and j.state='DEAD'";case "REVIEW"->" and j.state='REVIEW'";case "RETRYING"->" and j.state='RETRY'";case "WAITING"->" and j.state='READY'";case "SENDING"->" and j.state='RUNNING'";case "DELIVERED"->" and j.state='DONE' and j.phase<>'CANCELLED'";case "CANCELLED"->" and j.phase='CANCELLED'";default->"";};
  if(in.path("route_id").isNumber()){where+=" and j.route_id=?";p.add(in.path("route_id").asLong());}
  if(in.path("hours").isNumber()){where+=" and j.updated_at>=?";p.add(System.currentTimeMillis()-number(in,"hours",24,1,8760)*3_600_000L);}
  int total=e.db.queryForObject("select count(*) from transfer_jobs j join routes r on r.id=j.route_id where 1=1"+where,Integer.class,p.toArray());
  return Map.of("matching",total,"transfers",e.db.queryForList("select top 40 "+JOB+" from transfer_jobs j join routes r on r.id=j.route_id where 1=1"+where+" order by j.updated_at desc,j.job_id",p.toArray()).stream().map(this::transfer).toList());
 }
 Map<String,Object> job(String id){
  var p=new ArrayList<Object>(List.of(id));
  var rows=e.db.queryForList("select "+JOB+" from transfer_jobs j join routes r on r.id=j.route_id where j.job_id=?"+scope(p),p.toArray());
  return rows.isEmpty()?null:rows.getFirst();
 }
 Object details(String id){
  var row=job(id);if(row==null)return "No such transfer";
  var out=transfer(row);
  out.put("steps",e.db.query("select top 60 stamp,action_name,actor,detail from job_history where job_id=? order by id desc",(rs,n)->when(rs.getLong(1))+" "+rs.getString(2)+" by "+rs.getString(3)+": "+clean(rs.getString(4),250),id).reversed());
  return out;
 }
 Object problems(){
  var p=new ArrayList<Object>(List.of(System.currentTimeMillis()-7*86_400_000L));
  String scope=scope(p);
  return e.db.query("select top 40 e.route,r.source,e.item,count(*),min(e.stamp),max(e.stamp),r.fault_count from events e join routes r on r.id=e.route where "+Jobs.PROBLEMS+" and e.stamp>?"+scope+" group by e.route,r.source,e.item,r.fault_count order by max(e.stamp) desc",(rs,n)->{
   var out=new LinkedHashMap<String,Object>();out.put("route_id",rs.getLong(1));out.put("source",rs.getString(2));out.put("problem",clean(rs.getString(3),200));out.put("times",rs.getLong(4));out.put("first",when(rs.getLong(5)));out.put("last",when(rs.getLong(6)));out.put("still_failing",rs.getInt(7)>0);return out;
  },p.toArray());
 }
 Object volume(JsonNode in){
  int days=number(in,"days",7,1,31);long offset=zone.getRules().getOffset(Instant.now()).getTotalSeconds()*1000L;
  long today=Math.floorDiv(System.currentTimeMillis()+offset,86_400_000L);
  var p=new ArrayList<Object>(List.of((today-days+1)*86_400_000L-offset));String scope=scope(p);
  if(in.path("route_id").isNumber()){scope+=" and r.id=?";p.add(in.path("route_id").asLong());}
  var found=new TreeMap<String,Map<String,long[]>>();
  String day="floor((v.stamp+("+offset+"))/86400000.0)";
  e.db.query("select v.route,r.source,"+day+",v.status,count(*),sum(v.bytes) from events v join routes r on r.id=v.route where v.stamp>=?"+scope+" group by v.route,r.source,"+day+",v.status",(org.springframework.jdbc.core.RowCallbackHandler)rs->{
   var c=found.computeIfAbsent("#"+rs.getLong(1)+" "+rs.getString(2),k->new TreeMap<>()).computeIfAbsent(LocalDate.ofEpochDay(rs.getLong(3)).toString(),k->new long[3]);
   if("DELIVERED".equals(rs.getString(4))){c[0]+=rs.getLong(5);c[2]+=rs.getLong(6);}else c[1]+=rs.getLong(5);
  },p.toArray());
  return Map.of("days",days,"columns","delivered, failed or problem events, bytes delivered","routes",found);
 }
 Object agents(){
  return e.db.queryForList("select * from transfer_agents order by agent_name").stream().map(r->{
   var out=new LinkedHashMap<String,Object>();Long seen=(Long)r.get("SEEN_MS");
   out.put("agent",r.get("AGENT_NAME"));out.put("online",seen!=null&&System.currentTimeMillis()-seen<Agents.QUIET);out.put("paused",r.get("PAUSED"));out.put("installed",r.get("JOINED_MS")!=null);out.put("last_contact",when(seen));
   out.put("folders",Agents.folders(r.get("FOLDERS_DATA")).stream().map(f->(f.sends()?"sends to ":"receives from ")+f.location()).toList());
   if(r.get("REPORT_DATA")!=null)Agents.text(r.get("REPORT_DATA").toString()).forEach((k,v)->{if(k.equals("error")||k.toString().startsWith("folder."))out.put(k.toString(),clean(v.toString(),200));});
   return out;
  }).toList();
 }
 Object locations(){
  return Map.of("saved",e.db.query("select s.protocol,s.server_id,l.location_id from relay_servers s join relay_locations l on l.server_id=s.server_id order by s.server_id,l.location_id",(rs,n)->rs.getString(1).toLowerCase(Locale.ROOT)+":"+rs.getString(2)+"/"+rs.getString(3)),
   "in_use",e.db.queryForList("select distinct source from routes where retired=0",String.class),"note","Local folders are written file:name and internal queues queue:name. New names are allowed");
 }
}
