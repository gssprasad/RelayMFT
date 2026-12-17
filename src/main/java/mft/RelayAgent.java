package mft;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** Runs on another machine without Spring. Folders come from its own settings file or from the Relay console. */
public final class RelayAgent implements AutoCloseable {
 record Send(Path folder,String remote,Path archive){}
 record Receive(String remote,Path folder){}
 final Properties settings;
 final Path state;
 final List<Send> sends=new ArrayList<>();
 final List<Receive> receives=new ArrayList<>();
 final long settle;
 static final String VERSION="2.1";
 long every=60_000;
 final List<Path> allowed=new ArrayList<>();
 final boolean managed;
 final Map<String,String> problems=new TreeMap<>();
 private long reported,sentFiles,gotFiles,lastMoved;
 private boolean paused;
 private String lastError="",told="",issue;
 final Set<String> done=new HashSet<>();
 final Set<String> warned=new HashSet<>();
 private final FileChannel guard;
 private Session session;
 private ChannelSftp channel;
 RelayAgent(Path file)throws Exception{
  settings=new Properties();
  try(var in=Files.newBufferedReader(file)){settings.load(in);}
  Path home=file.toAbsolutePath().getParent();
  state=Files.createDirectories(home.resolve(need("state")));
  settle=Long.parseLong(settings.getProperty("settle","2"))*1000;
  for(int n=1;settings.containsKey("send."+n);n++){
   var sides=need("send."+n).split("\\s*->\\s*");String archive=settings.getProperty("send."+n+".archive","").strip();
   sends.add(new Send(folder(sides[0]),remote(sides[1]),archive.isEmpty()?null:Files.createDirectories(Path.of(archive))));
  }
  for(int n=1;settings.containsKey("receive."+n);n++){var sides=need("receive."+n).split("\\s*->\\s*");receives.add(new Receive(remote(sides[0]),folder(sides[1])));}
  for(int n=1;settings.containsKey("allow."+n);n++)allowed.add(folder(need("allow."+n)).toRealPath());
  managed=!allowed.isEmpty();
  if(managed&&!(sends.isEmpty()&&receives.isEmpty()))throw new IllegalArgumentException("Use allow lines with folders set in Relay, or send and receive lines here, not both");
  if(!managed&&sends.isEmpty()&&receives.isEmpty())throw new IllegalArgumentException("Add an allow.1 line, or at least one send.1 or receive.1 line");
  if(!need("fingerprint").startsWith("SHA256:"))throw new IllegalArgumentException("fingerprint must start with SHA256:");
  guard=FileChannel.open(state.resolve("lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
  if(guard.tryLock()==null)throw new IllegalStateException("Another agent already uses "+state);
  Path ledger=state.resolve("done");
  if(Files.exists(ledger))done.addAll(Files.readAllLines(ledger));
 }
 String need(String key){String value=settings.getProperty(key,"").strip();if(value.isEmpty())throw new IllegalArgumentException("Set "+key+" in the agent settings");return value;}
 static Path folder(String text)throws IOException{Path p=Path.of(text.strip()).toAbsolutePath().normalize();if(!Files.isDirectory(p))throw new IllegalArgumentException("The folder "+p+" does not exist");return p;}
 static String remote(String text){String s=text.strip();if(!s.matches("/[A-Za-z0-9_-]{1,64}(/[^/]+)*"))throw new IllegalArgumentException("Write Relay folders like /Orders");return s;}
 static void log(String text){System.out.println(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)+" "+text);}
 void connect()throws Exception{
  if(channel!=null&&channel.isConnected())return;
  disconnect();
  if(!managed){String key=settings.getProperty("key","").strip();open(key,key.isEmpty()?Files.readString(Path.of(need("password.file"))).strip():null);}
  else{
   Path key=state.resolve("agent_key");boolean fresh=Files.notExists(key);
   if(fresh)generate(key);
   try{if(fresh)throw new JSchException("Auth fail");open(key.toString(),null);}
   catch(JSchException refused){
    String code=settings.getProperty("code","").strip();
    if(refused.getMessage()==null||!refused.getMessage().contains("Auth fail"))throw refused;
    if(code.isEmpty())throw new JSchException("Relay did not accept this agent. Create a new install code in Relay and put it in the code line");
    disconnect();
    try{open("",code);}catch(JSchException ex){throw ex.getMessage()!=null&&ex.getMessage().contains("Auth fail")?new JSchException("Relay did not accept the install code. Codes work once and for 24 hours. Create a new one in Relay"):ex;}
    var line=new ByteArrayOutputStream();var pair=KeyPair.load(new JSch(),key.toString());pair.writePublicKey(line,"relay-agent");pair.dispose();
    channel.put(new ByteArrayInputStream(line.toByteArray()),"/_agent/key.pub");disconnect();open(key.toString(),null);log("Installed. This agent now signs in with its own key");
   }
  }
  log("Connected to "+need("host"));
 }
 static void generate(Path key)throws Exception{
  var bytes=new ByteArrayOutputStream();var pair=KeyPair.genKeyPair(new JSch(),KeyPair.ED25519);pair.writeOpenSSHv1PrivateKey(bytes,null);pair.dispose();
  Path fresh=key.resolveSibling("agent_key.new");Files.deleteIfExists(fresh);
  if(key.getFileSystem().supportedFileAttributeViews().contains("posix"))Files.createFile(fresh,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
  Files.write(fresh,bytes.toByteArray());Files.move(fresh,key,StandardCopyOption.ATOMIC_MOVE);
 }
 private void open(String key,String password)throws Exception{
  var ssh=new JSch();String expected=need("fingerprint");
  ssh.setHostKeyRepository(new HostKeyRepository(){
   public int check(String host,byte[] blob){
    try{return expected.equals("SHA256:"+Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob)))?OK:CHANGED;}
    catch(java.security.NoSuchAlgorithmException ex){return CHANGED;}
   }
   public void add(HostKey hostkey,UserInfo ui){}
   public void remove(String host,String type){}
   public void remove(String host,String type,byte[] blob){}
   public String getKnownHostsRepositoryID(){return "agent settings";}
   public HostKey[] getHostKey(){return new HostKey[0];}
   public HostKey[] getHostKey(String host,String type){return new HostKey[0];}
  });
  if(!key.isEmpty())ssh.addIdentity(key);
  session=ssh.getSession(need("user"),need("host"),Integer.parseInt(settings.getProperty("port","2222").strip()));
  session.setConfig("StrictHostKeyChecking","yes");session.setConfig("PreferredAuthentications",key.isEmpty()?"password":"publickey");
  if(key.isEmpty())session.setPassword(password);
  session.setTimeout(60_000);session.setServerAliveInterval(30_000);session.connect(15_000);
  channel=(ChannelSftp)session.openChannel("sftp");channel.connect(15_000);
 }
 void disconnect(){if(channel!=null)channel.disconnect();if(session!=null)session.disconnect();channel=null;session=null;}
 void remember(String entry)throws IOException{
  done.add(entry);
  try(var out=FileChannel.open(state.resolve("done"),StandardOpenOption.CREATE,StandardOpenOption.APPEND)){out.write(java.nio.ByteBuffer.wrap((entry+"\n").getBytes(StandardCharsets.UTF_8)));out.force(true);}
 }
 void forget(Set<String> keep,String prefix)throws IOException{
  if(!done.removeIf(x->x.startsWith(prefix)&&!keep.contains(x)))return;
  Path fresh=state.resolve("done.new");Files.write(fresh,done);Files.move(fresh,state.resolve("done"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
 }
 void once(String key,String text){issue=text;if(warned.add(key))log(text);}
 static String mark(String prefix,String name,long size,long time){return prefix+name+"|"+size+"|"+time;}
 int round()throws Exception{
  connect();int moved=0;
  if(managed&&System.currentTimeMillis()-reported>=every)setup();
  if(paused)return 0;
  for(var s:sends){int n=managed?guarded(s.remote,()->send(s)):send(s);moved+=n;sentFiles+=n;}
  for(var r:receives){int n=managed?guarded(r.remote,()->receive(r)):receive(r);moved+=n;gotFiles+=n;}
  if(moved>0)lastMoved=System.currentTimeMillis();
  lastError="";
  if(managed&&(moved>0||!told.equals(problems.toString())))report();
  return moved;
 }
 interface Step{int run()throws Exception;}
 int guarded(String remote,Step step)throws Exception{
  issue=null;
  try{int n=step.run();if(issue==null)problems.remove(remote);else problems.put(remote,issue);return n;}
  catch(SftpException ex){if(!channel.isConnected()||ex.getCause() instanceof IOException)throw ex;return trouble(remote,"Relay refused: "+ex.getMessage());}
  catch(FileSystemException|UncheckedIOException ex){return trouble(remote,ex instanceof NoSuchFileException?"The folder does not exist on this machine":ex instanceof AccessDeniedException?"This agent is not allowed to change "+ex.getMessage():String.valueOf(ex.getMessage()));}
 }
 int trouble(String remote,String text){if(!text.equals(problems.put(remote,text)))log(remote+": "+text);return 0;}
 Path permitted(String local)throws IOException{
  Path p=Path.of(local).toAbsolutePath().normalize();
  if(!Files.isDirectory(p))throw new NoSuchFileException(local);
  Path real=p.toRealPath();
  return allowed.stream().anyMatch(real::startsWith)?real:null;
 }
 void setup()throws Exception{
  var bytes=new ByteArrayOutputStream();channel.get("/_agent/config",bytes);
  var config=new Properties();config.load(new StringReader(bytes.toString(StandardCharsets.UTF_8)));
  boolean hold=Boolean.parseBoolean(config.getProperty("paused"));
  if(hold!=paused)log(hold?"Paused in Relay":"Resumed in Relay");
  paused=hold;sends.clear();receives.clear();var current=new HashSet<String>();
  for(int n=1;config.containsKey("folder."+n+".remote");n++){
   String remote=remote(config.getProperty("folder."+n+".remote")),local=config.getProperty("folder."+n+".local","");current.add(remote);
   try{
    Path p=permitted(local);
    if(p==null){trouble(remote,"This machine does not allow "+local+". Its owner can add an allow line");continue;}
    problems.remove(remote);
    if(config.getProperty("folder."+n+".direction","").equals("SEND"))sends.add(new Send(p,remote,Boolean.parseBoolean(config.getProperty("folder."+n+".keep"))?Files.createDirectories(p.resolve("sent")):null));
    else receives.add(new Receive(remote,p));
   }catch(InvalidPathException|IOException ex){trouble(remote,ex instanceof NoSuchFileException?"The folder "+local+" does not exist on this machine":"Cannot use "+local+": "+ex.getMessage());}
  }
  problems.keySet().retainAll(current);report();
 }
 void report()throws Exception{
  var facts=new Properties();String machine;
  try{machine=java.net.InetAddress.getLocalHost().getHostName();}catch(java.net.UnknownHostException ex){machine="unknown";}
  facts.setProperty("version",VERSION);facts.setProperty("machine",machine);facts.setProperty("system",System.getProperty("os.name"));
  facts.setProperty("sent",String.valueOf(sentFiles));facts.setProperty("received",String.valueOf(gotFiles));if(lastMoved>0)facts.setProperty("moved",String.valueOf(lastMoved));
  if(!lastError.isEmpty())facts.setProperty("error",lastError);
  int n=0;for(var p:problems.entrySet())facts.setProperty("folder."+(++n),p.getKey().substring(1)+": "+p.getValue());
  var text=new StringWriter();facts.store(text,null);
  channel.put(new ByteArrayInputStream(text.toString().getBytes(StandardCharsets.UTF_8)),"/_agent/status");
  reported=System.currentTimeMillis();told=problems.toString();
 }
 int send(Send s)throws Exception{
  String prefix="sent|"+s.folder+"|";var seen=new HashSet<String>();int moved=0;
  List<Path> files;try(var all=Files.list(s.folder)){files=all.filter(p->Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&!p.getFileName().toString().startsWith(".")).sorted().toList();}
  for(Path p:files){
   String name=p.getFileName().toString();
   if(!Names.valid(name)){once(p.toString(),"Skipped "+name+" because Relay does not accept this file name");continue;}
   var a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
   long time=a.lastModifiedTime().toMillis(),size=a.size();
   if(time>System.currentTimeMillis()-settle)continue;
   String entry=mark(prefix,name,size,time);seen.add(entry);
   if(!done.contains(entry)){
    try(var in=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)){channel.put(in,s.remote+"/"+name);}
    catch(SftpException refused){
     if(!channel.isConnected()||refused.getCause() instanceof IOException)throw refused;
     once(entry+refused.id,"Relay did not accept "+name+": "+refused.getMessage());continue;
    }
    long there=channel.lstat(s.remote+"/"+name).getSize();
    if(there!=size)throw new IOException("Relay received "+there+" of "+size+" bytes of "+name);
    var after=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
    remember(entry);moved++;log("Sent "+name+" ("+size+" bytes) to "+s.remote);
    if(after.size()!=size||after.lastModifiedTime().toMillis()!=time){log(name+" changed while it was sent. The new version will be sent next");continue;}
   }
   if(s.archive==null)Files.delete(p);
   else Files.move(p,s.archive.resolve(Files.exists(s.archive.resolve(name))?System.currentTimeMillis()+"-"+name:name));
  }
  forget(seen,prefix);return moved;
 }
 int receive(Receive r)throws Exception{
  String prefix="got|"+r.remote+"|";var seen=new HashSet<String>();int moved=0;
  var entries=new ArrayList<ChannelSftp.LsEntry>(channel.ls(r.remote));
  for(var e:entries){
   String name=e.getFilename();if(!e.getAttrs().isReg()||!Names.valid(name))continue;
   long size=e.getAttrs().getSize();String entry=mark(prefix,name,size,e.getAttrs().getMTime());seen.add(entry);
   if(!done.contains(entry)){
    Path target=r.folder.resolve(name),part=r.folder.resolve(".relay-"+name+".part");
    if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){once(entry,name+" already exists in "+r.folder+", so it was not collected");continue;}
    try(var out=Files.newOutputStream(part)){channel.get(r.remote+"/"+name,out);}
    if(Files.size(part)!=size){Files.delete(part);throw new IOException("Received an incomplete copy of "+name);}
    try(var sync=FileChannel.open(part,StandardOpenOption.WRITE)){sync.force(true);}
    Files.move(part,target,StandardCopyOption.ATOMIC_MOVE);remember(entry);moved++;log("Collected "+name+" ("+size+" bytes) from "+r.remote);
   }
   try{channel.rm(r.remote+"/"+name);seen.remove(entry);}
   catch(SftpException kept){if(kept.id!=ChannelSftp.SSH_FX_PERMISSION_DENIED)throw kept;once(prefix,"Files stay in "+r.remote+" because this account cannot delete them");}
  }
  forget(seen,prefix);return moved;
 }
 public void close(){disconnect();try{guard.close();}catch(IOException ignored){}}
 public static void main(String[] args)throws Exception{
  if(args.length<1){System.err.println("Usage: relay-agent <settings file> [--once]");System.exit(2);}
  try(var agent=new RelayAgent(Path.of(args[0]))){
   boolean once=args.length>1&&args[1].equals("--once");long interval=Math.max(1,Long.parseLong(agent.settings.getProperty("interval","10").strip()))*1000;int failures=0;
   log(agent.managed?"Relay agent started. Folders come from Relay":"Relay agent started with "+agent.sends.size()+" send and "+agent.receives.size()+" receive folders");
   while(true){
    long wait=interval;
    try{agent.round();failures=0;}
    catch(Exception ex){
     agent.disconnect();failures++;agent.lastError=String.valueOf(ex.getMessage());wait=Math.min(300_000,5000L<<Math.min(6,failures-1));
     log("Could not exchange files: "+ex.getMessage()+". Trying again in "+wait/1000+" seconds");if(once)System.exit(1);
    }
    if(once)return;
    Thread.sleep(wait);
   }
  }catch(IllegalArgumentException|IllegalStateException bad){System.err.println(bad.getMessage());System.exit(2);}
 }
}
