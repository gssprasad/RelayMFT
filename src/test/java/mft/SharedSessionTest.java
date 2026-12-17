package mft;

import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class SharedSessionTest {
 org.springframework.context.ConfigurableApplicationContext start(){
  return new SpringApplicationBuilder(App.class).run("--server.port=0","--spring.datasource.url=jdbc:h2:mem:shared;MODE=MSSQLServer;DB_CLOSE_DELAY=-1","--relay.scheduler=false","--spring.autoconfigure.exclude=");
 }
 String url(org.springframework.context.ConfigurableApplicationContext c){return "http://localhost:"+c.getEnvironment().getProperty("local.server.port");}
 HttpResponse<String> call(HttpClient http,String url,String form)throws Exception{
  var request=HttpRequest.newBuilder(URI.create(url));if(form!=null)request.header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form));
  return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
 }
 @Test void sessionSurvivesTheOtherCopy()throws Exception{
  var one=start();
  try(var two=start();var http=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).cookieHandler(new CookieManager()).build()){
   var page=call(http,url(one)+"/login",null);var token=Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page.body());assertTrue(token.find());
   assertTrue(page.headers().firstValue("Set-Cookie").orElse("").matches("RELAY_SESSION=.*HttpOnly.*(?i:SameSite=lax).*"));
   call(http,url(one)+"/login","username=admin&password="+System.getenv("MFT_ADMIN_PASSWORD")+"&_csrf="+URLEncoder.encode(token.group(1),"UTF-8"));
   one.close();
   assertTrue(call(http,url(two)+"/api",null).body().contains("\"name\":\"admin\""));
   var db=two.getBean(JdbcTemplate.class);
   db.update("update spring_session_attributes set attribute_bytes=? where attribute_name='SPRING_SECURITY_CONTEXT'",new byte[]{1,2,3});
   assertEquals(302,call(http,url(two)+"/api",null).statusCode());
  }
 }
 @Test void onlyKnownClassesAreRead(){
  assertEquals(List.of("a"),SharedSessions.read(SharedSessions.write(new ArrayList<>(List.of("a")))));
  assertNull(SharedSessions.read(SharedSessions.write(new org.apache.camel.CamelException("x"))));
 }
}
