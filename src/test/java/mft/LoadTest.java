package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=${RELAY_LIVE_URL}","spring.datasource.username=${RELAY_LIVE_USER}","spring.datasource.password=${RELAY_LIVE_PASSWORD}","spring.sql.init.schema-locations=classpath:${RELAY_LIVE_SCHEMA}"})
@EnabledIfEnvironmentVariable(named="RELAY_LOAD_FILES",matches="[0-9]+")
class LoadTest {
 static final int ROUTES=16;
 @Autowired Engine e;
 @Test void manyFiles()throws Exception{
  int total=Integer.parseInt(System.getenv("RELAY_LOAD_FILES"));
  e.root=Files.createDirectories(Files.createTempDirectory("load").resolve("files"));
  byte[] small=new byte[10_240],large=new byte[20_000_000];new Random(1).nextBytes(small);new Random(2).nextBytes(large);
  int bigs=0;
  for(int i=0;i<total;i++){boolean big=i%2000==0;if(big)bigs++;Files.write(e.folder("file:in"+i%ROUTES).resolve("f"+i+".dat"),big?large:small);}
  Thread.sleep(2500);
  long start=System.currentTimeMillis(),slowest=0;
  for(int i=0;i<ROUTES;i++)e.create(new Engine.RouteSpec("file:in"+i,"file:out"+i,"PLAIN",0));
  int done=0;
  while(done<total&&System.currentTimeMillis()-start<1_500_000){
   Thread.sleep(1000);long asked=System.nanoTime();
   done=e.db.queryForObject("select count(*) from transfer_jobs where state='DONE'",Integer.class);
   slowest=Math.max(slowest,(System.nanoTime()-asked)/1_000_000);
  }
  double seconds=(System.currentTimeMillis()-start)/1000.0;
  int wrong=0;
  for(int i=0;i<total;i++){Path p=e.folder("file:out"+i%ROUTES).resolve("f"+i+".dat");if(Files.notExists(p)||!Arrays.equals(Files.readAllBytes(p),i%2000==0?large:small))wrong++;}
  System.out.printf("LOAD RESULT: %d of %d files delivered in %.0f s, %.0f a second, %d of them 20 MB, %d missing or wrong, slowest status query %d ms%n",done,total,seconds,done/seconds,bigs,wrong,slowest);
  assertEquals(total,done);assertEquals(0,wrong);
  assertEquals(0,e.db.queryForObject("select count(*) from (select route,item from events where status='DELIVERED' group by route,item having count(*)>1) x",Integer.class));
 }
}
