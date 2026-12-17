package mft;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyPairGenerator;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.bouncycastle.bcpg.*;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.operator.jcajce.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:features;MODE=MSSQLServer","relay.scheduler=false"})
class MftFeaturesTest {
 @Autowired Engine e;
 @Autowired OpenPgp pgp;
 @Autowired Operations operations;
 @Autowired Workspace workspace;
 String k;
 @BeforeEach void init()throws Exception{e.root=Files.createDirectories(Files.createTempDirectory("features").resolve("files"));k=UUID.randomUUID().toString().substring(0,8);}
 static RouteOptions options(String json)throws Exception{return RouteOptions.JSON.readValue(json,RouteOptions.class);}
 static List<String> split(String text,String value,String keep)throws Exception{
  var json=RouteOptions.JSON.createObjectNode().put("split","PATTERN").put("splitValue",value).put("keepDelimiter",keep).toString();
  return options(json).parts(text.getBytes(StandardCharsets.UTF_8)).stream().map(x->new String(x,StandardCharsets.UTF_8)).toList();
 }
 TransferWorker route(String from,String to,String mode,String json)throws Exception{
  e.create(new Engine.RouteSpec(from,to,mode,30,"*","REMOVE",false,null,null,null,null,0,false,false,List.of(to),false,0,options(json)));
  var row=e.db.queryForMap("select * from routes where source=? and retired=0",from);
  e.db.update("update routes set lease_id='t',lease_until=? where id=?",System.currentTimeMillis()+600000,row.get("ID"));return new TransferWorker(e,row,"t");
 }
 Path put(String folder,String name,byte[] data)throws Exception{Path p=e.folder(folder).resolve(name);Files.createDirectories(p.getParent());Files.write(p,data);p.toFile().setLastModified(1000);return p;}
 @Test void patterns()throws Exception{
  assertEquals(List.of("a","b","ü"),split("a\r\nb\nü","\\r?\\n","NONE"));
  assertEquals(List.of("a\r\n","b\n","c"),split("a\r\nb\nc","\\r?\\n","AFTER"));
  assertEquals(List.of("x","HDR1aa","HDR2bb"),split("xHDR1aaHDR2bb","HDR[0-9]","BEFORE"));
  assertEquals(List.of("HDR1aa","HDR2bb"),split("HDR1aaHDR2bb","HDR[0-9]","BEFORE"));
  assertEquals(List.of("same"),split("same","zzz","NONE"));
  assertThrows(IllegalStateException.class,()->split("abc","(?=b)","NONE"));
  for(String bad:List.of("[","","a*"))assertThrows(Exception.class,()->options(RouteOptions.JSON.createObjectNode().put("split","PATTERN").put("splitValue",bad).toString()).validate("file:a",List.of("rabbit:q"),"PLAIN",false,e),bad);
  var fixed=options("{\"split\":\"DELIMITER\",\"splitValue\":\"|\",\"keepDelimiter\":\"AFTER\"}").parts("a|b|".getBytes());
  assertEquals(List.of("a|","b|"),fixed.stream().map(String::new).toList());
 }
 @Test void slowPatternIsStopped(){
  long start=System.nanoTime();RouteOptions.patience=700;
  try{assertThrows(IllegalStateException.class,()->split("a".repeat(5000),"(.*)(.*)(.*)(.*)(.*)(.*)x","NONE"));}finally{RouteOptions.patience=20_000;}
  assertTrue(System.nanoTime()-start<10_000_000_000L);
 }
 @Test void preTransferCall()throws Exception{
  var old=e.notices.sender;var answer=new AtomicInteger(409);var asked=new ArrayList<String>();
  try{
   e.db.update("insert into api_calls(call_id,settings_data) values(?,?)","gate"+k,new byte[]{1});
   e.notices.sender=(call,body)->{asked.add(call+body);return answer.get();};
   var w=route("file:a"+k,"file:b"+k,"PLAIN","{\"beforeCall\":\"gate"+k+"\"}");put(w.src,"one.txt",new byte[]{1});w.discover();w.drain();
   assertTrue(Files.notExists(e.folder(w.dest).resolve("one.txt")));
   var job=e.db.queryForMap("select state,fault from transfer_jobs where route_id=?",w.rid);assertEquals("RETRY",job.get("STATE"));assertTrue(job.get("FAULT").toString().contains("409"));
   answer.set(200);e.db.update("update transfer_jobs set next_try=0 where route_id=?",w.rid);w.drain();
   assertTrue(Files.exists(e.folder(w.dest).resolve("one.txt")));assertEquals(2,asked.size());assertTrue(asked.getFirst().contains("BEFORE_TRANSFER"));
   assertTrue(workspace.referenced("gate"+k));
  }finally{e.notices.sender=old;}
 }
 void keys()throws Exception{
  org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(new org.springframework.security.authentication.TestingAuthenticationToken("qa",""));
  var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);
  var pair=new JcaPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL,generator.generateKeyPair(),new Date());
  var sha=new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
  var secret=new PGPSecretKey(PGPSignature.POSITIVE_CERTIFICATION,pair,"Relay test",sha,null,null,new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL,HashAlgorithmTags.SHA256),null);
  pgp.add(new OpenPgp.Entry("pub"+k,"public",Base64.getEncoder().encodeToString(secret.getPublicKey().getEncoded()),""));
  pgp.add(new OpenPgp.Entry("sec"+k,"private",Base64.getEncoder().encodeToString(secret.getEncoded()),""));
 }
 @Test void largePgpFiles()throws Exception{
  keys();byte[] data=new byte[40_000_003];new Random(9).nextBytes(data);
  var lock=route("file:a"+k,"file:b"+k,"PGP_ENCRYPT:pub"+k,"{}");put(lock.src,"big.pgp",data);lock.discover();lock.drain();
  Path sealed=e.folder(lock.dest).resolve("big.pgp");assertTrue(Files.size(sealed)>data.length&&Files.notExists(e.folder(lock.src).resolve("big.pgp")));
  sealed.toFile().setLastModified(1000);byte[] cipher=Files.readAllBytes(sealed);
  var open=route("file:b"+k,"file:c"+k,"PGP_DECRYPT:sec"+k,"{}");open.discover();open.drain();
  assertArrayEquals(data,Files.readAllBytes(e.folder(open.dest).resolve("big.pgp")));
  cipher[cipher.length-9]^=1;put(open.src,"bad.pgp",cipher);open.discover();open.drain();
  assertTrue(Files.notExists(e.folder(open.dest).resolve("bad.pgp"))&&Files.exists(e.folder(open.src).resolve("bad.pgp")));
  assertNotEquals("DONE",e.db.queryForObject("select state from transfer_jobs where item='bad.pgp' and route_id=?",String.class,open.rid));
  try(var left=Files.list(StreamCopy.spool(e))){for(Path p:left.toList()){assertTrue(p.toString().endsWith(".part"));p.toFile().setLastModified(1000);}}
  e.db.update("update transfer_jobs set state='DONE',phase='CANCELLED' where item='bad.pgp'");operations.sweep();
  try(var left=Files.list(StreamCopy.spool(e))){assertEquals(0,left.count());}
 }
 @Test void contentionIsRetried(){
  var tries=new AtomicInteger();
  int result=e.tx.execute(s->{if(tries.incrementAndGet()<3)throw new org.springframework.dao.CannotAcquireLockException("deadlock");return 7;});
  assertEquals(7,result);assertEquals(3,tries.get());tries.set(0);
  assertThrows(org.springframework.dao.CannotAcquireLockException.class,()->e.tx.execute(s->e.tx.execute(x->{tries.incrementAndGet();throw new org.springframework.dao.CannotAcquireLockException("deadlock");})));
  assertEquals(Database.TRIES,tries.get());
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_SFTP_TEST",matches="true") void subfoldersOverSftp()throws Exception{
  var up=route("file:a"+k,"sftp:incoming","PLAIN","{\"subfolders\":true}");
  byte[] big=new byte[FileOps.MAX+3];new Random(4).nextBytes(big);put(up.src,"t"+k+"/x/y/one.txt",new byte[]{1});put(up.src,"t"+k+"/big.bin",big);up.discover();up.drain();
  assertEquals(2,e.db.queryForObject("select count(*) from transfer_jobs where route_id=? and state='DONE'",Integer.class,up.rid));
  Thread.sleep(2200);
  var down=route("sftp:incoming","file:c"+k,"PLAIN","{\"subfolders\":true}");down.discover();down.drain();
  assertArrayEquals(big,Files.readAllBytes(e.folder(down.dest).resolve("t"+k+"/big.bin")));assertTrue(Files.exists(e.folder(down.dest).resolve("t"+k+"/x/y/one.txt")));
 }
}
