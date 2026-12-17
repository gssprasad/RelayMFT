package mft;

import com.ibm.mq.jakarta.jms.MQConnectionFactory;
import com.ibm.msg.client.jakarta.wmq.WMQConstants;
import org.apache.qpid.jms.JmsConnectionFactory;
import com.rabbitmq.client.AMQP;
import jakarta.jms.*;
import java.util.*;
import java.util.function.BiConsumer;
import org.springframework.web.bind.annotation.*;
import static mft.App.check;

@RestController
class Brokers {
 static final List<String> kinds=List.of("rabbit","active","ibm","ftps","sftp");
 static String env(String type,String key,String fallback){
  if(Catalog.context.get()!=null)return Catalog.context.get().getOrDefault(key,fallback);
  String s=System.getenv(type.toUpperCase(Locale.ROOT)+"_"+key);
  return s==null||s.isBlank()?fallback:s;
 }
 static boolean tls(String t){return !"false".equalsIgnoreCase(env(t,"TLS","true"));}
 static boolean configured(String t){
  if(t.equals("sftp"))return StreamFolder.configured();
  return (kinds.contains(t)||t.equals("ftp"))&&env(t,"HOST",null)!=null&&env(t,"USER",null)!=null&&(env(t,"PASSWORD",null)!=null||t.equals("ibm")&&env(t,"IDENTITY_ID",null)!=null)
   &&(!t.equals("ibm")||(env(t,"CHANNEL",null)!=null&&env(t,"MANAGER",null)!=null&&(!tls(t)||env(t,"PEER",null)!=null)));
 }
 @GetMapping("/api/connections") Object connections(){
  return kinds.stream().map(t->Map.of("type",t,"configured",configured(t),"tls",t.equals("sftp")||t.equals("ftps")||tls(t))).toList();
 }
 @PostMapping("/api/connections/{t}") Object test(@PathVariable String t){
  check(configured(t));
  try{
   if(t.equals("sftp")){try(var client=new StreamFolder(null,"sftp:")){}}
   else if(t.equals("ftps")){try(var client=new Remote()){}}
   else if(t.equals("rabbit")){try(var c=rabbit();var channel=c.createChannel()){}}
   else try(var c=jms(t)){c.start();}
   return Map.of("ok",true);
  }catch(Exception e){return Map.of("ok",false);}
 }
 static com.rabbitmq.client.Connection rabbit() throws Exception{
  var f=new com.rabbitmq.client.ConnectionFactory();
  f.setHost(env("rabbit","HOST","")); f.setVirtualHost(env("rabbit","VHOST","/"));
  f.setUsername(env("rabbit","USER","")); f.setPassword(env("rabbit","PASSWORD",""));
  f.setAutomaticRecoveryEnabled(false);f.setConnectionTimeout(6000);f.setHandshakeTimeout(6000);
  if(tls("rabbit")){f.useSslProtocol(Catalog.tlsContext.get()==null?javax.net.ssl.SSLContext.getDefault():Catalog.tlsContext.get());f.enableHostnameVerification();}
  f.setPort(Integer.parseInt(env("rabbit","PORT",tls("rabbit")?"5671":"5672")));
  return f.newConnection();
 }
 static Connection jms(String t)throws Exception{
  String host=env(t,"HOST","");boolean secure=tls(t);
  int port=Integer.parseInt(env(t,"PORT",t.equals("ibm")?"1414":secure?"5671":"5672"));
  ConnectionFactory factory;
  if(t.equals("ibm")){
   var f=new MQConnectionFactory();f.setTransportType(WMQConstants.WMQ_CM_CLIENT);
   if(host.contains(",")||host.contains("("))f.setConnectionNameList(names(host,port));else{f.setHostName(host);f.setPort(port);}
   f.setQueueManager(env(t,"MANAGER",""));f.setChannel(env(t,"CHANNEL",""));
   if(secure){if(Catalog.tlsContext.get()!=null)f.setSSLSocketFactory(Catalog.tlsContext.get().getSocketFactory());f.setSSLCipherSuite(env(t,"CIPHER","TLS_AES_128_GCM_SHA256"));f.setSSLPeerName(env(t,"PEER",""));}
   factory=f;
  }else{var qpid=new JmsConnectionFactory((secure?"amqps":"amqp")+"://"+host+":"+port+"?jms.connectTimeout=6000&jms.requestTimeout=10000");
   if(secure&&Catalog.tlsContext.get()!=null)qpid.setSslContext(Catalog.tlsContext.get());factory=qpid;
  }
  return factory.createConnection(env(t,"USER",""),env(t,"PASSWORD",t.equals("ibm")?null:""));
 }
 static String names(String hosts,int port){
  return Arrays.stream(hosts.split(",")).map(String::trim).map(x->x.contains("(")?x:x+"("+port+")").collect(java.util.stream.Collectors.joining(","));
 }
 record Format(boolean plain,boolean text,boolean grouped,boolean mft){static final Format DEFAULT=new Format(false,false,false,false);}
 record Group(String id,int seq,boolean last){}
 static String partName(String item,int n){
  int dot=item.lastIndexOf('.');
  String ext=dot>0&&item.length()-dot<=32?item.substring(dot):"";
  String base=item.substring(0,item.length()-ext.length());
  return base.substring(0,Math.min(base.length(),190-ext.length()))+String.format("-%06d",n)+ext;
 }
 static String groupId(){return "ID:"+(UUID.randomUUID().toString()+UUID.randomUUID()).replace("-","").substring(0,48).toUpperCase(Locale.ROOT);}
 static String filename(Object value){
  String s=value==null?"message-"+UUID.randomUUID()+".bin":value.toString();
  FileOps.validate(s);return s;
 }
 static void send(String dest,String item,byte[] bytes)throws Exception{send(dest,item,bytes,UUID.randomUUID().toString());}
 static void send(String dest,String item,byte[] bytes,String trace)throws Exception{send(dest,item,bytes,trace,()->{});}
 static void send(String dest,String item,byte[] bytes,String trace,Runnable beforePublish)throws Exception{send(dest,item,List.of(bytes),trace,Format.DEFAULT,beforePublish);}
 static void send(String dest,String item,List<byte[]> parts,String trace,Format format,Runnable beforePublish)throws Exception{
  String group=format.grouped()?groupId():null;
  String[] p=dest.split(":",2);String t=p[0];check(configured(t));
  var pool=links.get();var key=Arrays.<Object>asList(t,Catalog.context.get());
  Link link=pool==null?null:pool.remove(key);
  if(link!=null&&!link.usable()){link.close();link=null;}
  if(link==null)link=new Link(t);
  boolean healthy=false;
  try{
   if(t.equals("rabbit")){
    var ch=link.channel;var returned=link.returned;returned.set(false);
    if(link.known.add(p[1]))declared(ch,p[1]);
    beforePublish.run();
    for(int n=1;n<=parts.size();n++){
     Map<String,Object> headers=group==null?Map.of("MftFilename",item):Map.of("MftFilename",partName(item,n),"MftOriginal",item,"JMSXGroupID",group,"JMSXGroupSeq",n,"MftLast",n==parts.size());
     var props=new AMQP.BasicProperties.Builder().messageId(group==null?trace:trace+"-"+n).deliveryMode(2).headers(headers);
     if(group!=null)props.correlationId(trace);
     if(format.text())props.contentType("text/plain").contentEncoding("UTF-8");
     ch.basicPublish("",p[1],true,props.build(),parts.get(n-1));
    }
    ch.waitForConfirmsOrDie(parts.size()==1?10000:60000);check(!returned.get());
   }else{var s=link.session;try(var out=s.createProducer(target(s,t,p[1],format.plain()))){
   beforePublish.run();
   for(int n=1;n<=parts.size();n++){
    Message m;
    if(format.text())m=s.createTextMessage(new String(parts.get(n-1),java.nio.charset.StandardCharsets.UTF_8));
    else{var body=s.createBytesMessage();body.writeBytes(parts.get(n-1));m=body;}
    m.setJMSCorrelationID(trace);m.setStringProperty("MftFilename",group==null?item:partName(item,n));
    if(group!=null){
     m.setStringProperty("MftOriginal",item);m.setStringProperty("JMSXGroupID",group);m.setIntProperty("JMSXGroupSeq",n);m.setBooleanProperty("MftLast",n==parts.size());
     if(t.equals("ibm")&&n==parts.size())m.setBooleanProperty("JMS_IBM_Last_Msg_In_Group",true);
    }
    if(format.mft()){
     m.setStringProperty("WMQFTETransferId",trace);m.setStringProperty("WMQFTETransferMode",format.text()?"text":"binary");m.setStringProperty("WMQFTEFileName",item);
     m.setStringProperty("WMQFTEFileSize",Long.toString(parts.stream().mapToLong(x->x.length).sum()));m.setStringProperty("WMQFTEFileIndex","0");m.setStringProperty("WMQFTESourceAgent","RELAY");
    }
    out.send(m);
   }
   s.commit();
   }}
   healthy=true;
  }finally{if(pool!=null&&healthy)pool.put(key,link);else link.close();}
 }
 static final ThreadLocal<Map<Object,Link>> links=new ThreadLocal<>();
 interface Reuse extends AutoCloseable{void close();}
 static Reuse reuse(){
  if(links.get()!=null)return ()->{};
  links.set(new HashMap<>());
  return ()->{var open=links.get();links.remove();open.values().forEach(Link::close);};
 }
 static final class Link {
  com.rabbitmq.client.Connection rabbit;com.rabbitmq.client.Channel channel;Connection jms;Session session;
  final java.util.concurrent.atomic.AtomicBoolean returned=new java.util.concurrent.atomic.AtomicBoolean();
  final Set<String> known=new HashSet<>();
  Link(String type)throws Exception{
   try{
    if(type.equals("rabbit")){rabbit=rabbit();channel=rabbit.createChannel();channel.confirmSelect();channel.addReturnListener(r->returned.set(true));}
    else{jms=jms(type);session=jms.createSession(true,Session.SESSION_TRANSACTED);}
   }catch(Exception ex){close();throw ex;}
  }
  boolean usable(){return channel==null||channel.isOpen();}
  void close(){
   for(AutoCloseable part:new AutoCloseable[]{channel,rabbit,session,jms})if(part!=null)try{part.close();}catch(Exception ignored){}
  }
 }
 static jakarta.jms.Queue target(Session s,String type,String name,boolean plain)throws JMSException{
  var queue=s.createQueue(name);
  if(plain&&type.equals("ibm"))((com.ibm.mq.jakarta.jms.MQDestination)queue).setTargetClient(WMQConstants.WMQ_CLIENT_NONJMS_MQ);
  return queue;
 }
 static void declared(com.rabbitmq.client.Channel ch,String queue)throws java.io.IOException{
  try{ch.queueDeclarePassive(queue);}catch(java.io.IOException ex){
   if(ex.getCause() instanceof com.rabbitmq.client.ShutdownSignalException signal&&signal.getReason() instanceof com.rabbitmq.client.AMQP.Channel.Close reason&&reason.getReplyCode()==404)
    throw new MissingQueue();
   throw ex;
  }
 }
 static final class MissingQueue extends java.io.IOException {}
 interface Invalid {void quarantine(byte[] body,String reason)throws Exception;}
 static boolean malformed(Object name,int size,int limit,String identity){
  return (name!=null&&!FileOps.valid(name.toString()))||size>limit||(identity!=null&&identity.length()>512);
 }
 interface Receiver{void receive(String name,byte[] bytes,String identity)throws Exception;}
 static void receive(String src,BiConsumer<String,byte[]> accept)throws Exception{
  receiveTracked(src,(name,data,id)->accept.accept(name,data));
 }
 static void receiveTracked(String src,Receiver accept)throws Exception{
  receiveTracked(src,accept,FileOps.MAX+PayloadKeys.OVERHEAD,(body,reason)->{throw new IllegalArgumentException(reason);});
 }
 static void receiveTracked(String src,Receiver accept,int limit,Invalid invalid)throws Exception{
  receiveTracked(src,accept,limit,invalid,null,null);
 }
 interface Groups{void store(Group group,String name,byte[] body,String identity)throws Exception;}
 static Group group(Map<String,Object> headers){
  if(headers==null||headers.get("JMSXGroupID")==null||!(headers.get("JMSXGroupSeq") instanceof Number seq))return null;
  return new Group(headers.get("JMSXGroupID").toString(),seq.intValue(),Boolean.TRUE.equals(headers.get("MftLast")));
 }
 static Group group(Message m)throws JMSException{
  if(m.getStringProperty("JMSXGroupID")==null||!m.propertyExists("JMSXGroupSeq"))return null;
  boolean last=m.propertyExists("MftLast")&&m.getBooleanProperty("MftLast")||m.propertyExists("JMS_IBM_Last_Msg_In_Group")&&m.getBooleanProperty("JMS_IBM_Last_Msg_In_Group");
  return new Group(m.getStringProperty("JMSXGroupID"),m.getIntProperty("JMSXGroupSeq"),last);
 }
 interface Parts{void store(byte[] bytes)throws Exception;}
 static void receiveTracked(String src,Receiver accept,int limit,Invalid invalid,Parts parts,Groups groups)throws Exception{
  String[] p=src.split(":",2);String t=p[0];check(configured(t));
  if(t.equals("rabbit")){
   try(var c=rabbit();var ch=c.createChannel()){
    for(int i=0;i<256;i++){
     var m=ch.basicGet(p[1],false);if(m==null)break;
     var headers=m.getProps().getHeaders();
     Object name=headers==null?null:headers.get("MftFilename");
     String identity=m.getProps().getMessageId();
     if(parts!=null&&headers!=null&&headers.containsKey("RelayChunk"))parts.store(m.getBody());
     else if(malformed(name,m.getBody().length,limit,identity))invalid.quarantine(m.getBody(),"Invalid RabbitMQ filename, identity or size");
     else if(groups!=null&&group(headers)!=null)groups.store(group(headers),Objects.toString(headers.get("MftOriginal"),Objects.toString(name,null)),m.getBody(),identity);
     else accept.receive(filename(name),m.getBody(),identity);
     ch.basicAck(m.getEnvelope().getDeliveryTag(),false);
    }
   }
  }else try(var c=jms(t);var s=c.createSession(true,Session.SESSION_TRANSACTED);var in=s.createConsumer(s.createQueue(p[1]))){
   c.start();
   for(int i=0;i<256;i++){
    var m=in.receive(250);if(m==null)break;
    processJms(s,m,p[1],accept,limit,invalid,parts,groups);
   }
  }
 }
 static void processJms(Session s,Message m,String queue,Receiver accept,int limit,Invalid invalid,Parts parts,Groups groups)throws Exception{
    byte[] body;
    if(m instanceof BytesMessage b&&b.getBodyLength()<=limit){body=b.getBody(byte[].class);if(body==null)body=new byte[0];}
    else if(m instanceof TextMessage text&&text.getText()!=null)body=text.getText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    else{
     try(var out=s.createProducer(s.createQueue(queue+".INVALID"))){out.send(m);s.commit();}
     org.slf4j.LoggerFactory.getLogger(Brokers.class).warn("Moved unsupported or oversized message to {}.INVALID",queue);
     return;
    }
    Object name=m.getObjectProperty("MftFilename");
    if(name==null&&m.getObjectProperty("WMQFTEFileName") instanceof String original){
     String last=original.substring(Math.max(original.lastIndexOf('/'),original.lastIndexOf('\\'))+1);
     if(FileOps.valid(last))name=last;
    }
    if(parts!=null&&m.propertyExists("RelayChunk"))parts.store(body);
    else if(malformed(name,body.length,limit,m.getJMSMessageID()))invalid.quarantine(body,"Invalid JMS filename, identity or size");
    else{
     var group=groups==null?null:group(m);
     if(group==null)accept.receive(filename(name),body,m.getJMSMessageID());
     else groups.store(group,Objects.toString(m.getObjectProperty("MftOriginal"),Objects.toString(name,null)),body,m.getJMSMessageID());
    }
    s.commit();
 }
}
