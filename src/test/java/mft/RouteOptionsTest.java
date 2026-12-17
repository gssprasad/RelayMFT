package mft;

import com.rabbitmq.client.*;
import jakarta.jms.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mockito.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:options;MODE=MSSQLServer","relay.scheduler=false"})
class RouteOptionsTest {
 @Autowired Engine e;
 @Autowired Workspace workspace;
 String k;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("options").resolve("files"));k=UUID.randomUUID().toString().substring(0,8);
  if(!e.catalog.exists("default-rabbit"))e.catalog.insert("default-rabbit","rabbit",Map.of("HOST","localhost","PORT","5672","USER","u","PASSWORD","p","TLS","false"));
  if(!e.catalog.exists("default-ibm"))e.catalog.insert("default-ibm","ibm",Map.of("HOST","localhost","PORT","1414","USER","u","PASSWORD","p","TLS","false","MANAGER","M","CHANNEL","C"));
 }
 static RouteOptions options(String json)throws Exception{return RouteOptions.JSON.readValue(json.replace('\'','"'),RouteOptions.class);}
 Engine.RouteSpec spec(String src,String dest,String disposition,int priority,String json)throws Exception{
  return new Engine.RouteSpec(src,dest,"PLAIN",30,"*",disposition,false,null,null,null,null,0,false,false,List.of(dest),false,priority,options(json));
 }
 TransferWorker worker(String src){
  var row=e.db.queryForMap("select * from routes where source=? and retired=0",src);
  e.db.update("update routes set lease_id='t',lease_until=? where id=?",System.currentTimeMillis()+600000,row.get("ID"));
  return new TransferWorker(e,row,"t");
 }
 Path put(String folder,String name,byte[] data,long time)throws Exception{
  Path p=e.folder(folder).resolve(name);Files.write(p,data);p.toFile().setLastModified(time);return p;
 }
 void cycle(TransferWorker w)throws Exception{w.discover();w.drain();}
 int jobs(TransferWorker w){return e.db.queryForObject("select count(*) from transfer_jobs where route_id=?",Integer.class,w.rid);}
 @Test void overwriteReplacesSmallAndLargeFiles()throws Exception{
  String src="file:a"+k,dest="file:b"+k;e.create(spec(src,dest,"REMOVE",0,"{'onExists':'OVERWRITE'}"));var w=worker(src);
  for(int size:new int[]{10,FileOps.MAX+5})for(int round=1;round<=2;round++){
   byte[] data=new byte[size];Arrays.fill(data,(byte)round);put(src,"daily"+size,data,1000L*round);cycle(w);
   assertArrayEquals(data,Files.readAllBytes(e.folder(dest).resolve("daily"+size)));
  }
  assertEquals(4,e.db.queryForObject("select count(*) from transfer_jobs where route_id=? and state='DONE'",Integer.class,w.rid));
  try(var files=Files.list(e.folder(dest))){assertEquals(2,files.count());}
 }
 @Test void leaveKeepsSourceAndSendsEachVersionOnce()throws Exception{
  String src="file:a"+k,dest="file:b"+k;e.create(spec(src,dest,"LEAVE",0,"{'onExists':'OVERWRITE'}"));var w=worker(src);
  Path small=put(src,"one.txt","v1".getBytes(),1000),large=put(src,"big.bin",new byte[FileOps.MAX+1],1000);
  for(int i=0;i<3;i++)cycle(w);
  assertTrue(Files.exists(small)&&Files.exists(large));assertEquals(2,jobs(w));
  put(src,"one.txt","v2".getBytes(),5000);cycle(w);cycle(w);
  assertEquals(3,jobs(w));assertEquals("v2",Files.readString(e.folder(dest).resolve("one.txt")));
 }
 @Test void settleTimeHoldsFreshFiles()throws Exception{
  String src="file:a"+k;e.create(spec(src,"file:b"+k,"REMOVE",0,"{'settleSeconds':60}"));var w=worker(src);
  put(src,"fresh",new byte[1],System.currentTimeMillis()-10000);cycle(w);assertEquals(0,jobs(w));
  put(src,"fresh",new byte[1],System.currentTimeMillis()-61000);cycle(w);assertEquals(1,jobs(w));
 }
 @Test void textConversion()throws Exception{
  String src="file:a"+k,dest="file:b"+k;e.create(spec(src,dest,"REMOVE",0,"{'text':true,'destCharset':'IBM1047','lineEnding':'CRLF'}"));var w=worker(src);
  put(src,"t.txt","Ä1\nB2\r\nC3".getBytes(StandardCharsets.UTF_8),1000);cycle(w);
  assertEquals("Ä1\r\nB2\r\nC3",Files.readString(e.folder(dest).resolve("t.txt"),Charset.forName("IBM1047")));
  put(src,"bad.txt",new byte[]{(byte)0xff,1},1000);cycle(w);
  assertEquals("DEAD",e.db.queryForObject("select state from transfer_jobs where route_id=? and item='bad.txt'",String.class,w.rid));
  assertFalse(Files.exists(e.folder(dest).resolve("bad.txt")));
 }
 @Test void splitAndJoinRules()throws Exception{
  var lines=options("{'split':'DELIMITER','splitValue':'\\\\r\\\\n'}");
  assertEquals(List.of("a","","b"),lines.parts("a\r\n\r\nb\r\n".getBytes()).stream().map(String::new).toList());
  assertEquals(1,lines.parts(new byte[0]).size());
  var sized=options("{'split':'SIZE','splitValue':'4'}");
  assertEquals(List.of("abcd","ef"),sized.parts("abcdef".getBytes()).stream().map(String::new).toList());
  assertArrayEquals(new byte[]{13,37},RouteOptions.bytes("0x0D25"));
  assertEquals("x-y",new String(RouteOptions.join(List.of("x".getBytes(),"y".getBytes()),"-".getBytes())));
  for(String bad:List.of("{'split':'SIZE','splitValue':'0'}","{'split':'DELIMITER'}","{'plainMq':true}","{'merge':true}","{'text':true,'sourceCharset':'nope'}","{'onFailure':'absent'}","{'settleSeconds':9999}"))
   assertThrows(Exception.class,()->e.create(spec("file:a"+k,"file:b"+k,"REMOVE",0,bad)),bad);
  assertThrows(Exception.class,()->e.create(spec("queue:a"+k,"file:b"+k,"LEAVE",0,"{}")));
 }
 @Test void rabbitSplitIsJoinedByReceivingRoute()throws Exception{
  String src="file:a"+k,queue="rabbit:Q"+k,out="file:c"+k;
  e.create(spec(src,queue,"REMOVE",0,"{'split':'DELIMITER','splitValue':'\\\\n'}"));
  e.create(spec(queue,out,"REMOVE",0,"{'merge':true,'joinWith':'\\\\n'}"));
  put(src,"orders.csv","one\ntwo\nthree".getBytes(),1000);
  var connection=mock(com.rabbitmq.client.Connection.class);var channel=mock(Channel.class);when(connection.createChannel()).thenReturn(channel);
  var props=ArgumentCaptor.forClass(AMQP.BasicProperties.class);var body=ArgumentCaptor.forClass(byte[].class);
  try(var brokers=mockStatic(Brokers.class,CALLS_REAL_METHODS)){
   brokers.when(Brokers::rabbit).thenReturn(connection);
   cycle(worker(src));
   verify(channel,times(3)).basicPublish(eq(""),eq("Q"+k),eq(true),props.capture(),body.capture());
   assertEquals("orders-000002.csv",props.getAllValues().get(1).getHeaders().get("MftFilename"));
   var w=worker(queue);
   var incoming=new ArrayDeque<GetResponse>();
   for(int i:new int[]{2,0,0,1})incoming.add(new GetResponse(new Envelope(i+1,false,"","Q"+k),props.getAllValues().get(i),body.getAllValues().get(i),0));
   when(channel.basicGet(anyString(),eq(false))).thenAnswer(x->incoming.poll());
   cycle(w);
   assertEquals("one\ntwo\nthree",Files.readString(e.folder(out).resolve("orders.csv")));
   assertEquals(1,jobs(w));
   var again=props.getAllValues().get(0).builder().messageId("other").build();
   incoming.add(new GetResponse(new Envelope(9,false,"","Q"+k),again,body.getAllValues().get(0),0));cycle(w);
   assertEquals(1,e.db.queryForObject("select count(*) from transfer_jobs where route_id=? and kind='INVALID'",Integer.class,w.rid));
   verify(channel,times(5)).basicAck(anyLong(),eq(false));
  }
 }
 @Test void ibmMessagesUseGroupsTextAndPlainFormat()throws Exception{
  var connection=mock(jakarta.jms.Connection.class);var session=mock(Session.class);var producer=mock(MessageProducer.class);var queue=mock(com.ibm.mq.jakarta.jms.MQQueue.class);
  when(connection.createSession(true,Session.SESSION_TRANSACTED)).thenReturn(session);when(session.createQueue("IN")).thenReturn(queue);when(session.createProducer(queue)).thenReturn(producer);
  var messages=new ArrayList<TextMessage>();when(session.createTextMessage(anyString())).thenAnswer(x->{var m=mock(TextMessage.class);messages.add(m);return m;});
  try(var scope=e.catalog.resolve("ibm:IN").open();var brokers=mockStatic(Brokers.class,CALLS_REAL_METHODS)){
   brokers.when(()->Brokers.jms("ibm")).thenReturn(connection);
   Brokers.send("ibm:IN","f.txt",List.of("a".getBytes(),"b".getBytes()),"trace",new Brokers.Format(true,true,true,false),()->{});
  }
  verify(queue).setTargetClient(com.ibm.msg.client.jakarta.wmq.WMQConstants.WMQ_CLIENT_NONJMS_MQ);
  verify(session).createTextMessage("a");verify(session).createTextMessage("b");
  var group=ArgumentCaptor.forClass(String.class);verify(messages.get(0)).setStringProperty(eq("JMSXGroupID"),group.capture());
  assertTrue(group.getValue().matches("ID:[0-9A-F]{48}"));verify(messages.get(1)).setStringProperty("JMSXGroupID",group.getValue());
  verify(messages.get(0),never()).setBooleanProperty("JMS_IBM_Last_Msg_In_Group",true);verify(messages.get(1)).setBooleanProperty("JMS_IBM_Last_Msg_In_Group",true);
  verify(session,times(1)).commit();
  assertEquals("a(1414),b(1500)",Brokers.names("a, b(1500)",1414));
 }
 @Test void incompleteGroupTimesOut()throws Exception{
  String src="rabbit:G"+k;e.create(spec(src,"file:g"+k,"REMOVE",0,"{'merge':true}"));var w=worker(src);
  w.join(new Brokers.Group("g1",1,false),"g.txt","a".getBytes(),"m1");
  e.db.update("update transfer_jobs set updated_at=0 where route_id=?",w.rid);e.jobs.expireChunks(60);
  assertEquals("DEAD",e.db.queryForObject("select state from transfer_jobs where route_id=?",String.class,w.rid));
  w.join(new Brokers.Group("g1",2,true),"g.txt","b".getBytes(),"m2");w.drain();
  assertEquals("ab",Files.readString(e.folder("file:g"+k).resolve("g.txt")));
 }
 @Test void notificationsAreQueuedRetriedAndProtected()throws Exception{
  var context=org.springframework.security.core.context.SecurityContextHolder.getContext();context.setAuthentication(new TestingAuthenticationToken("qa",""));
  var original=e.notices.sender;
  try{
   workspace.save(new Workspace.Call("ok"+k,"POST","https://example.org/ok","",false,false));workspace.save(new Workspace.Call("bad"+k,"POST","https://example.org/bad","",false,false));
   String src="file:a"+k,dest="file:b"+k;e.create(spec(src,dest,"REMOVE",0,"{'onSuccess':'ok"+k+"','onFailure':'bad"+k+"'}"));var w=worker(src);
   assertThrows(Exception.class,()->workspace.remove("ok"+k));
   put(src,"x.txt","1".getBytes(),1000);cycle(w);put(src,"x.txt","2".getBytes(),2000);cycle(w);
   var queued=e.db.queryForList("select id,call_id,route_id,body,attempts from notices where route_id=? order by id",w.rid);assertEquals(2,queued.size());
   assertTrue(queued.get(0).get("BODY").toString().contains("\"event\":\"DELIVERED\""));assertTrue(queued.get(1).get("BODY").toString().contains("FileAlreadyExistsException"));
   e.notices.sender=(id,body)->id.startsWith("ok")?200:500;
   e.notices.deliver(queued.get(0),1);e.notices.deliver(queued.get(1),1);
   assertEquals(1,e.db.queryForObject("select count(*) from notices where route_id=?",Integer.class,w.rid));
   e.notices.deliver(queued.get(1),Notices.ATTEMPTS);
   assertEquals(0,e.db.queryForObject("select count(*) from notices where route_id=?",Integer.class,w.rid));
   assertEquals(1,e.db.queryForObject("select count(*) from events where route=? and item like 'Notification%'",Integer.class,w.rid));
   assertEquals("qa",e.db.queryForObject("select actor from file_audit where operation='Create route' and endpoint=?",String.class,src));
  }finally{e.notices.sender=original;context.setAuthentication(null);}
 }
 @Test void priorityOrdersRoutes()throws Exception{
  e.create(spec("file:low"+k,"file:x"+k,"REMOVE",0,"{}"));e.create(spec("file:high"+k,"file:y"+k,"REMOVE",9,"{}"));
  long high=e.db.queryForObject("select id from routes where source=?",Long.class,"file:high"+k),low=e.db.queryForObject("select id from routes where source=?",Long.class,"file:low"+k);
  var due=e.runner.due(null);assertTrue(due.indexOf(high)<due.indexOf(low));
  var queue=new java.util.concurrent.PriorityBlockingQueue<RouteRunner.Task>(List.of(new RouteRunner.Task(0,1,()->{}),new RouteRunner.Task(9,2,()->{}),new RouteRunner.Task(9,3,()->{})));
  assertEquals(2,queue.poll().order());assertEquals(3,queue.poll().order());assertEquals(1,queue.poll().order());
 }
}
