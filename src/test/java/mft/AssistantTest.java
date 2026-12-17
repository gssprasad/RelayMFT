package mft;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.*;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:assistant;MODE=MSSQLServer","relay.scheduler=false"})
class AssistantTest {
 static HttpServer fake;
 static final List<JsonNode> asked=new CopyOnWriteArrayList<>();
 static final List<Headers> headers=new CopyOnWriteArrayList<>();
 static volatile Function<JsonNode,Object> brain;
 static volatile int status=200;
 @DynamicPropertySource static void start(DynamicPropertyRegistry r)throws Exception{
  fake=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  fake.createContext("/",x->{
   headers.add(x.getRequestHeaders());Object reply;
   if(x.getRequestMethod().equals("GET"))reply=Map.of("data",List.of(Map.of("id","model-a"),Map.of("id","model-b")));
   else{var body=AiClient.JSON.readTree(x.getRequestBody());asked.add(body);reply=status==200?brain.apply(body):Map.of("error",Map.of("message","bad key sk-test-0123456789abcdefghijkl"));}
   byte[] out=AiClient.JSON.writeValueAsBytes(reply);x.sendResponseHeaders(x.getRequestMethod().equals("GET")?200:status,out.length);x.getResponseBody().write(out);x.close();
  });
  fake.start();r.add("relay.ai-claude-url",()->"http://127.0.0.1:"+fake.getAddress().getPort());
 }
 @AfterAll static void stop(){fake.stop(0);}
 @Autowired Engine e;
 @Autowired Assistant desk;
 final Authentication staff=new TestingAuthenticationToken("sam","","ROLE_OPERATOR"),other=new TestingAuthenticationToken("kim","","ROLE_OPERATOR");
 @BeforeEach void init()throws Exception{
  SecurityContextHolder.getContext().setAuthentication(staff);asked.clear();headers.clear();status=200;
  for(String table:List.of("file_audit","ai_messages","ai_suggestions","ai_agents","ai_services","notices","job_history","transfer_jobs","events","routes"))e.db.update("delete from "+table);
  e.root=Files.createDirectories(Files.createTempDirectory("ai").resolve("files"));
  desk.save(new Assistant.ServiceForm("claude","CLAUDE",null,"claude-opus-5-5","sk-test-0123456789abcdefghijkl",50_000,true));
  desk.save(new Assistant.ServiceForm("laptop","LOCAL","http://127.0.0.1:"+fake.getAddress().getPort()+"/v1/","llama","",50_000,true));
 }
 void agent(List<String> services,List<String> sources,boolean suggests,int minutes){desk.save(new Assistant.Agent("helper","Explain why transfers failed.",services,sources,suggests,minutes,null,true));}
 long route(String source)throws Exception{
  e.create(new Engine.RouteSpec(source,"file:out"+source.substring(5),"PLAIN",60,"*","REMOVE",false,null,null,null,null,0,false,false));
  return e.db.queryForObject("select id from routes where source=?",Long.class,source);
 }
 String job(long route,String file,String state,String fault){
  String id=UUID.randomUUID().toString();
  e.db.update("insert into transfer_jobs(job_id,route_id,trace_id,item,dedup_key,digest,input_bytes,state,phase,attempts,next_try,created_at,updated_at,fault,kind,delivery_to) values(?,?,?,?,?,'x',10,?,'SEND',5,0,?,?,?,'STREAM','file:out')",id,route,UUID.randomUUID().toString(),file,id.replace("-",""),state,System.currentTimeMillis(),System.currentTimeMillis(),fault);return id;
 }
 @SuppressWarnings("unchecked") List<Map<String,Object>> run(String service,String chat,String text)throws Exception{
  String id=((Map<String,String>)desk.ask(new Assistant.Ask("helper",service,chat,text,"America/Chicago"),staff)).get("chat");
  for(int i=0;i<200;i++){var c=(Map<String,Object>)desk.chat(id,staff);if(!(Boolean)c.get("working"))return (List<Map<String,Object>>)c.get("messages");Thread.sleep(25);}
  throw new AssertionError("no answer");
 }
 static Object claudeTool(String name,Object input){return Map.of("stop_reason","tool_use","usage",Map.of("input_tokens",100,"output_tokens",20),"content",List.of(Map.of("type","thinking","thinking","","signature","s1"),Map.of("type","tool_use","id","t1","name",name,"input",input)));}
 static Object claudeText(String text){return Map.of("stop_reason","end_turn","usage",Map.of("input_tokens",50,"output_tokens",5),"content",List.of(Map.of("type","text","text",text)));}
 static boolean answered(JsonNode body){return body.path("messages").path(body.path("messages").size()-1).toString().contains("tool_");}
 static String body(Map<String,Object> m){return m.get("BODY").toString();}
 @Test void claudeLooksUpFailuresAndAnswers()throws Exception{
  long r=route("file:orders");job(r,"a.csv","DEAD","530 Login incorrect password=hunter2 sftp://joe:pw@host/x");
  agent(List.of("claude","laptop"),null,false,0);
  brain=b->answered(b)?claudeText("The login was refused."):claudeTool("find_transfers",Map.of("state","FAILED"));
  var said=run("claude",null,"Why did a.csv fail?");
  assertEquals(List.of("user","step","assistant"),said.stream().map(m->m.get("KIND")).toList());assertEquals("The login was refused.",body(said.get(2)));
  String result=asked.get(1).path("messages").path(2).toString();assertTrue(result.contains("a.csv")&&result.contains("530 Login incorrect"),result);assertFalse(result.contains("hunter2")||result.contains("joe:pw"),result);
  assertEquals("s1",asked.get(1).path("messages").path(1).path("content").path(0).path("signature").asText());
  assertEquals("sk-test-0123456789abcdefghijkl",headers.getFirst().getFirst("x-api-key"));assertEquals("claude-opus-5-5",asked.get(0).path("model").asText());
  assertFalse(asked.get(0).toString().contains("suggest_change"));assertEquals(175,desk.used("claude"));
  String chat=e.db.queryForObject("select top 1 chat_id from ai_messages",String.class);
  assertThrows(ResponseStatusException.class,()->desk.chat(chat,other));
  run("claude",chat,"And now?");assertEquals(3,asked.get(2).path("messages").size());
  assertEquals(2,e.db.queryForObject("select count(*) from file_audit where operation='Ask AI agent'",Integer.class));
  assertFalse(desk.setup().toString().contains("sk-test"));assertFalse(desk.state(staff).toString().contains("sk-test"));
 }
 @Test void openFormatAndAllowedServices()throws Exception{
  route("file:orders");agent(List.of("laptop"),null,false,0);
  brain=b->answered(b)?Map.of("choices",List.of(Map.of("finish_reason","stop","message",Map.of("role","assistant","content","One route."))),"usage",Map.of("total_tokens",30)):
   Map.of("choices",List.of(Map.of("finish_reason","tool_calls","message",Map.of("role","assistant","tool_calls",List.of(Map.of("id","c1","type","function","function",Map.of("name","list_routes","arguments","{}")))))),"usage",Map.of("total_tokens",70));
  var said=run("laptop",null,"How many routes?");assertEquals("One route.",body(said.getLast()));
  assertEquals("tool",asked.get(1).path("messages").path(3).path("role").asText());assertTrue(asked.get(1).path("messages").path(3).path("content").asText().contains("file:orders"));
  assertThrows(ResponseStatusException.class,()->desk.ask(new Assistant.Ask("helper","claude",null,"hi",null),staff));
  desk.save(new Assistant.ServiceForm("laptop","LOCAL","http://127.0.0.1:"+fake.getAddress().getPort()+"/v1","llama","",50_000,false));
  assertThrows(ResponseStatusException.class,()->desk.ask(new Assistant.Ask("helper","laptop",null,"hi",null),staff));
  assertThrows(ResponseStatusException.class,()->desk.drop("laptop"));
 }
 @Test void agentsOnlySeeTheirRoutes()throws Exception{
  long a=route("file:orders"),b=route("file:payroll");job(a,"o.csv","DEAD","x");String hidden=job(b,"salaries.csv","DEAD","x");
  e.db.update("insert into events(stamp,route,item,status,bytes) values(?,?,'salaries.csv','DELIVERED',5)",System.currentTimeMillis(),b);
  var tools=new AiTools(e,desk,"helper","c","sam",new TreeSet<>(Set.of("file:orders")),true,java.time.ZoneId.of("UTC"));
  var none=AiClient.JSON.createObjectNode();
  for(var t:tools.list())assertFalse(Set.of("list_agents","list_locations").contains(t.name()));
  for(String name:List.of("overview","list_routes","find_transfers","connection_problems","volume","list_agents","list_locations")){String out=tools.run(new AiClient.Call("1",name,none));assertFalse(out.contains("payroll")||out.contains("salaries"),name+out);assertFalse(out.contains("lookup failed"),name);}
  assertEquals("No such transfer",tools.run(new AiClient.Call("1","transfer_details",AiClient.JSON.createObjectNode().put("transfer_id",hidden))));
  for(var in:List.of(AiClient.JSON.createObjectNode().put("action","RETRY_TRANSFER").put("target",hidden),AiClient.JSON.createObjectNode().put("action","PAUSE_ROUTE").put("target",""+b),AiClient.JSON.createObjectNode().put("action","CREATE_ROUTE")))
   assertTrue(tools.run(new AiClient.Call("1","suggest_change",in.put("reason","please"))).startsWith("Not accepted"));
  var all=new AiTools(e,desk,"helper","c","sam",null,true,java.time.ZoneId.of("America/Chicago"));
  for(var t:all.list())if(!t.name().equals("suggest_change"))assertFalse(all.run(new AiClient.Call("1",t.name(),none)).contains("lookup failed"),t.name());
  assertTrue(all.run(new AiClient.Call("1","volume",none)).contains("#"+b+" file:payroll"));
 }
 @Test void changesWaitForAPerson()throws Exception{
  long r=route("file:orders");String failed=job(r,"a.csv","DEAD","down");agent(List.of("claude"),null,true,0);
  brain=b->answered(b)?claudeText("It is waiting for approval."):claudeTool("suggest_change",Map.of("action","RETRY_TRANSFER","target",failed,"reason","The server is back."));
  run("claude",null,"Retry it");assertEquals("DEAD",e.db.queryForObject("select state from transfer_jobs where job_id=?",String.class,failed));
  long id=e.db.queryForObject("select id from ai_suggestions where state='PENDING'",Long.class);
  run("claude",null,"Retry it");assertEquals(1,e.db.queryForObject("select count(*) from ai_suggestions",Integer.class));
  assertEquals(true,((Map<?,?>)desk.decide(id,new Assistant.Choice(true),staff)).get("ok"));assertEquals("READY",e.db.queryForObject("select state from transfer_jobs where job_id=?",String.class,failed));
  assertEquals("sam",e.db.queryForObject("select actor from job_history where job_id=? and action_name='RETRY'",String.class,failed));
  assertThrows(ResponseStatusException.class,()->desk.decide(id,new Assistant.Choice(true),staff));
  var tools=new AiTools(e,desk,"helper","c","sam",null,true,java.time.ZoneId.of("UTC"));
  assertTrue(tools.run(new AiClient.Call("1","suggest_change",AiClient.JSON.readTree("{\"action\":\"PAUSE_ROUTE\",\"target\":\"#"+r+"\",\"reason\":\"broken target\"}"))).startsWith("Waiting"));
  e.toggle(r);long stale=e.db.queryForObject("select id from ai_suggestions where state='PENDING'",Long.class);
  var late=(Map<?,?>)desk.decide(stale,new Assistant.Choice(true),staff);assertEquals(false,late.get("ok"));assertTrue(late.get("outcome").toString().contains("changed"));
  assertEquals(false,e.db.queryForObject("select active from routes where id=?",Boolean.class,r));
  assertTrue(tools.run(new AiClient.Call("1","suggest_change",AiClient.JSON.readTree("{\"action\":\"CREATE_ROUTE\",\"reason\":\"asked for\",\"route\":{\"source\":\"file:invoices\",\"destinations\":[\"file:billing\",\"queue:bill\"],\"file_mask\":\"*.xml\",\"check_every_seconds\":300}}"))).startsWith("Waiting"));
  assertEquals(0,e.db.queryForObject("select count(*) from routes where source='file:invoices'",Integer.class));
  desk.decide(e.db.queryForObject("select id from ai_suggestions where state='PENDING'",Long.class),new Assistant.Choice(true),staff);
  var made=e.db.queryForMap("select * from routes where source='file:invoices'");assertEquals(false,made.get("ACTIVE"));assertEquals("*.xml",made.get("MASK"));assertEquals(300,made.get("SECONDS"));assertEquals("file:billing,queue:bill",made.get("TARGETS"));
  assertTrue(tools.run(new AiClient.Call("1","suggest_change",AiClient.JSON.readTree("{\"action\":\"CREATE_ROUTE\",\"reason\":\"asked for\",\"route\":{\"source\":\"file:../etc\",\"destinations\":[\"file:x\"]}}"))).startsWith("Not accepted"));
 }
 @Test void limitsAndErrorsAreClear()throws Exception{
  agent(List.of("claude"),null,false,0);status=401;
  String said=body(run("claude",null,"hello").getLast());assertTrue(said.contains("did not accept the key"),said);assertFalse(said.contains("0123456789abc"),said);
  status=200;desk.save(new Assistant.ServiceForm("claude","CLAUDE",null,"claude-opus-5-5","",1000,true));assertEquals("sk-test-0123456789abcdefghijkl",desk.service("claude").key());
  e.db.update("insert into ai_messages(chat_id,agent_id,service_id,actor,stamp,kind,body,tokens) values('x','helper','claude','kim',?,'assistant','x',1000)",System.currentTimeMillis());
  int before=asked.size();assertTrue(body(run("claude",null,"hello").getLast()).contains("daily limit"));assertEquals(before,asked.size());
  assertThrows(ResponseStatusException.class,()->desk.save(new Assistant.ServiceForm("az","AZURE","https://evil.example.com/openai/v1","m","k",50_000,true)));
  assertThrows(ResponseStatusException.class,()->desk.save(new Assistant.ServiceForm("az","AZURE","https://acme.openai.azure.com","m","",50_000,true)));
  assertThrows(ResponseStatusException.class,()->desk.save(new Assistant.ServiceForm("laptop","LOCAL","file:///etc","m","",50_000,true)));
  desk.save(new Assistant.ServiceForm("az","AZURE","https://acme.openai.azure.com","gpt","k",50_000,true));assertEquals("https://acme.openai.azure.com/openai/v1",desk.service("az").url());
  assertTrue(((Map<?,?>)desk.models(new Assistant.ServiceForm("claude","CLAUDE",null,null,"",0,true))).get("models").toString().contains("model-b"));
  assertTrue(((Map<?,?>)desk.models(new Assistant.ServiceForm("meta","LOCAL","http://169.254.169.254/v1",null,"",0,true))).get("problem").toString().contains("not allowed"));
  brain=b->claudeTool("overview",Map.of());desk.save(new Assistant.ServiceForm("claude","CLAUDE",null,"claude-opus-5-5","",50_000,true));
  assertTrue(body(run("claude",null,"loop").getLast()).contains("too many lookups"));
 }
 @Test void scheduledChecksRaiseAnAlert()throws Exception{
  e.db.update("delete from api_calls");e.db.update("insert into api_calls(call_id,settings_data) values('teams',?)",new Object[]{new byte[1]});
  desk.save(new Assistant.Agent("helper","Watch for missing files.",List.of("claude"),null,false,15,"teams",true));
  brain=b->claudeText("ATTENTION\nNo orders arrived.");e.db.update("update ai_agents set next_check=1");desk.checks();
  for(int i=0;i<200&&e.db.queryForObject("select count(*) from notices",Integer.class)==0;i++)Thread.sleep(25);
  assertTrue(e.db.queryForObject("select body from notices",String.class).contains("No orders arrived"));assertTrue(desk.state(other).toString().contains("attention=true"));
  desk.checks();Thread.sleep(200);assertEquals(1,asked.size());
 }
}
