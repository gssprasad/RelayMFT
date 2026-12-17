package mft;

import java.io.EOFException;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.nio.file.spi.FileSystemProvider;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.sshd.common.file.util.*;

/** Virtual view of one partner's granted folders. Every operation checks the grant again. */
final class PartnerFiles extends BaseFileSystem<PartnerFiles.Place> {
 static final class Place extends BasePath<Place,PartnerFiles>{
  Place(PartnerFiles fs,String root,List<String> names){super(fs,root,names);}
  @Override public Path toRealPath(LinkOption... options)throws IOException{var p=toAbsolutePath().normalize();getFileSystem().provider().checkAccess(p);return p;}
  List<String> parts(){
   var all=new ArrayList<String>();for(Path p:toAbsolutePath().normalize())if(!p.toString().isEmpty())all.add(p.toString());return all;
  }
 }
 record Person(String name) implements GroupPrincipal{public String getName(){return name;}@Override public String toString(){return name;}}
 record Grant(String alias,String location,String rights){
  boolean read(){return Set.of("DOWNLOAD","BOTH","FULL").contains(rights);}
  boolean write(){return Set.of("UPLOAD","BOTH","FULL").contains(rights);}
  boolean full(){return rights.equals("FULL");}
 }
 record Sent(String flow,long size,FileTime time,String digest){}
 record Spot(Grant grant,Path dir,String path,String name){
  Path real(){return name==null?dir:dir.resolve(name);}
  boolean top(){return path.isEmpty();}
 }
 final Gateway gateway;
 final Engine engine;
 final Accounts accounts;
 final String user;
 final long limit;
 final Agents agents;
 final boolean joining;
 final Map<String,Sent> sent=new ConcurrentHashMap<>();
 final Set<Upload> open=ConcurrentHashMap.newKeySet();
 volatile boolean closed;
 PartnerFiles(Gateway gateway,Accounts accounts,String user,long limit,Agents agents,boolean joining){super(new Provider());this.agents=agents;this.joining=joining;this.gateway=gateway;engine=gateway.files.engine;this.accounts=accounts;this.user=user;this.limit=limit;}
 @Override protected Place create(String root,List<String> names){return new Place(this,root,names);}
 @Override public Place getDefaultDir(){return create("/",List.of());}
 @Override public void close(){closed=true;for(var upload:open)try{upload.close();}catch(IOException ignored){}}
 @Override public boolean isOpen(){return !closed;}
 @Override public Set<String> supportedFileAttributeViews(){return Set.of("basic","posix","owner");}
 @Override public UserPrincipalLookupService getUserPrincipalLookupService(){throw new UnsupportedOperationException();}
 List<Grant> grants()throws IOException{
  if(closed||accounts.partner(user)==null)throw new AccessDeniedException(user);
  if(joining)return List.of();
  return engine.db.query("select virtual_name,location,permission from mounts where account_name=? and location like 'file:%' order by virtual_name",(rs,n)->new Grant(rs.getString(1),rs.getString(2),rs.getString(3)),user);
 }
 Spot find(Place place)throws IOException{
  var parts=place.parts();
  if(parts.isEmpty())return null;
  var grant=grants().stream().filter(g->g.alias.equals(parts.getFirst())).findFirst().orElseThrow(()->new NoSuchFileException(place.toString()));
  Path dir;try{dir=engine.folder(grant.location);}catch(IOException ex){throw ex;}catch(Exception ex){throw new IOException(ex);}
  if(parts.size()==1)return new Spot(grant,dir,"",null);
  if(parts.size()>13)throw new AccessDeniedException(place.toString());
  for(String part:parts.subList(1,parts.size()))if(!FileOps.valid(part))throw new InvalidPathException(part,"This name is not allowed");
  for(String part:parts.subList(1,parts.size()-1)){dir=dir.resolve(part);if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new NoSuchFileException(place.toString());}
  return new Spot(grant,dir,String.join("/",parts.subList(1,parts.size()-1)),parts.getLast());
 }
 String desk(Place place)throws IOException{
  if(agents==null)return null;
  var parts=place.parts();
  if(parts.size()!=2||!parts.getFirst().equals(Agents.DESK))return null;
  if(closed||accounts.partner(user)==null)throw new AccessDeniedException(user);
  return parts.getLast();
 }
 /** Small control file between an agent and Relay. Nothing is stored on disk. */
 final class Note implements SeekableByteChannel{
  static final int MOST=16_384;
  final String file;final boolean writes;byte[] data;int at;boolean complete,ended;
  Note(String file,byte[] data,boolean writes){this.file=file;this.data=data;this.writes=writes;}
  public int read(ByteBuffer to){if(writes)throw new NonReadableChannelException();if(at>=data.length)return -1;int n=Math.min(to.remaining(),data.length-at);to.put(data,at,n);at+=n;return n;}
  public int write(ByteBuffer from)throws IOException{
   if(!writes)throw new NonWritableChannelException();
   int n=from.remaining();if((long)at+n>MOST)throw new FileSystemException(file,null,"Too large");
   if(at+n>data.length)data=Arrays.copyOf(data,at+n);
   from.get(data,at,n);at+=n;return n;
  }
  public long position(){return at;}
  public SeekableByteChannel position(long to)throws IOException{if(to<0||to>MOST)throw new FileSystemException(file,null,"Too large");at=(int)to;return this;}
  public long size(){return data.length;}
  public SeekableByteChannel truncate(long size){if(size<data.length)data=Arrays.copyOf(data,(int)size);at=Math.min(at,data.length);return this;}
  public boolean isOpen(){return !ended;}
  public synchronized void close()throws IOException{
   if(ended)return;
   ended=true;if(!writes||!complete)return;
   try{agents.write(user,file,data,joining);}catch(RuntimeException ex){throw new IOException(ex.getMessage());}
  }
 }
 static void allow(boolean ok,Place place)throws IOException{if(!ok)throw new AccessDeniedException(place.toString());}
 void record(String action,Spot spot,String item,String digest){
  engine.db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,?,?,?)",System.currentTimeMillis(),user,action,Gateway.shown(spot.grant.location,spot.path),item,digest);
 }
 final class Upload implements SeekableByteChannel{
  final Spot spot;final Place place;final Path temp;final FileChannel out;final String flow;final MessageDigest md;
  long hashed;boolean complete,ended;
  Upload(Spot spot,Place place)throws IOException{
   this.spot=spot;this.place=place;
   if(Files.exists(spot.real(),LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(place.toString());
   try{md=MessageDigest.getInstance("SHA-256");}catch(java.security.NoSuchAlgorithmException ex){throw new IOException(ex);}
   temp=Files.createTempFile(spot.dir,".upload-",".tmp");out=FileChannel.open(temp,StandardOpenOption.READ,StandardOpenOption.WRITE);
   flow=gateway.received(user,spot.name,spot.grant.location,spot.grant.alias,spot.path,"SFTP upload started by "+user);open.add(this);
  }
  public int write(ByteBuffer data)throws IOException{
   long at=out.position();int n=data.remaining();
   if(at+n>limit)throw new FileSystemException(place.toString(),null,"The file is larger than this server accepts");
   if(at==hashed){md.update(data.duplicate());hashed+=n;}else hashed=-1;
   int done=0;while(data.hasRemaining())done+=out.write(data);return done;
  }
  public int read(ByteBuffer data)throws IOException{return out.read(data);}
  public long position()throws IOException{return out.position();}
  public SeekableByteChannel position(long at)throws IOException{out.position(at);return this;}
  public long size()throws IOException{return out.size();}
  public SeekableByteChannel truncate(long size)throws IOException{out.truncate(size);hashed=-1;return this;}
  public boolean isOpen(){return out.isOpen();}
  public synchronized void close()throws IOException{
   if(ended)return;
   ended=true;open.remove(this);
   try{
    if(!complete)throw new EOFException("Connection closed");
    long size=out.size();out.force(true);out.close();
    if(hashed!=size)try(var in=Files.newInputStream(temp)){md.reset();byte[] block=new byte[65536];for(int n;(n=in.read(block))>0;)md.update(block,0,n);}
    String digest=HexFormat.of().formatHex(md.digest());
    var grant=find(place).grant;allow(grant.write(),place);
    synchronized(FileOps.lock(grant.location,spot.name)){Files.createLink(spot.real(),temp);}
    sent.put(place.toAbsolutePath().normalize().toString(),new Sent(flow,size,FileTime.fromMillis(System.currentTimeMillis()),digest));
    record("Upload",spot,spot.name,digest);gateway.verified(flow,spot.name,spot.grant.location,spot.top(),digest);
   }catch(IOException|RuntimeException ex){
    gateway.rejected(flow,ex);if(complete)throw ex;
   }finally{out.close();Files.deleteIfExists(temp);}
  }
 }
 final class Download implements SeekableByteChannel{
  final Spot spot;final FileChannel in;final MessageDigest md;long hashed;boolean ended;
  Download(Spot spot)throws IOException{
   this.spot=spot;
   if(!Files.isRegularFile(spot.real(),LinkOption.NOFOLLOW_LINKS))throw new NoSuchFileException(spot.name);
   try{md=MessageDigest.getInstance("SHA-256");}catch(java.security.NoSuchAlgorithmException ex){throw new IOException(ex);}
   in=FileChannel.open(spot.real(),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
  }
  public int read(ByteBuffer data)throws IOException{
   long at=in.position();int from=data.position(),n=in.read(data);
   if(n>0&&at==hashed){var copy=data.duplicate();copy.position(from).limit(from+n);md.update(copy);hashed+=n;}
   return n;
  }
  public int write(ByteBuffer data){throw new NonWritableChannelException();}
  public long position()throws IOException{return in.position();}
  public SeekableByteChannel position(long at)throws IOException{in.position(at);return this;}
  public long size()throws IOException{return in.size();}
  public SeekableByteChannel truncate(long size){throw new NonWritableChannelException();}
  public boolean isOpen(){return in.isOpen();}
  public synchronized void close()throws IOException{
   if(ended)return;
   ended=true;boolean whole=hashed==in.size();in.close();
   record(whole?"Download":"Partial download",spot,spot.name,whole?HexFormat.of().formatHex(md.digest()):"");
  }
 }
 record Facts(long size,FileTime time,boolean dir,String user,boolean writable) implements PosixFileAttributes{
  public FileTime lastModifiedTime(){return time;}public FileTime lastAccessTime(){return time;}public FileTime creationTime(){return time;}
  public boolean isRegularFile(){return !dir;}public boolean isDirectory(){return dir;}public boolean isSymbolicLink(){return false;}public boolean isOther(){return false;}
  public Object fileKey(){return null;}
  public Set<PosixFilePermission> permissions(){return PosixFilePermissions.fromString(dir?writable?"rwx------":"r-x------":writable?"rw-------":"r--------");}
  public GroupPrincipal group(){return new Person("relay");}
  public UserPrincipal owner(){return new Person(user);}
 }
 Facts facts(Place place)throws IOException{
  String desk=desk(place);
  if(desk!=null)return new Facts(joining?0:agents.read(user,desk).length,FileTime.fromMillis(0),false,user,false);
  var spot=find(place);
  if(spot==null)return new Facts(0,FileTime.fromMillis(0),true,user,false);
  if(spot.name==null)return new Facts(0,Files.getLastModifiedTime(spot.dir),true,user,spot.grant.write());
  var own=sent.get(place.toAbsolutePath().normalize().toString());
  Path real=spot.real();
  if(!spot.grant.read()||Files.notExists(real,LinkOption.NOFOLLOW_LINKS)){
   if(own==null)throw new NoSuchFileException(place.toString());
   return new Facts(own.size,own.time,false,user,false);
  }
  var a=Files.readAttributes(real,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
  if(!a.isDirectory()&&!a.isRegularFile())throw new NoSuchFileException(place.toString());
  return new Facts(a.isDirectory()?0:a.size(),a.lastModifiedTime(),a.isDirectory(),user,spot.grant.full());
 }
 SeekableByteChannel channel(Place place,Set<? extends OpenOption> options)throws IOException{
  String desk=desk(place);
  if(desk!=null)return options.contains(StandardOpenOption.WRITE)?new Note(desk,new byte[0],true):new Note(desk,joining?new byte[0]:agents.read(user,desk),false);
  var spot=find(place);allow(spot!=null&&spot.name!=null,place);
  if(options.contains(StandardOpenOption.WRITE)||options.contains(StandardOpenOption.APPEND)){
   allow(spot.grant.write()&&(options.contains(StandardOpenOption.CREATE)||options.contains(StandardOpenOption.CREATE_NEW)),place);
   return new Upload(spot,place);
  }
  allow(spot.grant.read(),place);return new Download(spot);
 }
 static final class Provider extends FileSystemProvider{
  static Place at(Path p){return (Place)p;}
  static PartnerFiles fs(Path p){return at(p).getFileSystem();}
  public String getScheme(){return "relay";}
  public FileSystem newFileSystem(URI uri,Map<String,?> env){throw new UnsupportedOperationException();}
  public FileSystem getFileSystem(URI uri){throw new UnsupportedOperationException();}
  public Path getPath(URI uri){throw new UnsupportedOperationException();}
  public FileStore getFileStore(Path p){throw new UnsupportedOperationException();}
  public SeekableByteChannel newByteChannel(Path p,Set<? extends OpenOption> options,FileAttribute<?>... attrs)throws IOException{return fs(p).channel(at(p),options);}
  public DirectoryStream<Path> newDirectoryStream(Path dir,DirectoryStream.Filter<? super Path> filter)throws IOException{
   var fs=fs(dir);var spot=fs.find(at(dir));var found=new ArrayList<Path>();
   if(spot==null)for(var g:fs.grants())found.add(dir.resolve(g.alias));
   else{
    if(!Files.isDirectory(spot.real(),LinkOption.NOFOLLOW_LINKS))throw new NotDirectoryException(dir.toString());
    if(spot.grant.read())try(var all=Files.newDirectoryStream(spot.real())){
     for(Path p:all){String name=p.getFileName().toString();if(FileOps.valid(name)&&(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)||Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)))found.add(dir.resolve(name));}
    }
   }
   return new DirectoryStream<>(){public Iterator<Path> iterator(){return found.iterator();}public void close(){}};
  }
  public void createDirectory(Path dir,FileAttribute<?>... attrs)throws IOException{
   var spot=fs(dir).find(at(dir));allow(spot!=null&&spot.name!=null&&spot.grant.full(),at(dir));
   Files.createDirectory(spot.real());fs(dir).record("Create folder",spot,spot.name,"");
  }
  public void delete(Path p)throws IOException{
   var spot=fs(p).find(at(p));allow(spot!=null&&spot.name!=null&&spot.grant.full(),at(p));
   synchronized(FileOps.lock(spot.grant.location,spot.name)){
    if(!Files.isDirectory(spot.real(),LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(spot.real(),LinkOption.NOFOLLOW_LINKS))throw new NoSuchFileException(p.toString());
    Files.delete(spot.real());
   }
   fs(p).sent.remove(p.toAbsolutePath().normalize().toString());fs(p).record("Delete",spot,spot.name,"");
  }
  public void copy(Path a,Path b,CopyOption... options)throws IOException{throw new AccessDeniedException(a.toString());}
  public void createLink(Path a,Path b)throws IOException{throw new AccessDeniedException(a.toString());}
  public void createSymbolicLink(Path a,Path b,FileAttribute<?>... attrs)throws IOException{throw new AccessDeniedException(a.toString());}
  public Path readSymbolicLink(Path p)throws IOException{throw new NotLinkException(p.toString());}
  public void move(Path a,Path b,CopyOption... options)throws IOException{
   var fs=fs(a);var from=fs.find(at(a));var to=fs.find(at(b));
   String key=a.toAbsolutePath().normalize().toString();var own=fs.sent.get(key);
   allow(from!=null&&from.name!=null&&to!=null&&to.name!=null&&from.grant.equals(to.grant)&&(from.grant.full()||own!=null&&from.grant.write()&&from.dir.equals(to.dir)),at(a));
   synchronized(FileOps.lock(to.grant.location,to.name)){
    if(Files.exists(to.real(),LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(b.toString());
    if(!Files.isDirectory(from.real(),LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(from.real(),LinkOption.NOFOLLOW_LINKS))throw new NoSuchFileException(a.toString());
    Files.move(from.real(),to.real());
   }
   fs.record("Rename",from,from.name+" → "+(to.path.equals(from.path)?"":to.path+"/")+to.name,"");
   if(own!=null){fs.sent.remove(key);fs.sent.put(b.toAbsolutePath().normalize().toString(),own);fs.gateway.verified(own.flow,to.name,to.grant.location,to.top(),own.digest);}
  }
  public boolean isSameFile(Path a,Path b){return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());}
  public boolean isHidden(Path p){return false;}
  public void checkAccess(Path p,AccessMode... modes)throws IOException{fs(p).facts(at(p));}
  @SuppressWarnings("unchecked") public <A extends BasicFileAttributes> A readAttributes(Path p,Class<A> type,LinkOption... options)throws IOException{
   if(!type.isAssignableFrom(Facts.class))throw new UnsupportedOperationException();return (A)fs(p).facts(at(p));
  }
  public Map<String,Object> readAttributes(Path p,String names,LinkOption... options)throws IOException{
   var f=fs(p).facts(at(p));var all=new HashMap<String,Object>();
   all.put("size",f.size());all.put("lastModifiedTime",f.time());all.put("lastAccessTime",f.time());all.put("creationTime",f.time());
   all.put("isRegularFile",!f.dir());all.put("isDirectory",f.dir());all.put("isSymbolicLink",false);all.put("isOther",false);all.put("permissions",f.permissions());all.put("owner",f.owner());all.put("group",f.group());
   String wanted=names.substring(names.indexOf(':')+1);
   if(!wanted.equals("*"))all.keySet().retainAll(Set.of(wanted.split(",")));
   return all;
  }
  @SuppressWarnings("unchecked") public <V extends FileAttributeView> V getFileAttributeView(Path p,Class<V> type,LinkOption... options){
   if(!type.isAssignableFrom(PosixFileAttributeView.class))return null;
   return (V)new PosixFileAttributeView(){
    public String name(){return "posix";}
    public PosixFileAttributes readAttributes()throws IOException{return fs(p).facts(at(p));}
    public void setTimes(FileTime a,FileTime b,FileTime c){}
    public void setPermissions(Set<PosixFilePermission> value){}
    public void setGroup(GroupPrincipal value){}
    public UserPrincipal getOwner()throws IOException{return readAttributes().owner();}
    public void setOwner(UserPrincipal value){}
   };
  }
  public void setAttribute(Path p,String name,Object value,LinkOption... options){}
 }
}
