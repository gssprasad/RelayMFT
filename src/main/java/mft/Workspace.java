package mft;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import static mft.App.check;

@RestController
@RequestMapping("/api")
class Workspace {
 final Engine engine;
 final Catalog catalog;
 @org.springframework.beans.factory.annotation.Value("${relay.allow-internal-api:false}") boolean internal;
 Workspace(Engine engine){this.engine=engine;catalog=engine.catalog;engine.notices.sender=(id,body)->{var call=decode(id,stored(id));check(call.method.equals("POST"));return send(call,body);};}
 @GetMapping("/invocation-options") List<String> names()throws Exception{
  var result=new ArrayList<String>();
  for(String id:engine.db.queryForList("select call_id from api_calls order by call_id",String.class))if(decode(id,stored(id)).method.equals("POST"))result.add(id);
  return result;
 }
 boolean referenced(String id){
  return engine.db.queryForList("select options_data from routes where retired=0 and options_data is not null").stream().map(RouteOptions::of).anyMatch(o->id.equals(o.onSuccess())||id.equals(o.onFailure())||id.equals(o.beforeCall()));
 }
 @GetMapping("/queue-directory") Object queues(){
  return engine.db.queryForList("""
   select s.protocol as PROTOCOL,l.server_id as SERVER_ID,l.location_id as LOCATION_ID,l.address_name as ADDRESS_NAME
   from relay_locations l join relay_servers s on s.server_id=l.server_id
   where s.protocol in ('rabbit','active','ibm') order by l.server_id,l.location_id
   """);
 }
 @PostMapping("/queue-directory/{server}/{location}") Object probe(@PathVariable String server,@PathVariable String location){
  Catalog.valid(server);Catalog.valid(location);
  String type=catalog.profile(server).protocol();
  check(Set.of("rabbit","active","ibm").contains(type));
  var binding=catalog.resolve(type+":"+server+"/"+location);
  try(var scope=binding.open()){
   if(type.equals("rabbit")){
    try(var connection=Brokers.rabbit();var channel=connection.createChannel()){
     var result=channel.queueDeclarePassive(binding.address());
     return Map.of("ok",true,"ready",result.getMessageCount(),"consumers",result.getConsumerCount());
    }
   }
   try(var connection=Brokers.jms(type);var session=connection.createSession()){
    connection.start();
    try(var browser=session.createBrowser(session.createQueue(binding.address()))){
     return Map.of("ok",true,"waiting",browser.getEnumeration().hasMoreElements());
    }
   }
  }catch(Exception ex){return Map.of("ok",false);}
 }
 record Call(String id,String method,String url,String token,boolean editing,boolean clearToken){}
 record View(String id,String method,String url,boolean authenticated,String revision){}
 byte[] stored(String id){
  Catalog.valid(id);
  var rows=engine.db.queryForList("select settings_data from api_calls where call_id=?",id);
  check(rows.size()==1);return (byte[])rows.getFirst().get("SETTINGS_DATA");
 }
 Call decode(String id,byte[] data)throws Exception{
  return catalog.json.readValue(engine.jobs.crypt("api/"+id,data,false),Call.class);
 }
 @GetMapping("/invocations") Object list()throws Exception{
  var result=new ArrayList<View>();
  for(var row:engine.db.queryForList("select call_id,settings_data from api_calls order by call_id")){
   byte[] data=(byte[])row.get("SETTINGS_DATA");
   var call=decode(row.get("CALL_ID").toString(),data);
   result.add(new View(call.id,call.method,call.url,!call.token.isEmpty(),FileOps.hash(data)));
  }
  return result;
 }
 static URI validate(String url){
  check(url!=null&&url.length()<=2048);
  URI uri;
  try{uri=URI.create(url);}catch(IllegalArgumentException ex){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);}
  check("https".equalsIgnoreCase(uri.getScheme())&&uri.getHost()!=null&&uri.getRawUserInfo()==null&&uri.getFragment()==null&&uri.getQuery()==null&&uri.getPort()!=0&&uri.getPort()<=65535);
  return uri;
 }
 @PostMapping("/invocations") synchronized void save(@RequestBody Call request)throws Exception{
  Catalog.valid(request.id);validate(request.url);
  check(Set.of("GET","POST").contains(request.method));
  String token=Objects.toString(request.token,"");
  check(token.length()<=8192&&token.matches("[!-~]*"));
  boolean exists=engine.db.queryForObject("select count(*) from api_calls where call_id=?",Integer.class,request.id)>0;
  Catalog.conflict(exists!=request.editing||request.method.equals("GET")&&referenced(request.id));
  if(exists&&token.isEmpty()&&!request.clearToken){
   Call old=decode(request.id,stored(request.id));
   if(old.url.equals(request.url))token=old.token;
  }
  var normalized=new Call(request.id,request.method,request.url,token,false,false);
  byte[] sealed=engine.jobs.crypt("api/"+request.id,catalog.json.writeValueAsBytes(normalized),true);
  engine.tx.executeWithoutResult(s->{
   engine.db.update(exists?"update api_calls set settings_data=? where call_id=?":"insert into api_calls(settings_data,call_id) values(?,?)",sealed,request.id);
   catalog.audit(exists?"Edit API":"Save API",request.id);
  });
 }
 @PostMapping("/invocations/{id}/delete") synchronized void remove(@PathVariable String id){
  Catalog.conflict(referenced(id));
  engine.tx.executeWithoutResult(s->{check(engine.db.update("delete from api_calls where call_id=?",id)==1);catalog.audit("Remove API",id);});
 }
 record Run(String revision,String body){}
 @PostMapping("/invocations/{id}/run") Object run(@PathVariable String id,@RequestBody Run input)throws Exception{
  var data=stored(id);Catalog.conflict(!FileOps.hash(data).equals(input.revision));
  var call=decode(id,data);
  if(call.method.equals("POST")){
   check(input.body!=null&&input.body.length()<=65536);
   try{check(catalog.json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input.body)!=null&&!input.body.isBlank());}
   catch(java.io.IOException ex){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);}
  }
  catalog.audit("Invoke "+call.method,id);
  long start=System.nanoTime();
  int status=send(call,input.body);
  catalog.audit(status==0?"API connection failed":"HTTP "+status,id);
  return Map.of("status",status,"ms",(System.nanoTime()-start)/1000000);
 }
 int send(Call call,String body)throws Exception{
  var uri=validate(call.url);
  var request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("Accept","application/json");
  if(!call.token.isEmpty())request.header("Authorization","Bearer "+call.token);
  if(call.method.equals("POST")){
   request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
  }
  int status;
  try{
   for(var address:InetAddress.getAllByName(uri.getHost())){
    if(!internal&&(address.isAnyLocalAddress()||address.isLoopbackAddress()||address.isLinkLocalAddress()||address.isSiteLocalAddress()||address.isMulticastAddress()||(address instanceof Inet6Address&&(address.getAddress()[0]&254)==252)))throw new java.io.IOException();
   }
   try(var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()){
    var response=client.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
    try(var ignored=response.body()){status=response.statusCode();}
   }
  }catch(java.io.IOException ex){status=0;}
  return status;
 }
}
