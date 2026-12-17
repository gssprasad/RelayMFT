package mft;

import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:access;MODE=MSSQLServer","relay.scheduler=false"})
@AutoConfigureMockMvc
class AccessTest {
 static final List<String> ROLES=List.of("ADMIN","OPERATOR","VIEWER","CLIENT","NONE");
 static final Set<String> OPEN=Set.of("/login","/health/live","/health/ready","/metrics","/automation/run","/automation/transfers");
 static final List<String> ADMIN=List.of("/api/users","/api/mounts","/api/servers","/api/invocations","/api/certificates","/api/payload-keys","/api/pgp-keys","/api/settings","/api/automation-tokens","/api/partner-sftp","/api/agents","/api/ai-setup","/api/files/audit/export");
 static final List<String> OPERATOR=List.of("/api/files","/api/ai","/api/pgp-options","/api/invocation-options");
 @Autowired MockMvc mvc;
 @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping map;
 static boolean under(List<String> roots,String path){return roots.stream().anyMatch(r->path.equals(r)||path.startsWith(r+"/"));}
 static Set<String> expected(String method,String path,boolean gateway){
  if(gateway)return path.equals("/")||path.startsWith("/client/")?Set.of("CLIENT"):Set.of();
  if(OPEN.contains(path))return Set.copyOf(ROLES);
  if(path.startsWith("/client/"))return Set.of();
  if(under(ADMIN,path))return Set.of("ADMIN");
  if(path.equals("/api/password"))return Set.of("ADMIN","OPERATOR","VIEWER");
  if(under(OPERATOR,path)||path.startsWith("/api/")&&method.equals("POST"))return Set.of("ADMIN","OPERATOR");
  return Set.of("ADMIN","OPERATOR","VIEWER");
 }
 int call(String method,String path,String role,boolean gateway,boolean token)throws Exception{
  var r=request(HttpMethod.valueOf(method),path.replaceAll("\\{[^}]+}","1"));
  if(method.equals("POST"))r.contentType("application/json").content("{}");
  if(gateway)r.with(x->{x.setLocalPort(9443);x.setSecure(true);return x;});
  if(!role.equals("NONE"))r.with(SecurityMockMvcRequestPostProcessors.authentication(new org.springframework.security.authentication.TestingAuthenticationToken("probe","","ROLE_"+role)));
  if(token)r.with(SecurityMockMvcRequestPostProcessors.csrf().asHeader());
  try{
   var response=mvc.perform(r).andReturn().getResponse();
   return response.getStatus()==302&&Objects.toString(response.getRedirectedUrl(),"").contains("/login")?401:response.getStatus();
  }catch(jakarta.servlet.ServletException reached){return 500;}
 }
 @Test void everyAddressForEveryRole()throws Exception{
  var wrong=new ArrayList<String>();int checked=0;
  for(var entry:map.getHandlerMethods().entrySet()){
   if(!entry.getValue().getBeanType().getPackageName().equals("mft"))continue;
   for(String path:entry.getKey().getPatternValues())for(var verb:entry.getKey().getMethodsCondition().getMethods())for(boolean gateway:new boolean[]{false,true}){
    var allowed=expected(verb.name(),path,gateway);
    for(String role:ROLES){
     int status=call(verb.name(),path,role,gateway,true);checked++;
     boolean passed=status!=401&&status!=403;
     boolean own=path.equals("/api/password")||OPEN.contains(path)&&!gateway||path.startsWith("/client/")&&gateway&&role.equals("CLIENT");
     if(passed!=allowed.contains(role)&&!own)wrong.add(verb+" "+path+" as "+role+(gateway?" on the gateway":"")+" gave "+status);
    }
    if(verb.name().equals("POST")&&!path.startsWith("/automation/")&&!allowed.isEmpty()&&!allowed.contains("NONE"))
     if(call("POST",path,gateway?"CLIENT":"ADMIN",gateway,false)!=403)wrong.add(path+" accepted a request without its token");
   }
  }
  assertTrue(checked>600,"Only "+checked+" checks ran");
  assertEquals(List.of(),wrong);
 }
 @Test void staticFilesAndUnknownAddresses()throws Exception{
  for(String path:List.of("/api/unknown","/app.js","/index.html","/webjars/react/18.3.1/umd/react.production.min.js","/actuator","/error")){
   assertEquals(401,call("GET",path,"NONE",false,false),path);
   assertNotEquals(200,call("GET",path,"CLIENT",true,false),path);
  }
  for(String path:List.of("/api/users;x=1","/api//users","/api/users/","/API/users","/api/%2e%2e/api/users","/client/../api/users")){
   int status;try{status=call("GET",path,"VIEWER",false,false);}catch(org.springframework.security.web.firewall.RequestRejectedException blocked){status=400;}
   assertNotEquals(200,status,path);
  }
 }
}
