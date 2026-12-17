package mft;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpSession;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:web;MODE=MSSQLServer")
@AutoConfigureMockMvc
class WebTest{
 @Autowired MockMvc mvc;
 @Test void expiredForm()throws Exception{
  mvc.perform(post("/login").param("_csrf","expired")).andExpect(redirectedUrl("/login?error=expired"));
 }
 @Test void login() throws Exception{
  var first=mvc.perform(get("/login")).andReturn();
  var session=(MockHttpSession)first.getRequest().getSession();
  var csrf=(org.springframework.security.web.csrf.CsrfToken)first.getRequest().getAttribute("_csrf");
  var result=mvc.perform(post("/login").session(session).param("_csrf",csrf.getToken()).param("username","admin").param("password",System.getenv("MFT_ADMIN_PASSWORD"))).andExpect(redirectedUrl("/")).andReturn();
  session=(MockHttpSession)result.getRequest().getSession();
  for(String url:new String[]{"/api","/api/users","/app.js","/style.css","/webjars/react/18.3.1/umd/react.production.min.js","/webjars/react-dom/18.3.1/umd/react-dom.production.min.js"})
   mvc.perform(get(url).session(session)).andExpect(status().isOk());
  mvc.perform(post("/api/routes").session(session)).andExpect(status().isForbidden());
 }
}
