package mft;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:agents;MODE=MSSQLServer","relay.scheduler=false","relay.sftp=true","relay.sftp-port=0"})
class AgentsTest {
 @Autowired Engine e;
 @Autowired Agents agents;
 @Autowired PartnerSftp sftp;
 @Autowired org.springframework.security.provisioning.JdbcUserDetailsManager users;
 Path home,out,in;
 String name;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("hub").resolve("files"));home=Files.createTempDirectory("machine").toRealPath();
  out=Files.createDirectories(home.resolve("data/out"));in=Files.createDirectories(home.resolve("data/in"));name="a"+UUID.randomUUID().toString().substring(0,8);
 }
 List<Agents.Folder> both(){return List.of(new Agents.Folder("SEND",out.toString(),"file:Orders"+name,true),new Agents.Folder("RECEIVE",in.toString(),"file:Reports"+name,false));}
 @SuppressWarnings("unchecked") String create(List<Agents.Folder> folders){return (String)((Map<String,Object>)agents.create(new Agents.Request(name,folders))).get("code");}
 Path settings(String code,Path allow)throws Exception{
  Path file=home.resolve("agent.properties");
  Files.writeString(file,"host=127.0.0.1\nport="+sftp.server.getPort()+"\nfingerprint="+org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(sftp.host().getPublic())+"\nuser="+name+"\ncode="+code+"\nstate=state\nallow.1="+allow+"\nsettle=0\n");return file;
 }
 @SuppressWarnings("unchecked") Map<String,Object> seen(){return ((List<Map<String,Object>>)agents.list()).stream().filter(x->x.get("name").equals(name)).findFirst().orElseThrow();}
 void put(Path p,String text)throws Exception{Files.writeString(p,text).toFile().setLastModified(System.currentTimeMillis()-5000);}
 @Test void installsOnceAndFollowsTheConsole()throws Exception{
  String code=create(both());assertEquals(false,seen().get("online"));
  put(out.resolve("o1.txt"),"order");Files.writeString(e.folder("file:Reports"+name).resolve("r1.txt"),"report");
  Path file=settings(code,home.resolve("data"));
  try(var agent=new RelayAgent(file)){
   agent.every=0;assertEquals(2,agent.round());
   assertEquals("order",Files.readString(e.folder("file:Orders"+name).resolve("o1.txt")));assertEquals("report",Files.readString(in.resolve("r1.txt")));
   assertTrue(Files.exists(out.resolve("sent/o1.txt"))&&Files.notExists(e.folder("file:Reports"+name).resolve("r1.txt")));
   var row=seen();assertEquals(true,row.get("online"));assertNull(row.get("codeUntil"));assertEquals("1",((Map<?,?>)row.get("report")).get("sent"));assertNotNull(((Map<?,?>)row.get("report")).get("machine"));
   put(out.resolve("o1.txt"),"again");assertEquals(0,agent.round());assertTrue(((Map<?,?>)seen().get("report")).toString().contains("Relay did not accept o1.txt"),seen().toString());
   agents.pause(name);put(out.resolve("o2.txt"),"held");assertEquals(0,agent.round());assertEquals(true,seen().get("paused"));
   agents.pause(name);assertEquals(1,agent.round());
   agents.change(name,new Agents.Request(null,List.of(new Agents.Folder("RECEIVE",in.toString(),"file:Reports"+name,false))));
   put(out.resolve("o3.txt"),"no longer sent");assertEquals(0,agent.round());assertTrue(Files.exists(out.resolve("o3.txt")));
  }
  var mode=Files.getPosixFilePermissions(home.resolve("state/agent_key"));assertEquals(2,mode.size(),mode.toString());
  try(var again=new RelayAgent(file)){assertEquals(0,again.round());}
  assertFalse(agents.joins(name,code));
  Path other=Files.createTempDirectory("other");Files.copy(file,other.resolve("agent.properties"));
  try(var copy=new RelayAgent(other.resolve("agent.properties"))){assertTrue(assertThrows(JSchException.class,copy::round).getMessage().contains("install code"));}
  agents.delete(name);assertFalse(users.userExists(name));
  try(var gone=new RelayAgent(file)){assertThrows(JSchException.class,gone::round);}
 }
 @Test void ownerDecidesWhichFoldersAreAllowed()throws Exception{
  Path secret=Files.createDirectories(home.resolve("private"));put(secret.resolve("payroll.txt"),"secret");Files.createSymbolicLink(home.resolve("data/link"),secret);
  String code=create(List.of(new Agents.Folder("SEND",secret.toString(),"file:A"+name,false),new Agents.Folder("SEND",home.resolve("data/link").toString(),"file:B"+name,false),new Agents.Folder("SEND",home.resolve("data/none").toString(),"file:C"+name,false),new Agents.Folder("SEND",out.toString(),"file:D"+name,false)));
  put(out.resolve("ok.txt"),"fine");
  try(var agent=new RelayAgent(settings(code,home.resolve("data")))){
   assertEquals(1,agent.round());assertTrue(Files.exists(secret.resolve("payroll.txt")));
   String report=seen().get("report").toString();assertTrue(report.contains("does not allow")&&report.contains("does not exist"),report);
  }
  for(String folder:List.of("A","B"))try(var all=Files.list(e.folder("file:"+folder+name))){assertEquals(0,all.count());}
 }
 @Test void codeOnlyInstalls()throws Exception{
  String code=create(both());
  var session=new JSch().getSession(name,"127.0.0.1",sftp.server.getPort());session.setConfig("StrictHostKeyChecking","no");session.setConfig("PreferredAuthentications","password");session.setPassword(code);session.connect(8000);
  var c=(ChannelSftp)session.openChannel("sftp");c.connect(8000);
  assertThrows(SftpException.class,()->c.put(new ByteArrayInputStream(new byte[3]),"/Orders"+name+"/x.txt"));assertThrows(SftpException.class,()->c.ls("/Reports"+name));
  assertThrows(SftpException.class,()->c.put(new ByteArrayInputStream("error=x".getBytes()),"/_agent/status"));assertThrows(SftpException.class,()->c.put(new ByteArrayInputStream("nonsense".getBytes()),"/_agent/key.pub"));
  var config=new ByteArrayOutputStream();try{c.get("/_agent/config",config);}catch(SftpException refused){}assertEquals(0,config.size());
  session.disconnect();assertTrue(agents.joins(name,code));
  e.db.update("update transfer_agents set code_until=1 where agent_name=?",name);assertFalse(agents.joins(name,code));
  for(int n=0;n<8;n++)assertFalse(sftp.server.getPasswordAuthenticator().authenticate(name,"guess"+n,null));
  assertNotNull(((Accounts)users).partner(name));
 }
 @Test void refusesUnsafeFolders(){
  for(var bad:List.of(new Agents.Folder("SEND","relative/path","file:X",false),new Agents.Folder("SEND","/a/../etc","file:X",false),new Agents.Folder("SEND","/a","sftp:x/y",false),new Agents.Folder("SEND","/a","file:_agent",false),new Agents.Folder("BOTH","/a","file:X",false)))
   assertThrows(ResponseStatusException.class,()->agents.create(new Agents.Request(name,List.of(bad))),bad.toString());
  assertThrows(ResponseStatusException.class,()->agents.create(new Agents.Request("admin",both())));
 }
 @Test void packageRunsOnItsOwn()throws Exception{
  var response=new MockHttpServletResponse();agents.download(response);Path to=Files.createTempDirectory("package");
  try(var zip=new java.util.zip.ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))){for(var n=zip.getNextEntry();n!=null;n=zip.getNextEntry()){Path p=to.resolve(n.getName());Files.createDirectories(p.getParent());Files.copy(zip,p);}}
  String code=create(both());put(out.resolve("pkg.txt"),"packaged");settings(code,home.resolve("data"));
  var run=new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),"-jar",to.resolve("relay-agent/relay-agent.jar").toString(),home.resolve("agent.properties").toString(),"--once").redirectErrorStream(true).start();
  String log=new String(run.getInputStream().readAllBytes());assertEquals(0,run.waitFor(),log);
  assertEquals("packaged",Files.readString(e.folder("file:Orders"+name).resolve("pkg.txt")),log);
 }
}
