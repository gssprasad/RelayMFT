package mft;

import java.util.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.*;

@Configuration
@ConditionalOnExpression("'${relay.entra.client-id:}'.length()>0")
class Entra {
 static final String UNTIL="relay.entra.until";
 static final List<String> ROLES=List.of("ADMIN","OPERATOR","VIEWER");
 @Value("${relay.entra.authority:https://login.microsoftonline.com}") String authority;
 @Value("${relay.entra.tenant:}") String tenant;
 @Value("${relay.entra.client-id:}") String client;
 @Value("${relay.entra.client-secret:}") String secret;
 @Value("${relay.public-url:}") String address;
 @Value("${relay.entra.session-hours:8}") int hours;
 @Value("${relay.entra.only:false}") boolean only;
 static final class Person extends DefaultOidcUser {
  final String name;
  Person(String name,String role,OidcIdToken token){super(Set.of(new SimpleGrantedAuthority("ROLE_"+role)),token);this.name=name;}
  @Override public String getName(){return name;}
 }
 @Bean ClientRegistrationRepository registrations(){
  if(!tenant.matches("[0-9a-fA-F-]{36}")||secret.isBlank()||hours<1||hours>24)throw new IllegalStateException("Set RELAY_ENTRA_TENANT to the directory (tenant) ID, RELAY_ENTRA_CLIENT_SECRET, and RELAY_ENTRA_SESSION_HOURS from 1 to 24");
  String base=authority+"/"+tenant;
  return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("entra").clientName("Microsoft").clientId(client).clientSecret(secret)
   .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
   .redirectUri((address.isBlank()?"{baseUrl}":address.replaceAll("/+$",""))+"/login/oauth2/code/{registrationId}").scope("openid","profile")
   .authorizationUri(base+"/oauth2/v2.0/authorize").tokenUri(base+"/oauth2/v2.0/token").jwkSetUri(base+"/discovery/v2.0/keys").issuerUri(base+"/v2.0").userNameAttributeName("sub").build());
 }
 static final class Forget implements OAuth2AuthorizedClientRepository {
  public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String id,Authentication who,HttpServletRequest request){return null;}
  public void saveAuthorizedClient(OAuth2AuthorizedClient client,Authentication who,HttpServletRequest request,HttpServletResponse response){}
  public void removeAuthorizedClient(String id,Authentication who,HttpServletRequest request,HttpServletResponse response){}
 }
 @Bean OAuth2AuthorizedClientRepository authorizedClients(){return new Forget();}
 static OidcUser person(OidcUserRequest request,String tenant){
  var token=request.getIdToken();
  var given=token.getClaimAsStringList("roles");
  String role=given==null?null:ROLES.stream().filter(r->given.stream().anyMatch(x->x.equalsIgnoreCase("Relay."+r))).findFirst().orElse(null);
  if(!tenant.equalsIgnoreCase(token.getClaimAsString("tid")))throw new OAuth2AuthenticationException(new OAuth2Error("wrong_tenant"));
  if(role==null)throw new OAuth2AuthenticationException(new OAuth2Error("no_role"));
  String name=Objects.toString(token.getClaimAsString("preferred_username"),"").toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}@._+-]","");
  if(!name.contains("@"))name="entra@"+Objects.toString(token.getClaimAsString("oid"),token.getSubject());
  return new Person(name.length()>60?name.substring(0,60):name,role,token);
 }
 void apply(HttpSecurity h,ClientRegistrationRepository registrations)throws Exception{
  var resolver=new DefaultOAuth2AuthorizationRequestResolver(registrations,"/oauth2/authorization");
  resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
  h.oauth2Login(o->o.loginPage("/login").authorizationEndpoint(a->a.authorizationRequestResolver(resolver)).authorizedClientRepository(new Forget())
   .userInfoEndpoint(u->u.oidcUserService(request->person(request,tenant)))
   .successHandler((req,res,auth)->{req.getSession().setAttribute(UNTIL,System.currentTimeMillis()+hours*3_600_000L);res.sendRedirect("/");})
   .failureHandler((req,res,ex)->{
    String code=ex instanceof OAuth2AuthenticationException known?known.getError().getErrorCode():"";
    org.slf4j.LoggerFactory.getLogger(Entra.class).warn("Microsoft sign-in failed: {} {}",code,ex.getMessage());
    res.sendRedirect("/login?error="+(code.equals("no_role")?"norole":"entra"));
   }));
 }
 static jakarta.servlet.Filter expiry(){
  return (req,res,chain)->{
   var session=((HttpServletRequest)req).getSession(false);var auth=SecurityContextHolder.getContext().getAuthentication();
   if(session!=null&&auth!=null&&auth.getPrincipal() instanceof Person&&!(session.getAttribute(UNTIL) instanceof Long until&&until>System.currentTimeMillis())){
    session.invalidate();SecurityContextHolder.clearContext();((HttpServletResponse)res).sendRedirect("/login?error=again");return;
   }
   chain.doFilter(req,res);
  };
 }
}
