package mft;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;
@EnabledIfEnvironmentVariable(named="RELAY_TEST_FTPS",matches="true")
class RemoteTest {
 @Test void transfer()throws Exception{
  try(var r=new Remote()){
   r.folder("inbox");
   String name=java.util.UUID.randomUUID()+".bin";byte[] data={1,0,-1};
   r.write(name,data);assertArrayEquals(data,r.read(name));
   assertThrows(Exception.class,()->r.write(name,new byte[]{3}));
   assertArrayEquals(data,r.read(name));assertTrue(r.ftp.deleteFile(name));
  }
 }
}
