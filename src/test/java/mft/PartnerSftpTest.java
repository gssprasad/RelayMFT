package mft;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:partner;MODE=MSSQLServer","relay.scheduler=false","relay.sftp=true","relay.sftp-port=0"})
class PartnerSftpTest {
 static final String PASSWORD="first-long-secret";
 @Autowired Engine e;
 @Autowired App app;
 @Autowired Gateway gateway;
 @Autowired PartnerSftp sftp;
 String user;
 Session session;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("partner").resolve("files"));user="p"+UUID.randomUUID().toString().substring(0,8);
  app.create(new App.Account(user,PASSWORD,"CLIENT"));
  for(String right:List.of("UPLOAD","DOWNLOAD","FULL"))gateway.mount(new Gateway.Mount(user,right,"file:"+right+user,right));
 }
 @AfterEach void done(){if(session!=null)session.disconnect();}
 ChannelSftp open(byte[] key,String password)throws Exception{
  var ssh=new JSch();if(key!=null)ssh.addIdentity("k",key,null,null);
  session=ssh.getSession(user,"127.0.0.1",sftp.server.getPort());session.setConfig("StrictHostKeyChecking","no");session.setConfig("PreferredAuthentications",key==null?"password":"publickey");session.setPassword(password);session.connect(8000);
  var c=(ChannelSftp)session.openChannel("sftp");c.connect(8000);return c;
 }
 static InputStream data(String text){return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));}
 void refused(org.junit.jupiter.api.function.Executable action){assertThrows(SftpException.class,action);}
 @Test void permissions()throws Exception{
  var c=open(null,PASSWORD);
  c.put(data("one"),"/UPLOAD/a.txt");assertEquals(3,c.lstat("/UPLOAD/a.txt").getSize());assertEquals(List.of(),names(c,"/UPLOAD"));
  assertEquals("one",Files.readString(e.folder("file:UPLOAD"+user).resolve("a.txt")));
  refused(()->c.get("/UPLOAD/a.txt",new ByteArrayOutputStream()));refused(()->c.put(data("two"),"/UPLOAD/a.txt"));refused(()->c.put(data("x"),"/DOWNLOAD/x"));refused(()->c.rm("/UPLOAD/a.txt"));
  c.rename("/UPLOAD/a.txt","/UPLOAD/b.txt");assertTrue(Files.exists(e.folder("file:UPLOAD"+user).resolve("b.txt")));
  assertEquals("b.txt",e.db.queryForObject("select item from flows where actor=?",String.class,user));
  Files.writeString(e.folder("file:DOWNLOAD"+user).resolve("r.txt"),"report");var out=new ByteArrayOutputStream();c.get("/DOWNLOAD/r.txt",out);assertEquals("report",out.toString());
  refused(()->c.rm("/DOWNLOAD/r.txt"));
  c.mkdir("/FULL/d");c.put(data("z"),"/FULL/d/z");c.rm("/FULL/d/z");c.rmdir("/FULL/d");
  Files.createSymbolicLink(e.folder("file:FULL"+user).resolve("out"),Path.of("/etc"));refused(()->c.get("/FULL/out/passwd",new ByteArrayOutputStream()));refused(()->c.ls("/FULL/../../etc"));
  e.db.update("delete from mounts where account_name=? and permission='FULL'",user);refused(()->c.put(data("z"),"/FULL/z"));
  e.db.update("update users set enabled=0 where username=?",user);refused(()->c.ls("/DOWNLOAD"));
  assertEquals(1,e.db.queryForObject("select count(*) from file_audit where actor=? and operation='Download' and item='r.txt'",Integer.class,user));
 }
 List<String> names(ChannelSftp c,String path)throws Exception{return c.ls(path).stream().map(ChannelSftp.LsEntry::getFilename).filter(n->!n.startsWith(".")).toList();}
 @Test void droppedUploadIsNotPublished()throws Exception{
  var c=open(null,PASSWORD);var out=c.put("/FULL/half.bin");out.write(new byte[200_000]);out.flush();Thread.sleep(500);session.disconnect();
  Path dir=e.folder("file:FULL"+user);
  for(int i=0;i<50;i++){try(var all=Files.list(dir)){if(all.findAny().isEmpty())break;}Thread.sleep(100);}
  try(var all=Files.list(dir)){assertEquals(0,all.count());}
  assertTrue(e.db.queryForObject("select problem from flows where actor=?",String.class,user).contains("closed"));
 }
 @Test void keysAndLockout()throws Exception{
  var bytes=new ByteArrayOutputStream();var line=new ByteArrayOutputStream();
  var pair=KeyPair.genKeyPair(new JSch(),KeyPair.ED25519);pair.writeOpenSSHv1PrivateKey(bytes,null);pair.writePublicKey(line,"partner");
  assertThrows(JSchException.class,()->open(bytes.toByteArray(),null));
  org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(new org.springframework.security.authentication.TestingAuthenticationToken("qa",""));
  sftp.add(new PartnerSftp.NewKey(user,"laptop",line.toString()));
  assertThrows(Exception.class,()->sftp.add(new PartnerSftp.NewKey(user,"again",line.toString())));
  assertThrows(Exception.class,()->sftp.add(new PartnerSftp.NewKey("admin","laptop",line.toString())));
  assertThrows(Exception.class,()->sftp.add(new PartnerSftp.NewKey(user,"bad",bytes.toString())));
  open(bytes.toByteArray(),null).ls("/");session.disconnect();
  for(int i=0;i<5;i++)assertThrows(JSchException.class,()->open(null,"wrong-password"));
  assertThrows(JSchException.class,()->open(null,PASSWORD));assertThrows(JSchException.class,()->open(bytes.toByteArray(),null));
 }
 @Test void agentExchangesFiles()throws Exception{
  Path home=Files.createTempDirectory("agent"),out=Files.createDirectory(home.resolve("out")),in=Files.createDirectory(home.resolve("in")),sent=home.resolve("sent");
  Files.writeString(home.resolve("pw"),PASSWORD+"\n");
  String print=org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(sftp.host().getPublic());
  String base="host=127.0.0.1\nport="+sftp.server.getPort()+"\nuser="+user+"\npassword.file="+home.resolve("pw")+"\nstate="+home.resolve("state")+"\nsettle=1\nsend.1="+out+" -> /UPLOAD\nsend.1.archive="+sent+"\nreceive.1=/DOWNLOAD -> "+in+"\n";
  Path file=home.resolve("agent.properties");Files.writeString(file,base+"fingerprint=SHA256:wrong\n");
  try(var bad=new RelayAgent(file)){assertThrows(JSchException.class,bad::round);}
  Files.writeString(file,base+"fingerprint="+print+"\n");
  byte[] big=new byte[5_000_000];new java.util.Random(3).nextBytes(big);Files.write(out.resolve("big.bin"),big).toFile().setLastModified(1000);Files.writeString(out.resolve("fresh.txt"),"still writing").toFile().setLastModified(System.currentTimeMillis()+60_000);
  Path reports=e.folder("file:DOWNLOAD"+user);Files.writeString(reports.resolve("r.txt"),"report");
  try(var agent=new RelayAgent(file)){
   assertThrows(IllegalStateException.class,()->new RelayAgent(file));
   assertEquals(2,agent.round());assertArrayEquals(big,Files.readAllBytes(e.folder("file:UPLOAD"+user).resolve("big.bin")));
   assertTrue(Files.exists(sent.resolve("big.bin"))&&Files.notExists(out.resolve("big.bin"))&&Files.exists(out.resolve("fresh.txt")));assertEquals("report",Files.readString(in.resolve("r.txt")));
   Files.delete(in.resolve("r.txt"));assertEquals(0,agent.round());
   Files.writeString(out.resolve("big.bin"),"same name").toFile().setLastModified(2000);assertEquals(0,agent.round());assertTrue(Files.exists(out.resolve("big.bin")));
   for(var s:sftp.server.getActiveSessions())s.close(true);Thread.sleep(300);assertEquals(0,agent.round());Files.delete(e.folder("file:UPLOAD"+user).resolve("big.bin"));assertEquals(1,agent.round());
  }catch(IllegalStateException locked){throw new AssertionError(locked);}
  try(var again=new RelayAgent(file)){assertEquals(0,again.round());assertTrue(Files.notExists(in.resolve("r.txt")));}
 }
}
