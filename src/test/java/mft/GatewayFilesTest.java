package mft;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:gatewayfiles;MODE=MSSQLServer","relay.scheduler=false"})
@AutoConfigureMockMvc
class GatewayFilesTest {
 static final String PASSWORD="correct-horse-battery";
 @Autowired MockMvc mvc;
 @Autowired Engine e;
 @Autowired App app;
 @Autowired Gateway gateway;
 String full,both;
 @BeforeEach void init()throws Exception{
  e.root=Files.createDirectories(Files.createTempDirectory("gateway").resolve("files"));
  String k=UUID.randomUUID().toString().substring(0,8);full="full"+k;both="both"+k;
  for(String name:List.of(full,both))app.create(new App.Account(name,PASSWORD,"CLIENT"));
  gateway.mount(new Gateway.Mount(full,"Box","file:box"+k,"FULL"));gateway.mount(new Gateway.Mount(both,"Box","file:other"+k,"BOTH"));
 }
 RequestBuilder as(String user,AbstractMockHttpServletRequestBuilder<?> request){return request.with(r->{r.setLocalPort(9443);r.setSecure(true);r.addHeader("Authorization","Basic "+Base64.getEncoder().encodeToString((user+":"+PASSWORD).getBytes()));return r;});}
 <B extends AbstractMockHttpServletRequestBuilder<B>> B signed(String user,B request)throws Exception{
  var state=mvc.perform(as(user,get("/client/state"))).andExpect(status().isOk()).andReturn().getResponse();
  return request.cookie(state.getCookie("RELAY_CLIENT_CSRF")).header("X-XSRF-TOKEN",new com.fasterxml.jackson.databind.ObjectMapper().readTree(state.getContentAsString()).get("token").asText());
 }
 ResultActions change(String user,String action,String json)throws Exception{
  return mvc.perform(as(user,signed(user,post("/client/"+action)).contentType("application/json").content(json.replace('\'','"'))));
 }
 ResultActions upload(String user,String path,String name,byte[] data)throws Exception{
  return mvc.perform(as(user,signed(user,multipart("/client/upload").file(new MockMultipartFile("file",name,null,data))).param("folder","Box").param("path",path)));
 }
 @Test void folderLifecycle()throws Exception{
  change(full,"folder","{'folder':'Box','path':'','name':'2026'}").andExpect(status().isOk());
  change(full,"folder","{'folder':'Box','path':'','name':'2026'}").andExpect(status().isConflict());
  byte[] data=new byte[20*1024*1024];new Random(1).nextBytes(data);
  upload(full,"2026","big.bin",data).andExpect(status().isOk());
  String listing=mvc.perform(as(full,get("/client/files").param("folder","Box").param("path","2026"))).andReturn().getResponse().getContentAsString();
  assertEquals("[{\"name\":\"big.bin\",\"size\":20971520,\"dir\":false}]",listing);
  change(full,"delete","{'folder':'Box','path':'','name':'2026'}").andExpect(status().isConflict());
  change(full,"rename","{'folder':'Box','path':'2026','name':'big.bin','target':'done.bin'}").andExpect(status().isOk());
  var whole=mvc.perform(as(full,get("/client/download").param("folder","Box").param("path","2026").param("name","done.bin"))).andExpect(status().isOk()).andReturn().getResponse();
  assertArrayEquals(data,whole.getContentAsByteArray());
  var tail=mvc.perform(as(full,get("/client/download").param("folder","Box").param("path","2026").param("name","done.bin").header("Range","bytes=20971500-"))).andExpect(status().is(206)).andExpect(header().string("Content-Range","bytes 20971500-20971519/20971520")).andReturn().getResponse();
  assertArrayEquals(Arrays.copyOfRange(data,20971500,20971520),tail.getContentAsByteArray());
  mvc.perform(as(full,get("/client/download").param("folder","Box").param("path","2026").param("name","done.bin").header("Range","bytes=99999999-"))).andExpect(status().is(416));
  change(full,"delete","{'folder':'Box','path':'2026','name':'done.bin'}").andExpect(status().isOk());
  change(full,"delete","{'folder':'Box','path':'','name':'2026'}").andExpect(status().isOk());
  assertEquals(List.of("Create folder","Upload","Rename","Download","Partial download","Delete","Delete"),e.db.queryForList("select operation from file_audit where actor=? order by id",String.class,full));
 }
 @Test void accessIsLimited()throws Exception{
  upload(both,"","a.txt",new byte[]{1}).andExpect(status().isOk());
  for(String action:List.of("folder","delete","rename"))change(both,action,"{'folder':'Box','path':'','name':'a.txt','target':'b.txt'}").andExpect(status().isForbidden());
  for(String path:List.of("..","../files","a/../..","/etc","."))change(full,"delete","{'folder':'Box','path':'"+path+"','name':'x'}").andExpect(status().is4xxClientError());
  for(String name:List.of("..",".hidden","a/b",""))change(full,"folder","{'folder':'Box','path':'','name':'"+name+"'}").andExpect(status().isBadRequest());
  Path box=e.folder(e.db.queryForObject("select location from mounts where account_name=?",String.class,full));
  Files.createSymbolicLink(box.resolve("link"),e.root.getParent());
  mvc.perform(as(full,get("/client/files").param("folder","Box").param("path","link"))).andExpect(status().isNotFound());
  change(full,"delete","{'folder':'Box','path':'','name':'link'}").andExpect(status().isNotFound());
  change(full,"rename","{'folder':'Box','path':'','name':'link','target':'x'}").andExpect(status().isBadRequest());
  mvc.perform(as(full,multipart("/client/upload").file(new MockMultipartFile("file","a",null,new byte[1])).param("folder","Box"))).andExpect(status().isForbidden());
  assertThrows(Exception.class,()->gateway.mount(new Gateway.Mount(full,"Remote","sftp:x/y","FULL")));
 }
 @Test void uploadMatchesRoute()throws Exception{
  String location=e.db.queryForObject("select location from mounts where account_name=?",String.class,both);
  e.create(new Engine.RouteSpec(location,"file:routed","PLAIN",30));
  upload(both,"","r.txt",new byte[]{7}).andExpect(status().isOk());
  var flow=e.db.queryForMap("select route_id,digest from flows where actor=?",both);
  assertNotNull(flow.get("ROUTE_ID"));assertEquals(FileOps.hash(new byte[]{7}),flow.get("DIGEST"));
  upload(both,"","r.txt",new byte[]{8}).andExpect(status().isConflict());
 }
}
