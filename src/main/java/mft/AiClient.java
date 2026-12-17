package mft;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** One conversation with an AI service. Speaks the Claude Messages API and the OpenAI chat format. */
final class AiClient {
 static final ObjectMapper JSON=RouteOptions.JSON;
 static final int MOST=4_000_000;
 record Service(String id,String kind,String url,String model,String key,long daily,boolean enabled){
  boolean claude(){return kind.equals("CLAUDE");}
 }
 record Tool(String name,String description,String schema){}
 record Call(String id,String name,JsonNode input){}
 record Reply(String text,List<Call> calls,long tokens){}
 static final class Refused extends IOException {
  final int status;
  Refused(int status,String text){super(text);this.status=status;}
 }
 final Service service;
 final String system;
 final List<Tool> tools;
 final ArrayNode messages=JSON.createArrayNode();
 AiClient(Service service,String system,List<Tool> tools){
  this.service=service;this.system=system;this.tools=tools;
  if(!service.claude())messages.addObject().put("role","system").put("content",system);
 }
 void add(String role,String text){messages.addObject().put("role",role).put("content",text);}
 void answer(Map<Call,String> results){
  if(service.claude()){
   var blocks=messages.addObject().put("role","user").putArray("content");
   results.forEach((call,text)->blocks.addObject().put("type","tool_result").put("tool_use_id",call.id).put("content",text));
  }else results.forEach((call,text)->messages.addObject().put("role","tool").put("tool_call_id",call.id).put("content",text));
 }
 Reply next()throws IOException,InterruptedException{
  var body=JSON.createObjectNode();body.put("model",service.model);
  try{
   if(service.claude()){
    body.put("max_tokens",8000).put("system",system);
    if(!tools.isEmpty()){var list=body.putArray("tools");for(var t:tools)list.addObject().put("name",t.name).put("description",t.description).set("input_schema",JSON.readTree(t.schema));}
   }else{
    body.put(service.kind.equals("LOCAL")?"max_tokens":"max_completion_tokens",8000);
    if(!tools.isEmpty()){var list=body.putArray("tools");for(var t:tools)list.addObject().put("type","function").putObject("function").put("name",t.name).put("description",t.description).set("parameters",JSON.readTree(t.schema));}
   }
  }catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new IllegalStateException(ex);}
  body.set("messages",messages);
  var answer=send(service,service.claude()?"/v1/messages":"/chat/completions",body.toString());
  var calls=new ArrayList<Call>();var text=new StringBuilder();long tokens;String stop;
  if(service.claude()){
   var content=answer.path("content");if(!content.isArray())throw new Refused(502,"The AI service sent an answer Relay cannot read");
   for(var block:content){
    if(block.path("type").asText().equals("text"))text.append(block.path("text").asText());
    if(block.path("type").asText().equals("tool_use"))calls.add(new Call(block.path("id").asText(),block.path("name").asText(),block.path("input")));
   }
   var used=answer.path("usage");tokens=used.path("input_tokens").asLong()+used.path("output_tokens").asLong()+used.path("cache_read_input_tokens").asLong()+used.path("cache_creation_input_tokens").asLong();
   stop=answer.path("stop_reason").asText();
   if(!content.isEmpty())messages.addObject().put("role","assistant").set("content",content);
  }else{
   var choice=answer.path("choices").path(0);var message=choice.path("message");if(!message.isObject())throw new Refused(502,"The AI service sent an answer Relay cannot read");
   text.append(message.path("content").asText(""));
   for(var call:message.path("tool_calls")){
    JsonNode input;try{input=JSON.readTree(call.path("function").path("arguments").asText("{}"));}catch(IOException bad){input=JSON.createObjectNode();}
    calls.add(new Call(call.path("id").asText(),call.path("function").path("name").asText(),input==null?JSON.createObjectNode():input));
   }
   tokens=answer.path("usage").path("total_tokens").asLong();stop=choice.path("finish_reason").asText();
   messages.add(message);
  }
  if(tokens<=0)tokens=(body.toString().length()+text.length())/4;
  if(stop.equals("refusal")||stop.equals("content_filter")){calls.clear();if(text.isEmpty())text.append("The AI service declined to answer this.");}
  if(stop.equals("max_tokens")||stop.equals("length")){calls.clear();text.append(text.isEmpty()?"The answer was too long for this model. Ask a narrower question.":"\n\nThe answer was cut short because it reached the length limit.");}
  return new Reply(text.toString().strip(),calls,tokens);
 }
 static HttpRequest.Builder request(Service s,String path){
  var request=HttpRequest.newBuilder(URI.create(s.url+path)).timeout(Duration.ofSeconds(120)).header("Accept","application/json");
  if(s.claude())request.header("anthropic-version","2023-06-01").header("x-api-key",s.key);
  else if(s.kind.equals("AZURE"))request.header("api-key",s.key);
  else if(!s.key.isEmpty())request.header("Authorization","Bearer "+s.key);
  return request;
 }
 static JsonNode send(Service s,String path,String body)throws IOException,InterruptedException{
  for(int attempt=1;;attempt++){
   var request=request(s,path);
   if(body!=null)request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
   int status;byte[] data;long wait=2000L*attempt;
   InetAddress[] found;try{found=InetAddress.getAllByName(URI.create(s.url).getHost());}catch(UnknownHostException gone){throw new Refused(0,"The address "+URI.create(s.url).getHost()+" was not found");}
   for(var address:found)if(address.isLinkLocalAddress()||address.isAnyLocalAddress()||address.isMulticastAddress())throw new Refused(0,"This address is not allowed for an AI service");
   try(var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()){
    var response=client.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
    try(var in=response.body()){data=in.readNBytes(MOST+1);}
    status=response.statusCode();
    wait=response.headers().firstValue("retry-after").filter(v->v.matches("[0-9]{1,3}")).map(v->Long.parseLong(v)*1000).orElse(wait);
   }catch(HttpTimeoutException slow){throw new Refused(0,"The AI service did not answer in time");}
   catch(ConnectException gone){throw new Refused(0,"The AI service could not be reached at "+URI.create(s.url).getHost());}
   if(data.length>MOST)throw new Refused(status,"The AI service sent too much data");
   if(Set.of(429,503,529).contains(status)&&attempt<3&&wait<=15_000){Thread.sleep(wait);continue;}
   JsonNode answer;try{answer=JSON.readTree(new String(data,StandardCharsets.UTF_8));}catch(IOException bad){answer=null;}
   if(status==200&&answer!=null)return answer;
   String detail=answer==null?"":answer.path("error").path("message").asText(answer.path("message").asText(""));
   detail=AiTools.clean(detail,240);
   throw new Refused(status,switch(status){
    case 401,403->"The AI service did not accept the key";
    case 429->"The AI service is busy or your account limit is reached";
    case 404->"The AI service does not know the model "+s.model;
    default->"The AI service answered HTTP "+status;
   }+(detail.isEmpty()?"":". "+detail));
  }
 }
 static List<String> models(Service s)throws IOException,InterruptedException{
  var names=new TreeSet<String>();
  for(var row:send(s,s.claude()?"/v1/models?limit=100":"/models",null).path("data")){
   String id=row.path("id").asText();
   if(id.length()<=120&&!id.isEmpty()&&(!s.kind.equals("OPENAI")||id.matches("(gpt|o[0-9]|chatgpt).*")&&!id.matches(".*(audio|realtime|transcribe|tts|image|search|instruct|embedding).*")))names.add(id);
  }
  return List.copyOf(names);
 }
}
