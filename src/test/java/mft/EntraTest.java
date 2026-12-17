package mft;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.web.util.UriComponentsBuilder;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:entra;MODE=MSSQLServer","relay.scheduler=false","relay.entra.client-id=relay-app","relay.entra.client-secret=s3cret","relay.entra.tenant=11111111-2222-3333-4444-555555555555","relay.entra.only=true"})
@AutoConfigureMockMvc
class EntraTest {
 static final String TENANT="11111111-2222-3333-4444-555555555555";
 static HttpServer server;
 static RSAKey key,other;
 static String answer,form;
 @Autowired MockMvc mvc;
 @Autowired Engine e;
 @Autowired App app;
 @DynamicPropertySource static void idp(DynamicPropertyRegistry r)throws Exception{
  key=new RSAKeyGenerator(2048).keyID("k1").algorithm(JWSAlgorithm.RS256).keyUse(KeyUse.SIGNATURE).generate();other=new RSAKeyGenerator(2048).keyID("k1").generate();
  server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",x->{
   boolean keys=x.getRequestURI().getPath().endsWith("/keys");
   if(!keys)form=new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
   byte[] body=(keys?new JWKSet(key.toPublicJWK()).toString():answer).getBytes(StandardCharsets.UTF_8);
   x.getResponseHeaders().add("Content-Type","application/json");x.sendResponseHeaders(200,body.length);x.getResponseBody().write(body);x.close();
  });
  server.start();r.add("relay.entra.authority",()->"http://127.0.0.1:"+server.getAddress().getPort());
 }
 @AfterAll static void stop(){server.stop(0);}
 MvcResult signIn(RSAKey signer,Consumer<JWTClaimsSet.Builder> change)throws Exception{
  var start=mvc.perform(get("/oauth2/authorization/entra")).andExpect(status().is3xxRedirection()).andReturn();
  var query=UriComponentsBuilder.fromUriString(start.getResponse().getRedirectedUrl()).build().getQueryParams();
  assertEquals("S256",query.getFirst("code_challenge_method"));
  assertTrue(start.getResponse().getRedirectedUrl().contains(TENANT+"/oauth2/v2.0/authorize"));
  long now=System.currentTimeMillis();
  var claims=new JWTClaimsSet.Builder().issuer("http://127.0.0.1:"+server.getAddress().getPort()+"/"+TENANT+"/v2.0").audience("relay-app").subject("sub-1").claim("tid",TENANT).claim("oid","oid-1")
   .claim("preferred_username","Sai.Test@Example.com").claim("roles",List.of("Relay.Viewer","Relay.Operator")).claim("nonce",URLDecoder.decode(query.getFirst("nonce"),StandardCharsets.UTF_8)).issueTime(new Date(now)).expirationTime(new Date(now+600000));
  change.accept(claims);
  var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),claims.build());jwt.sign(new RSASSASigner(signer));
  answer="{\"access_token\":\"x\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"id_token\":\""+jwt.serialize()+"\"}";
  return mvc.perform(get("/login/oauth2/code/entra").session((MockHttpSession)start.getRequest().getSession()).param("code","abc").param("state",URLDecoder.decode(query.getFirst("state"),StandardCharsets.UTF_8))).andReturn();
 }
 void refused(String error,RSAKey signer,Consumer<JWTClaimsSet.Builder> change)throws Exception{
  var result=signIn(signer,change);assertEquals("/login?error="+error,result.getResponse().getRedirectedUrl());
  mvc.perform(get("/api").session((MockHttpSession)result.getRequest().getSession())).andExpect(status().is3xxRedirection());
 }
 @Test void operatorSignsIn()throws Exception{
  var result=signIn(key,c->{});assertEquals("/",result.getResponse().getRedirectedUrl());
  assertTrue(form.contains("code_verifier=")&&form.contains("client_secret=s3cret"));
  var session=(MockHttpSession)result.getRequest().getSession();
  var state=mvc.perform(get("/api").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("sai.test@example.com")).andExpect(jsonPath("$.role").value("OPERATOR")).andExpect(jsonPath("$.company").value(true)).andReturn();
  mvc.perform(get("/api/users").session(session)).andExpect(status().isForbidden());
  String token=((org.springframework.security.web.csrf.CsrfToken)state.getRequest().getAttribute("_csrf")).getToken();
  mvc.perform(post("/api/password").session(session).header("X-CSRF-TOKEN",token).contentType("application/json").content("{\"current\":\"a\",\"password\":\"b\"}")).andExpect(status().isBadRequest());
  assertEquals(1,e.db.queryForObject("select count(*) from file_audit where actor='sai.test@example.com' and operation='Sign in' and item='Microsoft Entra'",Integer.class));
  session.setAttribute(Entra.UNTIL,1L);
  mvc.perform(get("/api").session(session)).andExpect(redirectedUrl("/login?error=again"));
 }
 @Test void refusals()throws Exception{
  refused("norole",key,c->c.claim("roles",null));refused("norole",key,c->c.claim("roles",List.of("Other.Admin")));
  refused("entra",key,c->c.claim("tid","99999999-2222-3333-4444-555555555555"));refused("entra",key,c->c.audience("someone-else"));
  refused("entra",key,c->c.issuer("http://127.0.0.1/evil/v2.0"));refused("entra",key,c->c.claim("nonce","wrong"));
  refused("entra",key,c->c.issueTime(new Date(System.currentTimeMillis()-7200000)).expirationTime(new Date(System.currentTimeMillis()-600000)));refused("entra",other,c->{});
 }
 @Test void localAccountsAreForEmergencies()throws Exception{
  String secret="first-long-secret";app.create(new App.Account("worker",secret,"OPERATOR"));
  for(var row:Map.of("worker","/login?error=company","admin","/").entrySet()){
   var page=mvc.perform(get("/login")).andExpect(content().string(org.hamcrest.Matchers.containsString("Sign in with Microsoft"))).andReturn();
   var csrf=((org.springframework.security.web.csrf.CsrfToken)page.getRequest().getAttribute("_csrf")).getToken();
   mvc.perform(post("/login").session((MockHttpSession)page.getRequest().getSession()).param("_csrf",csrf).param("username",row.getKey()).param("password",row.getKey().equals("admin")?System.getenv("MFT_ADMIN_PASSWORD"):secret)).andExpect(redirectedUrl(row.getValue()));
  }
 }
}
