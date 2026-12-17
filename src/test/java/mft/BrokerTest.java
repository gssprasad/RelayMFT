package mft;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
@EnabledIfEnvironmentVariable(named="RELAY_TEST_BROKERS",matches="true")
class BrokerTest {
 @Test void roundTrip()throws Exception{
  try(var c=Brokers.rabbit();var channel=c.createChannel()){channel.queueDeclare("relay.test",true,false,false,null);}
  for(String endpoint: List.of("rabbit:relay.test","active:relay.test")){
   var bytes=new byte[]{0,8,99,-1};Brokers.send(endpoint,"check.bin",bytes);
   var files=new ArrayList<String>();
   Brokers.receive(endpoint,(name,data)->{assertArrayEquals(bytes,data);files.add(name);});
   assertEquals(List.of("check.bin"),files);
  }
 }
}
