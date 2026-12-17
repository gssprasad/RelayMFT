package mft;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import jakarta.servlet.http.*;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.event.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static mft.App.check;

final class Accounts extends JdbcUserDetailsManager {
 static final int LIMIT=5;
 static final long WINDOW=900_000L;
 static final String STAMP="relay.stamp";
 record Seen(String stamp,long until){}
 final JdbcTemplate db;
 final Map<String,Seen> stamps=new ConcurrentHashMap<>();
 Accounts(DataSource source){super(source);db=new Database.Template(source);}
 @Override public UserDetails loadUserByUsername(String name){
  var user=super.loadUserByUsername(name);
  boolean locked=db.queryForObject("select count(*) from login_failures where username=? and locked_until>?",Integer.class,user.getUsername(),System.currentTimeMillis())>0;
  return locked?User.withUserDetails(user).accountLocked(true).build():user;
 }
 void audit(String actor,String action,String item){
  db.update("insert into file_audit(stamp,actor,operation,endpoint,item,sha256) values(?,?,?,'Sign-in',?,'')",System.currentTimeMillis(),actor,action,item);
 }
 void failed(String name){
  if(name==null||name.length()>50||!userExists(name)||db.queryForObject("select count(*) from transfer_agents where agent_name=?",Integer.class,name)>0)return;
  long now=System.currentTimeMillis();
  if(db.update("update login_failures set failures=case when first_at<? then 1 else failures+1 end,first_at=case when first_at<? then ? else first_at end where username=?",now-WINDOW,now-WINDOW,now,name)==0)
   try{db.update("insert into login_failures(username,failures,first_at,locked_until) values(?,1,?,0)",name,now);}
   catch(org.springframework.dao.DuplicateKeyException raced){db.update("update login_failures set failures=failures+1 where username=?",name);}
  audit(name,"Sign-in failed","");
  if(db.update("update login_failures set locked_until=?,failures=0,first_at=0 where username=? and failures>=?",now+WINDOW,name,LIMIT)>0)audit(name,"Account locked","15 minutes");
 }
 void clear(String name){db.update("delete from login_failures where username=?",name);}
 String stamp(String name){
  var rows=db.queryForList("select password from users where username=? and enabled=1",String.class,name);
  try{return rows.isEmpty()?null:FileOps.hash(rows.getFirst().getBytes(java.nio.charset.StandardCharsets.UTF_8));}catch(Exception ex){throw new IllegalStateException(ex);}
 }
 boolean current(HttpSession session,String name){
  long now=System.currentTimeMillis();
  var seen=stamps.get(name);
  if(seen==null||seen.until<now){seen=new Seen(Objects.toString(stamp(name),""),now+5000);stamps.put(name,seen);}
  return !seen.stamp.isEmpty()&&seen.stamp.equals(session.getAttribute(STAMP));
 }
 void begin(HttpSession session,String name){session.setAttribute(STAMP,stamp(name));stamps.remove(name);}
 static void policy(String name,String password){
  check(password!=null&&password.length()>=12&&password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=72&&!password.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT)));
 }
 void store(String name,String password){
  policy(name,password);
  check(db.update("update users set password=? where username=?","{bcrypt}"+new BCryptPasswordEncoder().encode(password),name)==1);
  clear(name);stamps.remove(name);
 }
 UserDetails partner(String name){
  if(name==null||name.length()>50)return null;
  try{
   var user=loadUserByUsername(name);
   return user.isEnabled()&&user.isAccountNonLocked()&&user.getAuthorities().stream().anyMatch(a->a.getAuthority().equals("ROLE_CLIENT"))?user:null;
  }catch(UsernameNotFoundException missing){return null;}
 }
 static final String DECOY=new BCryptPasswordEncoder().encode("decoy");
 boolean partner(String name,String password){
  var user=partner(name);
  boolean ok=password!=null&&password.length()<=200&&new BCryptPasswordEncoder().matches(password,user==null?DECOY:user.getPassword().substring("{bcrypt}".length()))&&user!=null;
  if(ok)clear(name);else if(user!=null)failed(name);
  return ok;
 }
 void change(String name,String old,String next){
  if(loadUserByUsername(name) instanceof UserDetails user&&!user.isAccountNonLocked())throw new ResponseStatusException(HttpStatus.LOCKED);
  String saved=db.queryForObject("select password from users where username=?",String.class,name);
  if(old==null||!new BCryptPasswordEncoder().matches(old,saved.substring("{bcrypt}".length()))){failed(name);throw new ResponseStatusException(HttpStatus.FORBIDDEN);}
  check(!old.equals(next));store(name,next);audit(name,"Password changed","");
 }
 jakarta.servlet.Filter sessions(){
  return (req,res,chain)->{
   var request=(HttpServletRequest)req;var auth=SecurityContextHolder.getContext().getAuthentication();var session=request.getSession(false);
   if(session!=null&&auth!=null&&auth.isAuthenticated()&&auth.getPrincipal() instanceof UserDetails&&!current(session,auth.getName())){
    session.invalidate();SecurityContextHolder.clearContext();((HttpServletResponse)res).sendRedirect("/login?error=ended");return;
   }
   chain.doFilter(req,res);
  };
 }
}

@RestController
class AccountApi {
 final Accounts accounts;
 AccountApi(JdbcUserDetailsManager accounts){this.accounts=(Accounts)accounts;}
 record Change(String current,String password){}
 @PostMapping({"/api/password","/client/password"}) void own(@RequestBody Change c,Authentication auth,HttpServletRequest request){
  check(!(auth.getPrincipal() instanceof Entra.Person));
  accounts.change(auth.getName(),c.current,c.password);
  var session=request.getSession(false);if(session!=null)accounts.begin(session,auth.getName());
 }
 @PostMapping("/api/users/{name}/password") void reset(@PathVariable String name,@RequestBody Change c,Authentication auth){
  check(accounts.userExists(name)&&!name.equals(auth.getName()));
  accounts.store(name,c.password);accounts.audit(auth.getName(),"Password reset",name);
 }
 @EventListener void wrong(AuthenticationFailureBadCredentialsEvent event){accounts.failed(event.getAuthentication().getName());}
 @EventListener void right(AuthenticationSuccessEvent event){accounts.clear(event.getAuthentication().getName());}
 @EventListener void signedIn(InteractiveAuthenticationSuccessEvent event){accounts.audit(event.getAuthentication().getName(),"Sign in",event.getAuthentication().getPrincipal() instanceof Entra.Person?"Microsoft Entra":"Console");}
}
