package mft;

import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.security.*;
import java.security.spec.*;
import java.time.Duration;
import java.util.*;
import org.apache.sshd.common.config.keys.*;
import org.apache.sshd.common.file.FileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.common.session.SessionContext;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator;
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.server.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.web.bind.annotation.*;
import jakarta.annotation.PreDestroy;
import static mft.App.check;

@RestController
class PartnerSftp {
 static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(PartnerSftp.class);
 final Engine engine;
 final Gateway gateway;
 final Accounts accounts;
 final Agents agents;
 static final org.apache.sshd.common.AttributeRepository.AttributeKey<Boolean> JOINING=new org.apache.sshd.common.AttributeRepository.AttributeKey<>();
 @Value("${relay.sftp:false}") boolean enabled;
 @Value("${relay.sftp-port:2222}") int port;
 @Value("${relay.sftp-max-gb:16}") int gigabytes;
 @Value("${relay.sftp-sessions:20}") int sessions;
 SshServer server;
 PartnerSftp(Engine engine,Gateway gateway,JdbcUserDetailsManager accounts,Agents agents){this.agents=agents;this.engine=engine;this.gateway=gateway;this.accounts=(Accounts)accounts;}
 KeyPair host()throws Exception{
  for(int attempt=0;attempt<2;attempt++){
   var rows=engine.db.query("select sealed from ssh_host where key_id='ecdsa'",(rs,n)->rs.getBytes(1));
   if(!rows.isEmpty()){
    var both=engine.jobs.crypt("ssh-host/ecdsa",rows.getFirst(),false);int split=java.nio.ByteBuffer.wrap(both).getInt();
    var factory=KeyFactory.getInstance("EC");
    return new KeyPair(factory.generatePublic(new X509EncodedKeySpec(Arrays.copyOfRange(both,4,4+split))),factory.generatePrivate(new PKCS8EncodedKeySpec(Arrays.copyOfRange(both,4+split,both.length))));
   }
   var made=KeyPairGenerator.getInstance("EC");made.initialize(new ECGenParameterSpec("secp256r1"));var pair=made.generateKeyPair();
   byte[] open=pair.getPublic().getEncoded(),secret=pair.getPrivate().getEncoded();
   byte[] both=java.nio.ByteBuffer.allocate(4+open.length+secret.length).putInt(open.length).put(open).put(secret).array();
   try{engine.db.update("insert into ssh_host(key_id,sealed) values('ecdsa',?)",engine.jobs.crypt("ssh-host/ecdsa",both,true));}
   catch(org.springframework.dao.DuplicateKeyException raced){LOG.debug("Host key created by another instance");}
  }
  throw new IllegalStateException("SSH host key unavailable");
 }
 boolean known(String name,PublicKey key){
  if(accounts.partner(name)==null)return false;
  return engine.db.queryForObject("select count(*) from client_keys where account_name=? and fingerprint=?",Integer.class,name,KeyUtils.getFingerPrint(key))>0;
 }
 @EventListener(ApplicationReadyEvent.class) void start()throws Exception{
  if(!enabled)return;
  var s=SshServer.setUpDefaultServer();
  s.setPort(port);s.setKeyPairProvider(KeyPairProvider.wrap(host()));
  s.setPasswordAuthenticator((name,password,session)->{
   if(!agents.exists(name))return accounts.partner(name,password);
   if(!agents.joins(name,password))return false;
   session.setAttribute(JOINING,true);return true;
  });
  s.setPublickeyAuthenticator((name,key,session)->known(name,key));
  s.setKeyboardInteractiveAuthenticator(KeyboardInteractiveAuthenticator.NONE);
  s.setUserAuthFactories(List.of(UserAuthPublicKeyFactory.INSTANCE,UserAuthPasswordFactory.INSTANCE));
  CoreModuleProperties.MAX_AUTH_REQUESTS.set(s,6);CoreModuleProperties.AUTH_TIMEOUT.set(s,Duration.ofSeconds(60));
  CoreModuleProperties.IDLE_TIMEOUT.set(s,Duration.ofMinutes(15));CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(s,sessions);
  CoreModuleProperties.SERVER_IDENTIFICATION.set(s,"Relay");
  s.setFileSystemFactory(new FileSystemFactory(){
   public Path getUserHomeDir(SessionContext session){return null;}
   public FileSystem createFileSystem(SessionContext session){return new PartnerFiles(gateway,accounts,session.getUsername(),gigabytes*1_073_741_824L,agents.exists(session.getUsername())?agents:null,Boolean.TRUE.equals(session.getAttribute(JOINING)));}
  });
  var files=new SftpSubsystemFactory.Builder().withFileSystemAccessor(new SftpFileSystemAccessor(){
   @Override public SeekableByteChannel openFile(SftpSubsystemProxy subsystem,FileHandle handle,Path file,String name,Set<? extends OpenOption> options,FileAttribute<?>... attrs)throws IOException{return Files.newByteChannel(file,options);}
   @Override public void syncFileData(SftpSubsystemProxy subsystem,FileHandle handle,Path file,String name,java.nio.channels.Channel channel){}
   @Override public void closeFile(SftpSubsystemProxy subsystem,FileHandle handle,Path file,String name,java.nio.channels.Channel channel,Set<? extends OpenOption> options)throws IOException{if(channel!=null)channel.close();}
  }).build();
  files.addSftpEventListener(new SftpEventListener(){
   @Override public void initialized(ServerSession session,int version){
    if(agents.exists(session.getUsername()))return;
    accounts.audit(session.getUsername(),"Sign in","SFTP · "+(session.getClientAddress() instanceof java.net.InetSocketAddress at?at.getAddress().getHostAddress():""));
   }
   @Override public void closing(ServerSession session,String remote,Handle local){
    if(local instanceof FileHandle file&&file.getFileChannel() instanceof PartnerFiles.Upload upload)upload.complete=true;
    if(local instanceof FileHandle file&&file.getFileChannel() instanceof PartnerFiles.Note note)note.complete=true;
   }
  });
  s.setSubsystemFactories(List.of(files));
  s.start();server=s;LOG.info("Partner SFTP is listening on port {}",port);
 }
 @PreDestroy void stop()throws IOException{if(server!=null)server.stop(true);}
 record Key(String type,String fingerprint){}
 static Key parse(String line)throws IOException,GeneralSecurityException{
  var entry=PublicKeyEntry.parsePublicKeyEntry(line.strip());check(entry!=null);
  var key=entry.resolvePublicKey(null,Map.of(),null);String type=KeyUtils.getKeyType(key);
  check(key!=null&&type!=null&&!type.equals("ssh-dss")&&(!type.equals("ssh-rsa")||KeyUtils.getKeySize(key)>=2048));
  return new Key(type,KeyUtils.getFingerPrint(key));
 }
 record NewKey(String account,String label,String key){}
 @GetMapping("/api/partner-sftp") Object state()throws Exception{
  var result=new LinkedHashMap<String,Object>();
  result.put("enabled",server!=null);result.put("port",port);result.put("sessions",server==null?0:server.getActiveSessions().size());
  result.put("fingerprint",server==null?null:KeyUtils.getFingerPrint(host().getPublic()));
  result.put("keys",engine.db.queryForList("select KEY_NO,ACCOUNT_NAME,LABEL_NAME,KEY_TYPE,FINGERPRINT,CREATED_MS from client_keys order by account_name,label_name"));
  return result;
 }
 @PostMapping("/api/partner-sftp/keys") void add(@RequestBody NewKey k)throws Exception{
  check(k.account!=null&&accounts.partner(k.account)!=null&&k.label!=null&&k.label.matches("[A-Za-z0-9][A-Za-z0-9 _.@-]{0,62}")&&k.key!=null&&k.key.length()<=8000&&!k.key.contains("PRIVATE KEY"));
  check(!agents.exists(k.account));
  Key key;
  try{key=parse(k.key);}catch(IllegalArgumentException|IOException|GeneralSecurityException bad){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);}
  try{engine.db.update("insert into client_keys(account_name,label_name,key_type,fingerprint,created_ms) values(?,?,?,?,?)",k.account,k.label,key.type,key.fingerprint,System.currentTimeMillis());}
  catch(org.springframework.dao.DuplicateKeyException taken){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT);}
  engine.catalog.audit("Add SSH key","Gateway",k.account+" · "+k.label);
 }
 @PostMapping("/api/partner-sftp/keys/{id}/delete") void remove(@PathVariable long id){
  var rows=engine.db.queryForList("select account_name,label_name from client_keys where key_no=?",id);check(rows.size()==1);
  engine.db.update("delete from client_keys where key_no=?",id);engine.catalog.audit("Remove SSH key","Gateway",rows.getFirst().get("ACCOUNT_NAME")+" · "+rows.getFirst().get("LABEL_NAME"));
 }
}
