package mft;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:workspace;MODE=MSSQLServer","relay.scheduler=false"})
class WorkspaceTest {
 @Autowired Workspace workspace;
 @BeforeEach void init(){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("qa",""));}
 @AfterEach void clear(){SecurityContextHolder.clearContext();}
 @Test void savedRequests()throws Exception{
  var req=new Workspace.Call("demo","POST","https://127.0.0.1/demo","test-secret",false,false);
  workspace.save(req);
  var data=workspace.stored("demo");
  assertFalse(new String(data).contains("test-secret"));
  assertFalse(workspace.list().toString().contains("test-secret"));
  var run=new Workspace.Run(FileOps.hash(data),"{}");
  assertEquals(0,((Map<?,?>)workspace.run("demo",run)).get("status"));
  workspace.save(new Workspace.Call("demo","GET","https://example.org/status","",true,false));
  assertEquals("",workspace.decode("demo",workspace.stored("demo")).token());
  assertThrows(Exception.class,()->workspace.run("demo",run));
  workspace.remove("demo");assertTrue(((List<?>)workspace.list()).isEmpty());
 }
 @Test void validateEndpoints(){
  for(String url:List.of("file:///etc","http://example.org","https://a:b@example.org","https://example.org/?key=abc"))
   assertThrows(Exception.class,()->Workspace.validate(url));
 }
}
