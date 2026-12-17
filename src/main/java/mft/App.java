package mft;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

@SpringBootApplication @EnableScheduling @RestController
public class App {
 public static void main(String[] args){SpringApplication.run(App.class,args);}
 @Bean SecurityFilterChain security(HttpSecurity h,JdbcUserDetailsManager users,org.springframework.beans.factory.ObjectProvider<Entra> entra,org.springframework.beans.factory.ObjectProvider<org.springframework.security.oauth2.client.registration.ClientRegistrationRepository> registrations)throws Exception{
  var accounts=(Accounts)users;var company=entra.getIfAvailable();
  if(company!=null){company.apply(h,registrations.getObject());h.addFilterAfter(Entra.expiry(),org.springframework.security.web.authentication.AnonymousAuthenticationFilter.class);}
  return h.headers(App::headers).addFilterAfter(accounts.sessions(),org.springframework.security.web.authentication.AnonymousAuthenticationFilter.class).addFilterBefore(tokenHeader("X-CSRF-TOKEN"),org.springframework.security.web.csrf.CsrfFilter.class).exceptionHandling(x->x.accessDeniedHandler((req,res,ex)->{
   if("/login".equals(req.getRequestURI())&&"POST".equals(req.getMethod())&&ex instanceof org.springframework.security.web.csrf.CsrfException){
    res.sendRedirect("/login?error=expired");return;
   }
   res.setStatus(403);
  })).authorizeHttpRequests(a->a.requestMatchers("/health/**","/metrics","/login.js","/login","/style.css","/brand.svg","/icons/**","/fonts/**").permitAll().requestMatchers("/api/files/audit/export").hasRole("ADMIN").requestMatchers("/api/files/**").hasAnyRole("ADMIN","OPERATOR").requestMatchers("/client","/client/**","/portal.html","/portal.js").denyAll().requestMatchers("/api/users/**","/api/mounts/**","/api/servers/**","/api/invocations/**","/api/certificates/**","/api/payload-keys/**","/api/pgp-keys/**","/api/settings","/api/automation-tokens/**","/api/partner-sftp/**","/api/agents/**","/api/ai-setup/**").hasRole("ADMIN").requestMatchers("/api/ai/**").hasAnyRole("ADMIN","OPERATOR").requestMatchers("/api/password").hasAnyRole("ADMIN","OPERATOR","VIEWER")
   .requestMatchers("/api/pgp-options","/api/invocation-options").hasAnyRole("ADMIN","OPERATOR")
   .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/**").hasAnyRole("ADMIN","OPERATOR")
   .anyRequest().hasAnyRole("ADMIN","OPERATOR","VIEWER")).formLogin(f->f.loginPage("/login").permitAll().successHandler((req,res,auth)->{
    if(auth.getAuthorities().stream().anyMatch(role->role.getAuthority().equals("ROLE_CLIENT"))){
     new org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler().logout(req,res,auth);
     res.sendRedirect("/login?error=client");return;
    }
    if(company!=null&&company.only&&!auth.getName().equals("admin")){
     new org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler().logout(req,res,auth);
     res.sendRedirect("/login?error=company");return;
    }
    accounts.begin(req.getSession(),auth.getName());
    res.sendRedirect("/");
   })).logout(l->l.logoutSuccessUrl("/login")).build();
 }
 static jakarta.servlet.Filter tokenHeader(String name){
  return (req,res,chain)->{
   var request=(jakarta.servlet.http.HttpServletRequest)req;
   if(Objects.toString(request.getContentType(),"").toLowerCase(Locale.ROOT).startsWith("multipart/")&&request.getHeader(name)==null){((jakarta.servlet.http.HttpServletResponse)res).setStatus(403);return;}
   chain.doFilter(req,res);
  };
 }
 @Bean static JdbcUserDetailsManager accounts(DataSource ds){return new Accounts(ds);}
 static void headers(org.springframework.security.config.annotation.web.configurers.HeadersConfigurer<HttpSecurity> h){
  h.contentSecurityPolicy(c->c.policyDirectives("default-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")).referrerPolicy(r->r.policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN));
 }
 @Bean ApplicationRunner init(JdbcUserDetailsManager users){return args->{
  if(!users.userExists("admin"))add(new Account("admin",System.getenv("MFT_ADMIN_PASSWORD"),"ADMIN"),users);
 };}
 record Account(String name,String password,String role){}
 static void check(boolean ok){if(!ok)throw new ResponseStatusException(BAD_REQUEST);}
 void add(Account a,JdbcUserDetailsManager users){
  check(a.name.matches("[a-z][a-z0-9_-]{2,39}")&&Set.of("ADMIN","OPERATOR","VIEWER","CLIENT").contains(a.role)&&!users.userExists(a.name));
  if(!a.name.equals("admin"))Accounts.policy(a.name,a.password);else check(a.password!=null&&a.password.length()>=12&&a.password.getBytes().length<=72);
  if(engines.getIfAvailable()!=null&&engines.getObject().catalog!=null)engines.getObject().catalog.audit("Create user","Users",a.name+" · "+a.role);
  users.createUser(User.withUsername(a.name).password("{bcrypt}"+new BCryptPasswordEncoder().encode(a.password)).roles(a.role).build());
 }
 @org.springframework.beans.factory.annotation.Autowired org.springframework.beans.factory.ObjectProvider<JdbcUserDetailsManager> managers;
 @org.springframework.beans.factory.annotation.Autowired JdbcTemplate db;
 @PostMapping("/api/users") void create(@RequestBody Account a){add(a,managers.getObject());}
 @GetMapping("/api/users") Object list(){return db.queryForList("select u.username as USERNAME,authority as AUTHORITY,enabled as ENABLED,case when f.locked_until>? then 1 else 0 end as LOCKED from users u join authorities a on u.username=a.username left join login_failures f on f.username=u.username order by u.username",System.currentTimeMillis());}
 @PostMapping("/api/users/{name}") void toggle(@PathVariable String name,Authentication auth){
  check(!name.equals("admin")&&!name.equals(auth.getName()));
  db.update("update users set enabled=case when enabled=1 then 0 else 1 end where username=?",name);
  engines.getObject().catalog.audit("Enable or disable user","Users",name);
 }
 @org.springframework.beans.factory.annotation.Autowired org.springframework.beans.factory.ObjectProvider<Engine> engines;
 @GetMapping("/api") Object state(Authentication a,CsrfToken t){
  var all=new HashMap<String,Object>(Map.of("name",a.getName(),"role",a.getAuthorities().stream().map(x->x.getAuthority()).filter(x->x.startsWith("ROLE_")).findFirst().orElseThrow().substring(5),"company",a.getPrincipal() instanceof Entra.Person,"token",t.getToken(),
  "listeners",Set.copyOf(engines.getObject().runner.listening),
  "attention",db.queryForObject("select count(*) from transfer_jobs where state in ('DEAD','REVIEW','RETRY')",Integer.class),
  "routes",db.queryForList("select ID,SOURCE,DEST,TARGETS,MODE,MARKER_REQUIRED,VERSION_FILES,RELAY_CHUNKS,PRIORITY,OPTIONS_DATA,RATE_KIB,SECONDS,ACTIVE,DUE,MASK,DISPOSITION,WATCH_ARRIVALS,CRON_EXPR,ZONE_ID,START_ON,END_ON,BLOCKED_UNTIL,LAST_FAULT from routes where retired=0 order by id desc"),
  "events",db.queryForList("select top 100 * from events order by id desc"),
  "queues",db.queryForList("select queue as QUEUE,count(*) DEPTH from messages group by queue"),
  "hours",db.queryForList("select floor(stamp/3600000.0) HR,status as STATUS,count(*) TOTAL,sum(bytes) VOLUME from events where stamp>=? group by floor(stamp/3600000.0),status", (System.currentTimeMillis()/3600000-23)*3600000)));
  all.put("offline",Agents.offline(db));all.put("suggested",db.queryForObject("select count(*) from ai_suggestions where state='PENDING' and stamp>?",Integer.class,System.currentTimeMillis()-Assistant.FRESH));return all;
 }
}
