package mft;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static mft.App.check;

/** One dedicated directory per endpoint. Never follow a transfer entry symlink. */
final class StreamFolder implements AutoCloseable {
 private final Path dir;
 private Session session;
 private ChannelSftp channel;
 private Remote ftp;
 static String setting(String key){return Brokers.env("sftp",key,null);}
 static boolean configured(){
  return setting("HOST")!=null&&setting("USER")!=null&&(setting("KNOWN_HOSTS")!=null||setting("HOST_KEYS")!=null)&&
    (setting("PASSWORD")!=null||setting("KEY_FILE")!=null||setting("PRIVATE_KEY")!=null);
 }
 StreamFolder(Engine engine,String endpoint)throws Exception{
  if(endpoint.startsWith("file:")){dir=engine.folder(endpoint);return;}
  dir=null;
  if(endpoint.matches("ftps?:.*")){
   var place=engine.catalog.resolve(endpoint);
   try(var scope=place.open()){ftp=new Remote(place.protocol());ftp.folder(place.address());return;}catch(Exception ex){close();throw ex;}
  }
  var binding=engine==null?null:engine.catalog.resolve(endpoint);
  try(var scope=binding==null?null:binding.open()){
   if(binding!=null)endpoint=binding.physical();
   check(configured()&&endpoint.startsWith("sftp:"));
   var ssh=new JSch();
   if(setting("HOST_KEYS")!=null)ssh.setKnownHosts(new ByteArrayInputStream((setting("HOST_KEYS")+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
   else ssh.setKnownHosts(setting("KNOWN_HOSTS"));
   boolean key=setting("KEY_FILE")!=null||setting("PRIVATE_KEY")!=null;
   if(setting("PRIVATE_KEY")!=null)ssh.addIdentity("relay",(setting("PRIVATE_KEY")+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),null,setting("KEY_PASSPHRASE")==null?null:setting("KEY_PASSPHRASE").getBytes(java.nio.charset.StandardCharsets.UTF_8));
   else if(key)ssh.addIdentity(setting("KEY_FILE"),setting("KEY_PASSPHRASE"));
   session=ssh.getSession(setting("USER"),setting("HOST"),Integer.parseInt(Brokers.env("sftp","PORT","22")));
   session.setConfig("StrictHostKeyChecking","yes");
   session.setConfig("PreferredAuthentications",key?"publickey":"password");
   if(!key)session.setPassword(setting("PASSWORD"));
   session.setTimeout(30000);
   session.connect(10000);
   channel=(ChannelSftp)session.openChannel("sftp");
   channel.connect(10000);
   String folder=endpoint.substring(5);
   if(!folder.isEmpty()){
    if(folder.startsWith("/"))channel.cd("/");
    for(String part:folder.split("/"))if(!part.isEmpty()){check(channel.lstat(part).isDir());channel.cd(part);}
   }
  }catch(Exception ex){close();throw ex;}
 }
 public void close(){
  if(channel!=null)channel.disconnect();
  if(session!=null)session.disconnect();
  if(ftp!=null)try{ftp.close();}catch(IOException ignored){}
 }
 record Info(long size,long modified,String generation){}
 record Local(Path file){
  InputStream read(long offset)throws IOException{return java.nio.channels.Channels.newInputStream(Files.newByteChannel(file,StandardOpenOption.READ).position(offset));}
 }
 Path local(String name)throws IOException{return name.indexOf('/')<0?dir.resolve(name):FileOps.inside(dir,name,false);}
 Info info(String name)throws Exception{
  if(dir!=null){
   Path path=local(name);
   if(Files.notExists(path,LinkOption.NOFOLLOW_LINKS))return null;
   return new Info(Files.size(path),Files.getLastModifiedTime(path).toMillis(),TransferWorker.generation(path));
  }
  if(ftp!=null){
   var f=ftp.ftp.mlistFile(name);
   if(f==null){int reply=ftp.ftp.getReplyCode();if(reply==550||reply==250)return null;throw new IOException("FTP listing failed with code "+reply);}
   if(!f.isFile())throw new AccessDeniedException(name);
   long time=f.getTimestamp()==null?0:f.getTimestamp().getTimeInMillis();return new Info(f.getSize(),time,f.getSize()+"|"+time);
  }
  try{
   var a=channel.lstat(name);
   if(!a.isReg())throw new AccessDeniedException(name);
   return new Info(a.getSize(),a.getMTime()*1000L,a.getSize()+"|"+a.getMTime());
  }catch(SftpException ex){if(ex.id==ChannelSftp.SSH_FX_NO_SUCH_FILE)return null;throw ex;}
 }
 private void walk(String path,int depth,List<String> found)throws Exception{
  var folders=new ArrayList<String>();
  channel.ls(path.isEmpty()?".":path,entry->{
   String name=path.isEmpty()?entry.getFilename():path+"/"+entry.getFilename();
   if(FileOps.valid(entry.getFilename())&&name.length()<=200){if(entry.getAttrs().isReg())found.add(name);else if(entry.getAttrs().isDir()&&depth<FileOps.DEPTH-1)folders.add(name);}
   return found.size()>=100_000?ChannelSftp.LsEntrySelector.BREAK:ChannelSftp.LsEntrySelector.CONTINUE;
  });
  for(String folder:folders)walk(folder,depth+1,found);
 }
 List<String> names(boolean deep)throws Exception{
  if(!deep)return names();
  if(dir!=null)try(var all=Files.walk(dir,FileOps.DEPTH)){
   return all.filter(p->Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)).map(p->dir.relativize(p).toString()).filter(n->n.length()<=200&&FileOps.validPath(n)).toList();
  }
  check(channel!=null);var found=new ArrayList<String>();walk("",0,found);return found;
 }
 private void parents(String name)throws Exception{
  for(int at=name.indexOf('/');at>0;at=name.indexOf('/',at+1)){
   String folder=name.substring(0,at);
   try{if(!channel.lstat(folder).isDir())throw new AccessDeniedException(name);}
   catch(SftpException missing){
    if(missing.id!=ChannelSftp.SSH_FX_NO_SUCH_FILE)throw missing;
    try{channel.mkdir(folder);}catch(SftpException raced){if(!channel.lstat(folder).isDir())throw raced;}
   }
  }
 }
 List<String> names()throws Exception{
  if(dir!=null)try(var paths=Files.list(dir)){
   return paths.filter(p->Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)).map(p->p.getFileName().toString()).filter(FileOps::valid).toList();
  }
  if(ftp!=null)return ftp.list().stream().map(FileOps.Entry::name).toList();
  var names=new ArrayList<String>();
  channel.ls(".",entry->{
   if(entry.getAttrs().isReg()&&FileOps.valid(entry.getFilename()))names.add(entry.getFilename());
   return ChannelSftp.LsEntrySelector.CONTINUE;
  });
  return names;
 }
 InputStream read(String name,long offset)throws Exception{
  if(ftp!=null){
   ftp.ftp.setRestartOffset(offset);var in=ftp.ftp.retrieveFileStream(name);
   if(in==null)throw new IOException("FTP download refused with code "+ftp.ftp.getReplyCode());
   return new FilterInputStream(in){boolean done;@Override public void close()throws IOException{if(done)return;done=true;super.close();ftp.ftp.completePendingCommand();}};
  }
  if(dir==null)return channel.get(name,null,offset);
  var file=Files.newByteChannel(local(name),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
  return java.nio.channels.Channels.newInputStream(file.position(offset));
 }
 byte[] bounded(String name)throws Exception{
  try(var stream=read(name,0)){
   byte[] value=stream.readNBytes(FileOps.MAX+PayloadKeys.OVERHEAD+1);
   check(value.length<=FileOps.MAX+PayloadKeys.OVERHEAD);return value;
  }
 }
 OutputStream append(String name)throws Exception{
  if(ftp!=null){
   var out=ftp.ftp.appendFileStream(name);
   if(out==null)throw new IOException("FTP upload refused with code "+ftp.ftp.getReplyCode());
   return new FilterOutputStream(out){
    boolean done;
    @Override public void write(byte[] data,int from,int size)throws IOException{out.write(data,from,size);}
    @Override public void close()throws IOException{if(done)return;done=true;super.close();if(!ftp.ftp.completePendingCommand())throw new IOException("FTP upload failed with code "+ftp.ftp.getReplyCode());}
   };
  }
  if(dir==null)return channel.put(name,ChannelSftp.APPEND);
  return Files.newOutputStream(local(name),StandardOpenOption.CREATE,StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS);
 }
 void publish(String temp,String target,boolean replace)throws Exception{
  if(dir!=null){
   if(replace)Files.move(local(temp),FileOps.inside(dir,target,true),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
   else Files.createLink(FileOps.inside(dir,target,true),local(temp));
   return;
  }
  if(ftp!=null){
   if(info(target)!=null){if(!replace)throw new FileAlreadyExistsException(target);if(!ftp.ftp.deleteFile(target))throw new IOException("FTP could not replace the existing file");}
   if(!ftp.ftp.rename(temp,target))throw new IOException("FTP rename failed with code "+ftp.ftp.getReplyCode());
   return;
  }
  parents(target);
  if(!replace)try{channel.hardlink(channel.pwd()+"/"+temp,channel.pwd()+"/"+target);return;}
  catch(SftpException ex){if(ex.id!=ChannelSftp.SSH_FX_OP_UNSUPPORTED)throw ex;if(info(target)!=null)throw new FileAlreadyExistsException(target);}
  try{channel.rename(temp,target);}
  catch(SftpException ex){if(!replace||info(target)==null)throw ex;channel.rm(target);channel.rename(temp,target);}
 }
 void remove(String name)throws Exception{
  if(ftp!=null){if(!ftp.ftp.deleteFile(name))throw new IOException("FTP delete failed with code "+ftp.ftp.getReplyCode());}
  else if(dir==null)channel.rm(name);else Files.delete(local(name));
 }
}
