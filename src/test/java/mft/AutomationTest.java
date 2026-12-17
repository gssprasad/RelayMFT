package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:automation;MODE=MSSQLServer","relay.scheduler=false"})
@AutoConfigureMockMvc
class AutomationTest {
 @Autowired MockMvc mvc;
 @Autowired Engine e;
 @Autowired Automation automation;
 String k;
 @BeforeEach void init()throws Exception{e.root=Files.createDirectories(Files.createTempDirectory("auto").resolve("files"));k=UUID.randomUUID().toString().substring(0,8);}
 Engine.RouteSpec spec(String disposition,boolean version,String json)throws Exception{
  return new Engine.RouteSpec("file:a"+k,"file:b"+k,"PLAIN",3600,"*.txt",disposition,false,null,null,null,null,0,false,version,List.of("file:b"+k),false,0,RouteOptions.JSON.readValue(json.replace('\'','"'),RouteOptions.class));
 }
 Path put(String name,byte[] data)throws Exception{
  Path p=e.folder("file:a"+k).resolve(name);Files.createDirectories(p.getParent());Files.write(p,data);p.toFile().setLastModified(1000);return p;
 }
 TransferWorker worker(){
  var row=e.db.queryForMap("select * from routes where source=? and retired=0","file:a"+k);
  e.db.update("update routes set lease_id='t',lease_until=? where id=?",System.currentTimeMillis()+600000,row.get("ID"));return new TransferWorker(e,row,"t");
 }
 String token(List<String> sources,int days){return ((Map<?,?>)automation.create(new Automation.Request("t"+UUID.randomUUID().toString().substring(0,8),sources,days))).get("token").toString();}
 org.springframework.test.web.servlet.ResultActions start(String token)throws Exception{
  return mvc.perform(post("/automation/run").header("Authorization","Bearer "+token).contentType("application/json").content("{\"source\":\"file:a"+k+"\"}"));
 }
 @Test void subfoldersKeepStructure()throws Exception{
  e.create(spec("ARCHIVE",false,"{'subfolders':true}"));
  byte[] big=new byte[FileOps.MAX+9];new Random(1).nextBytes(big);
  put("top.txt",new byte[]{1});put("x/y/deep.txt",new byte[]{2});put("x/skip.csv",new byte[]{3});put("x/big.txt",big);put(".hidden/no.txt",new byte[]{4});
  Path outside=Files.createTempDirectory("outside");Files.write(outside.resolve("leak.txt"),new byte[]{5});outside.resolve("leak.txt").toFile().setLastModified(1000);
  Files.createSymbolicLink(e.folder("file:a"+k).resolve("link"),outside);
  var w=worker();w.discover();w.drain();w.discover();w.drain();
  Path out=e.folder("file:b"+k);
  assertArrayEquals(new byte[]{2},Files.readAllBytes(out.resolve("x/y/deep.txt")));assertArrayEquals(big,Files.readAllBytes(out.resolve("x/big.txt")));
  try(var all=Files.walk(out)){assertEquals(Set.of("top.txt","x/y/deep.txt","x/big.txt"),Set.copyOf(all.filter(Files::isRegularFile).map(p->out.relativize(p).toString()).toList()));}
  assertTrue(Files.exists(outside.resolve("leak.txt"))&&Files.exists(e.folder("file:a"+k).resolve("x/skip.csv"))&&Files.notExists(e.folder("file:a"+k).resolve("x/y/deep.txt")));
  try(var kept=Files.walk(e.root.getParent().resolve("archive"))){assertEquals(3,kept.filter(Files::isRegularFile).count());}
 }
 @Test void subfolderLimits()throws Exception{
  e.create(spec("REMOVE",false,"{'subfolders':true}"));put("x/a.txt",new byte[]{1});
  Path outside=Files.createTempDirectory("outside");Files.createSymbolicLink(e.folder("file:b"+k).resolve("x"),outside);
  var w=worker();w.discover();w.drain();
  try(var none=Files.list(outside)){assertEquals(0,none.count());}
  assertTrue(Files.exists(e.folder("file:a"+k).resolve("x/a.txt")));
  assertEquals("DEAD",e.db.queryForObject("select state from transfer_jobs where route_id=?",String.class,w.rid));
  for(String bad:List.of("../a","a/../b","/a","a//b","a/","a/.b"))assertFalse(FileOps.validPath(bad),bad);
  assertEquals("a.b/c-00000000-0000-0000-0000-000000000000.txt",TransferWorker.version(Map.of("VERSION_FILES",true),"a.b/c.txt","00000000-0000-0000-0000-000000000000"));
  var options=RouteOptions.JSON.readValue("{\"subfolders\":true}",RouteOptions.class);
  assertThrows(Exception.class,()->options.validate("file:a",List.of("rabbit:q"),"PLAIN",false,e));
  assertThrows(Exception.class,()->options.validate("ftps:a",List.of("file:b"),"PLAIN",false,e));
 }
 @Test void withoutTheOptionSubfoldersAreIgnored()throws Exception{
  e.create(spec("REMOVE",false,"{}"));put("x/a.txt",new byte[]{1});put("b.txt",new byte[]{1});
  var w=worker();w.discover();assertEquals(List.of("b.txt"),e.db.queryForList("select item from transfer_jobs where route_id=?",String.class,w.rid));
 }
 @Test void tokenStartsRouteAndReportsResult()throws Exception{
  e.create(spec("REMOVE",false,"{}"));String source="file:a"+k,good=token(List.of(source),30);
  e.db.update("update routes set due=? where source=?",Long.MAX_VALUE,source);
  mvc.perform(post("/automation/run").contentType("application/json").content("{\"source\":\""+source+"\"}")).andExpect(status().isUnauthorized());
  start("relay_wrong").andExpect(status().isUnauthorized());
  start(token(List.of("file:other"),30)).andExpect(status().isForbidden());
  String old=token(null,1);e.db.update("update automation_tokens set expires_ms=1 where digest=?",Automation.digest(old));start(old).andExpect(status().isUnauthorized());
  put("go.txt",new byte[]{7});
  start(good).andExpect(status().isAccepted()).andExpect(jsonPath("$.requested").isNumber());
  e.tick();
  mvc.perform(get("/automation/transfers").header("Authorization","Bearer "+good).param("source",source)).andExpect(status().isOk()).andExpect(jsonPath("$[0].state").value("DELIVERED")).andExpect(jsonPath("$[0].name").value("go.txt"));
  mvc.perform(get("/automation/transfers").header("Authorization","Bearer "+good).param("source","file:other")).andExpect(status().isForbidden());
  mvc.perform(get("/api").header("Authorization","Bearer "+good)).andExpect(status().is3xxRedirection());
  assertEquals(1,e.db.queryForObject("select count(*) from file_audit where operation='Start route' and endpoint=? and actor like 'token:%'",Integer.class,source));
  assertEquals(0,e.db.queryForObject("select count(*) from automation_tokens where digest=?",Integer.class,good));
  e.db.update("update routes set active=0 where source=?",source);start(good).andExpect(status().isConflict());
 }
}
