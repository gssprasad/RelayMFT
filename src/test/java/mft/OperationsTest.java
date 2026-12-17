package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:operations;MODE=MSSQLServer","relay.scheduler=false","relay.metrics-token=0123456789abcdef","relay.min-free-mb=1"})
@AutoConfigureMockMvc
class OperationsTest {
 static final String FIRST="first-long-secret",SECOND="second-long-secret";
 @Autowired MockMvc mvc;
 @Autowired Engine e;
 @Autowired App app;
 @Autowired Operations operations;
 String user;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("ops").resolve("files"));
  user="op"+UUID.randomUUID().toString().substring(0,8);app.create(new App.Account(user,FIRST,"OPERATOR"));
 }
 String token(MvcResult r){return ((org.springframework.security.web.csrf.CsrfToken)r.getRequest().getAttribute("_csrf")).getToken();}
 MockHttpSession signIn(String name,String password,boolean ok)throws Exception{
  var page=mvc.perform(get("/login")).andReturn();var session=(MockHttpSession)page.getRequest().getSession();
  var result=mvc.perform(post("/login").session(session).param("_csrf",token(page)).param("username",name).param("password",password)).andExpect(redirectedUrl(ok?"/":"/login?error")).andReturn();
  return (MockHttpSession)result.getRequest().getSession();
 }
 ResultActions send(MockHttpSession session,String path,String json)throws Exception{
  var state=mvc.perform(get("/api").session(session)).andReturn();
  return mvc.perform(post(path).session(session).header("X-CSRF-TOKEN",token(state)).contentType("application/json").content(json.replace('\'','"')));
 }
 @Test void lockoutAndReset()throws Exception{
  for(int i=0;i<5;i++)signIn(user,"wrong-password-"+i,false);
  signIn(user,FIRST,false);
  assertEquals(1,e.db.queryForObject("select count(*) from file_audit where actor=? and operation='Account locked'",Integer.class,user));
  var admin=signIn("admin",System.getenv("MFT_ADMIN_PASSWORD"),true);
  send(admin,"/api/users/"+user+"/password","{'password':'"+user+"-contains-name'}").andExpect(status().isBadRequest());
  send(admin,"/api/users/"+user+"/password","{'password':'"+SECOND+"'}").andExpect(status().isOk());
  signIn(user,FIRST,false);signIn(user,SECOND,true);
  assertEquals(0,e.db.queryForObject("select count(*) from login_failures where username=?",Integer.class,user));
 }
 @Test void passwordChangeAndDisableEndSessions()throws Exception{
  var one=signIn(user,FIRST,true);var two=signIn(user,FIRST,true);
  mvc.perform(get("/api").session(two)).andExpect(status().isOk());
  send(one,"/api/password","{'current':'nope-nope-nope','password':'"+SECOND+"'}").andExpect(status().isForbidden());
  send(one,"/api/password","{'current':'"+FIRST+"','password':'"+SECOND+"'}").andExpect(status().isOk());
  mvc.perform(get("/api").session(one)).andExpect(status().isOk());
  mvc.perform(get("/api").session(two)).andExpect(redirectedUrl("/login?error=ended"));
  send(one,"/api/users/admin/password","{'password':'"+FIRST+"'}").andExpect(status().isForbidden());
  send(one,"/api/settings","{'history_days':30,'audit_days':0,'archive_days':0}").andExpect(status().isForbidden());
  e.db.update("update users set enabled=0 where username=?",user);((Accounts)app.managers.getObject()).stamps.clear();
  mvc.perform(get("/api").session(one)).andExpect(redirectedUrl("/login?error=ended"));
 }
 @Test void auditSearchAndExport()throws Exception{
  for(int i=0;i<205;i++)e.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,'Upload','file:x',?,'')",1000L+i,user,"100%_"+i);
  e.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(5000,?,'Upload','file:x','=cmd()\"x','')",user);
  var admin=signIn("admin",System.getenv("MFT_ADMIN_PASSWORD"),true);
  mvc.perform(get("/api/files/audit").session(admin).param("q",user).param("to","2000")).andExpect(jsonPath("$.length()").value(200)).andExpect(jsonPath("$[0].ITEM").value("100%_204"));
  mvc.perform(get("/api/files/audit").session(admin).param("q","100%_20").param("to","2000")).andExpect(jsonPath("$.length()").value(6));
  mvc.perform(get("/api/files/audit").session(admin).param("q","100x").param("to","2000")).andExpect(jsonPath("$.length()").value(0));
  String csv=mvc.perform(get("/api/files/audit/export").session(admin).param("q",user).param("to","6000")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
  assertEquals(207,csv.split("\r\n").length);assertTrue(csv.contains("\"'=cmd()\"\"x\""));
  mvc.perform(get("/api/files/audit/export").session(signIn(user,FIRST,true))).andExpect(status().isForbidden());
 }
 @Test void healthAndMetrics()throws Exception{
  mvc.perform(get("/health/live")).andExpect(status().isOk());
  mvc.perform(get("/health/ready")).andExpect(status().isOk()).andExpect(jsonPath("$.database").value(true));
  var good=e.root;e.root=Path.of("/proc/none");
  mvc.perform(get("/health/ready")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.storage").value(false));e.root=good;
  mvc.perform(get("/metrics")).andExpect(status().isUnauthorized());
  String text=mvc.perform(get("/metrics").header("Authorization","Bearer 0123456789abcdef")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
  assertTrue(text.contains("relay_jobs{state=\"dead\"}")&&text.contains("relay_workers_max"));
  for(String line:text.split("\n"))assertTrue(line.startsWith("# ")||line.matches("[a-z_]+(\\{[^}]+})? [-0-9.E]+"),line);
  mvc.perform(get("/login")).andExpect(header().string("Content-Security-Policy",org.hamcrest.Matchers.containsString("default-src 'self'")));
 }
 @Test void retentionRemovesOnlyOldFinishedWork()throws Exception{
  String k=UUID.randomUUID().toString().substring(0,6);
  for(String[] r:new String[][]{{"old","REMOVE"},{"leave","LEAVE"},{"open","REMOVE"}}){
   e.create(new Engine.RouteSpec("file:"+r[0]+k,"file:out"+r[0]+k,"PLAIN",30,"*",r[1]));
   if(r[0].equals("open"))Files.writeString(e.folder("file:outopen"+k).resolve("f.txt"),"blocks");
   Files.writeString(e.folder("file:"+r[0]+k).resolve("f.txt"),"x").toFile().setLastModified(1000);
  }
  e.tick();
  Path old=Files.createDirectories(e.root.getParent().resolve("archive/1").resolve(UUID.randomUUID().toString())),fresh=Files.createDirectories(e.root.getParent().resolve("archive/1").resolve(UUID.randomUUID().toString()));
  for(Path p:List.of(old,fresh))Files.writeString(p.resolve("a"),"a");old.toFile().setLastModified(1000);
  operations.purge();assertEquals(3,e.db.queryForObject("select count(*) from transfer_jobs j join routes r on r.id=j.route_id where r.source like ?",Integer.class,"%"+k));
  e.db.update("update transfer_jobs set updated_at=1000");e.db.update("update events set stamp=1000");
  operations.put("history_days",30);operations.put("archive_days",5);operations.purge();
  assertEquals(List.of("file:leave"+k,"file:open"+k),e.db.queryForList("select r.source from transfer_jobs j join routes r on r.id=j.route_id where r.source like ? order by r.source",String.class,"%"+k));
  assertEquals(0,e.db.queryForObject("select count(*) from events where stamp<=1000",Integer.class));
  assertFalse(Files.exists(old));assertTrue(Files.exists(fresh.resolve("a")));
  assertThrows(Exception.class,()->operations.save(Map.of("history_days",3,"audit_days",0,"archive_days",0)));
 }
 @Test void connectionIsReusedWithinOneBatch()throws Exception{
  String src="file:reuse"+user;
  if(!e.catalog.exists("default-rabbit"))e.catalog.insert("default-rabbit","rabbit",Map.of("HOST","localhost","PORT","5672","USER","u","PASSWORD","p","TLS","false"));
  e.create(new Engine.RouteSpec(src,"rabbit:reuse","PLAIN",30));
  for(int i=0;i<10;i++)Files.writeString(e.folder(src).resolve("f"+i),"x").toFile().setLastModified(1000);
  var connection=org.mockito.Mockito.mock(com.rabbitmq.client.Connection.class);var channel=org.mockito.Mockito.mock(com.rabbitmq.client.Channel.class);
  org.mockito.Mockito.when(connection.createChannel()).thenReturn(channel);org.mockito.Mockito.when(channel.isOpen()).thenReturn(true);
  try(var brokers=org.mockito.Mockito.mockStatic(Brokers.class,org.mockito.Mockito.CALLS_REAL_METHODS)){
   brokers.when(Brokers::rabbit).thenReturn(connection);e.tick();
  }
  org.mockito.Mockito.verify(connection,org.mockito.Mockito.times(1)).createChannel();org.mockito.Mockito.verify(connection).close();
  assertEquals(10,e.db.queryForObject("select count(*) from transfer_jobs j join routes r on r.id=j.route_id where r.source=? and j.state='DONE'",Integer.class,src));
 }
}
