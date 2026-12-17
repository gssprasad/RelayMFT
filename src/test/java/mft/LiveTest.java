package mft;

import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=${RELAY_LIVE_URL}","spring.datasource.username=${RELAY_LIVE_USER}","spring.datasource.password=${RELAY_LIVE_PASSWORD}","spring.sql.init.schema-locations=classpath:${RELAY_LIVE_SCHEMA}","relay.scheduler=false","relay.sftp=true","relay.sftp-port=0","spring.autoconfigure.exclude="})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named="RELAY_LIVE_URL",matches="jdbc:.*")
class LiveTest {
 @Autowired Engine e;
 @Autowired App app;
 @Autowired Gateway gateway;
 @Autowired PartnerSftp sftp;
 @Autowired Operations operations;
 @Autowired Agents agents;
 @Autowired Assistant assistant;
 @Autowired Automation automation;
 @Autowired MockMvc mvc;
 @Autowired ApplicationContext context;
 String k;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("live").resolve("files"));k=UUID.randomUUID().toString().substring(0,8);
  SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("qa",""));
 }
 @AfterEach void clear(){SecurityContextHolder.clearContext();}
 static RouteOptions options(String json)throws Exception{return RouteOptions.JSON.readValue(json.replace('\'','"'),RouteOptions.class);}
 void route(String from,String to,String mode,boolean chunks,String json)throws Exception{
  e.create(new Engine.RouteSpec(from,to,mode,30,"*","REMOVE",false,null,null,null,null,0,false,false,List.of(to),chunks,0,options(json)));
 }
 TransferWorker worker(String src){
  var row=e.db.queryForMap("select * from routes where source=? and retired=0",src);
  e.db.update("update routes set lease_id='t',lease_until=? where id=?",System.currentTimeMillis()+600000,row.get("ID"));return new TransferWorker(e,row,"t");
 }
 Path put(String folder,String name,byte[] data)throws Exception{Path p=e.folder(folder).resolve(name);Files.createDirectories(p.getParent());Files.write(p,data);p.toFile().setLastModified(1000);return p;}
 static byte[] random(int size){byte[] data=new byte[size];new Random(size).nextBytes(data);return data;}
 void cycle(String src)throws Exception{var w=worker(src);w.discover();w.drain();}
 @Test void schemaRunsTwiceAndFilesArrive()throws Exception{
  new ResourceDatabasePopulator(new ClassPathResource(System.getenv("RELAY_LIVE_SCHEMA"))).execute(e.db.getDataSource());
  String a="file:a"+k,b="file:b"+k;route(a,b,"PLAIN",false,"{'subfolders':true}");
  byte[] large=random(FileOps.MAX+77);put(a,"x/y/one.txt",new byte[]{1});put(a,"große Datei 文.bin",large);cycle(a);
  assertArrayEquals(large,Files.readAllBytes(e.folder(b).resolve("große Datei 文.bin")));assertTrue(Files.exists(e.folder(b).resolve("x/y/one.txt")));
  String token=((Map<?,?>)automation.create(new Automation.Request("t"+k,List.of(a),30))).get("token").toString();
  mvc.perform(get("/automation/transfers").header("Authorization","Bearer "+token).param("source",a).param("name","große Datei 文.bin")).andExpect(status().isOk()).andExpect(jsonPath("$[0].state").value("DELIVERED"));
 }
 @Test void screensAndHousekeeping()throws Exception{
  var ids=org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN");
  for(String path:List.of("/api","/api/users","/api/mounts","/api/jobs","/api/jobs/activity","/api/flows","/api/servers","/api/locations","/api/queue-directory","/api/settings","/api/payload-keys","/api/certificates","/api/automation-tokens","/api/partner-sftp","/api/files/audit","/api/files/audit/export","/health/ready"))
   mvc.perform(get(path).with(ids)).andExpect(status().isOk());
  e.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,'Upload','file:x','50%_[a]','')",System.currentTimeMillis(),"who"+k);
  mvc.perform(get("/api/files/audit").with(ids).param("q","50%_[A]")).andExpect(jsonPath("$[0].ACTOR").value("who"+k));
  mvc.perform(get("/api/files/audit").with(ids).param("q","50x")).andExpect(jsonPath("$.length()").value(0));
  String a="file:p"+k;route(a,"file:q"+k,"PLAIN",false,"{}");put(a,"old.txt",new byte[]{1});cycle(a);
  e.db.update("update transfer_jobs set updated_at=1 where item='old.txt'");operations.put("history_days",30);operations.put("audit_days",30);operations.put("purge_claim",0);operations.purge();
  assertEquals(0,e.db.queryForObject("select count(*) from transfer_jobs where item='old.txt'",Integer.class));operations.put("history_days",0);operations.put("audit_days",0);
 }
 @Test void agentsOfBothKinds()throws Exception{
  Path home=Files.createTempDirectory("agent").toRealPath(),out=Files.createDirectories(home.resolve("ausgang ü"));
  var made=(Map<?,?>)agents.create(new Agents.Request("w"+k,List.of(new Agents.Folder("SEND",out.toString(),"file:w"+k,false))));
  Files.writeString(out.resolve("größe 文.txt"),"x").toFile().setLastModified(1000);
  var p=new Properties();p.putAll(Map.of("host","127.0.0.1","port",""+sftp.server.getPort(),"fingerprint",org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(sftp.host().getPublic()),"user","w"+k,"code",made.get("code"),"state","state","allow.1",home.toString()));
  try(var w=Files.newBufferedWriter(home.resolve("agent.properties"))){p.store(w,null);}
  try(var agent=new RelayAgent(home.resolve("agent.properties"))){assertEquals(1,agent.round());}
  assertTrue(Files.exists(e.folder("file:w"+k).resolve("größe 文.txt"))&&agents.list().toString().contains("online=true"));agents.delete("w"+k);
  String a="file:ai"+k;route(a,"file:bi"+k,"PLAIN",false,"{}");put(a,"文.txt",new byte[]{1});put("file:bi"+k,"文.txt",new byte[]{2});cycle(a);
  assistant.save(new Assistant.ServiceForm("s"+k,"LOCAL","http://127.0.0.1:1/v1","m","k",1000,true));assertEquals("k",assistant.service("s"+k).key());
  assistant.save(new Assistant.Agent("a"+k,"Explain failures 文.",List.of("s"+k),List.of(a),true,0,null,true));
  var tools=new AiTools(e,assistant,"a"+k,UUID.randomUUID().toString(),"qa",null,true,java.time.ZoneId.of("America/Chicago"));
  for(var t:tools.list())assertFalse(tools.run(new AiClient.Call("1",t.name(),AiClient.JSON.createObjectNode())).contains("lookup failed"),t.name());
  assertTrue(tools.run(new AiClient.Call("1","find_transfers",AiClient.JSON.createObjectNode().put("text","文").put("hours",1))).contains("文.txt"));
  long id=e.db.queryForObject("select id from routes where source=?",Long.class,a);
  assertTrue(tools.run(new AiClient.Call("1","suggest_change",AiClient.JSON.createObjectNode().put("action","PAUSE_ROUTE").put("target",""+id).put("reason","文 test"))).startsWith("Waiting"));
  var me=new TestingAuthenticationToken("qa","","ROLE_ADMIN");
  var did=(Map<?,?>)assistant.decide(e.db.queryForObject("select max(id) from ai_suggestions where agent_id=?",Long.class,"a"+k),new Assistant.Choice(true),me);assertEquals(true,did.get("ok"));
  String chat=((Map<?,?>)assistant.ask(new Assistant.Ask("a"+k,"s"+k,null,"Warum 文?","America/Chicago"),me)).get("chat").toString();
  for(int i=0;i<200&&(Boolean)((Map<?,?>)assistant.chat(chat,me)).get("working");i++)Thread.sleep(50);
  assertTrue(assistant.chat(chat,me).toString().contains("Warum 文?")&&assistant.chat(chat,me).toString().contains("could not be reached"));assertTrue(assistant.state(me).toString().contains(chat));
 }
 @Test void partnerAndSharedSession()throws Exception{
  String user="p"+k,password="first-long-secret";app.create(new App.Account(user,password,"CLIENT"));gateway.mount(new Gateway.Mount(user,"Box","file:box"+k,"BOTH"));
  var session=new com.jcraft.jsch.JSch().getSession(user,"127.0.0.1",sftp.server.getPort());session.setPassword(password);session.setConfig("StrictHostKeyChecking","no");session.connect(8000);
  var c=(com.jcraft.jsch.ChannelSftp)session.openChannel("sftp");c.connect(8000);
  byte[] data=random(3_000_000);c.put(new java.io.ByteArrayInputStream(data),"/Box/in.bin");var out=new ByteArrayOutputStream();c.get("/Box/in.bin",out);assertArrayEquals(data,out.toByteArray());session.disconnect();
  var store=(org.springframework.session.SessionRepository<org.springframework.session.Session>)(Object)context.getBean(org.springframework.session.SessionRepository.class);
  var s=store.createSession();s.setAttribute("who",List.of(user));store.save(s);assertEquals(List.of(user),store.findById(s.getId()).getAttribute("who"));store.deleteById(s.getId());assertNull(store.findById(s.getId()));
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_LIVE_QUEUE",matches=".+")
 void liveQueue()throws Exception{
  String queue=System.getenv("RELAY_LIVE_QUEUE");
  for(String mode:List.of("plain","split","chunks")){
   String a="file:m"+mode+k,b="file:n"+mode+k;boolean chunks=mode.equals("chunks"),split=mode.equals("split");
   byte[] data=random(chunks?3*1024*1024+5:200_000);put(a,"file.bin",data);
   route(a,queue,split?"PLAIN":"ENCRYPT",chunks,split?"{'split':'SIZE','splitValue':'60000'}":"{}");
   route(queue,b,split?"PLAIN":"DECRYPT",false,split?"{'merge':true}":"{}");
   cycle(a);
   for(int i=0;i<10&&Files.notExists(e.folder(b).resolve("file.bin"));i++){cycle(queue);Thread.sleep(300);}
   assertArrayEquals(data,Files.readAllBytes(e.folder(b).resolve("file.bin")),mode);
   e.db.update("update routes set active=0,retired=1 where source in (?,?)",a,queue);
  }
  if(!queue.startsWith("ibm:"))return;
  route("file:lost"+k,"ibm:DEV.RELAY.MISSING","PLAIN",false,"{}");put("file:lost"+k,"x.txt",new byte[]{1});cycle("file:lost"+k);
  String fault=e.db.queryForObject("select fault from transfer_jobs where item='x.txt' and delivery_to='ibm:DEV.RELAY.MISSING'",String.class);
  assertTrue(fault.contains("2085")||fault.contains("2035")||fault.contains("missing"),fault);
 }
}
