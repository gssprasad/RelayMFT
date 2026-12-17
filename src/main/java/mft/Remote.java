package mft;
import org.apache.commons.net.ftp.*;
import java.io.*;
import java.util.*;
import static mft.Brokers.env;
import static mft.App.check;

class Remote implements AutoCloseable {
 final FTPClient ftp;
 final Map<String,String> versions=new HashMap<>();
 Remote()throws Exception{this("ftps");}
 Remote(String type)throws Exception{
  check(Brokers.configured(type));
  if(type.equals("ftps")){
   var tls=Catalog.tlsContext.get()==null?new FTPSClient(false):new FTPSClient(false,Catalog.tlsContext.get());
   tls.setEndpointCheckingEnabled(true);
   if(Catalog.tlsContext.get()==null)tls.setTrustManager(org.apache.commons.net.util.TrustManagerUtils.getDefaultTrustManager(null));
   ftp=tls;
  }else{check(type.equals("ftp"));ftp=new FTPClient();}
  ftp.setControlEncoding("UTF-8");ftp.setConnectTimeout(7000);ftp.setDefaultTimeout(10000);
  ftp.setDataTimeout(java.time.Duration.ofSeconds(20));
  try{
   ftp.connect(env(type,"HOST",""),Integer.parseInt(env(type,"PORT","21")));
   check(ftp.login(env(type,"USER",""),env(type,"PASSWORD","")));
   if(ftp instanceof FTPSClient tls){tls.execPBSZ(0);tls.execPROT("P");}ftp.enterLocalPassiveMode();
   check(ftp.setFileType(FTP.BINARY_FILE_TYPE));
   check(ftp.changeWorkingDirectory(env(type,"ROOT","/")));
  }catch(Exception e){close();throw e;}
 }
 void folder(String name)throws Exception{check(ftp.changeWorkingDirectory(name));}
 List<FileOps.Entry> list()throws Exception{
  var files=ftp.mlistDir();check(FTPReply.isPositiveCompletion(ftp.getReplyCode()));
  for(var f:files)versions.put(f.getName(),f.getSize()+"|"+(f.getTimestamp()==null?0:f.getTimestamp().getTimeInMillis()));
  return Arrays.stream(files).filter(f->f.isFile()&&FileOps.valid(f.getName())).map(f->new FileOps.Entry(f.getName(),f.getSize())).toList();
 }
 byte[] read(String name)throws Exception{
  if(!name.matches("[.]relay-[0-9a-f-]{36}"))FileOps.validate(name);byte[] b;
  try(var in=ftp.retrieveFileStream(name)){check(in!=null);b=in.readNBytes(FileOps.MAX+1);}
  check(ftp.completePendingCommand()&&b.length<=FileOps.MAX);return b;
 }
 void write(String name,byte[] bytes)throws Exception{write(name,bytes,false);}
 void write(String name,byte[] bytes,boolean replace)throws Exception{
  FileOps.validate(name);
  String temp=".relay-"+UUID.randomUUID();
  check(ftp.storeFile(temp,new ByteArrayInputStream(bytes)));
  try{
   check(FileOps.hash(bytes).equals(FileOps.hash(read(temp))));
   if(replace&&list().stream().anyMatch(f->f.name().equals(name)))check(ftp.deleteFile(name));
   check(list().stream().noneMatch(f->f.name().equalsIgnoreCase(name)));
   check(ftp.rename(temp,name));
  }catch(Exception e){ftp.deleteFile(temp);throw e;}
 }
 public void close()throws IOException{if(ftp.isConnected())ftp.disconnect();}
}
