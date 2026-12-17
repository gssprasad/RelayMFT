package mft;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.core.io.ClassPathResource;
import java.nio.charset.StandardCharsets;

@RestController
class Login {
 final org.springframework.beans.factory.ObjectProvider<Entra> entra;
 Login(org.springframework.beans.factory.ObjectProvider<Entra> entra){this.entra=entra;}
 @GetMapping(value="/login",produces="text/html")
 String page(CsrfToken csrf,@RequestParam(required=false) String error)throws Exception {
  String message=switch(error==null?"":error){
   case "expired" -> "Your sign-in form expired. Please sign in again.";
   case "ended" -> "Your session ended because your account or password changed. Please sign in again.";
   case "client" -> "This account uses the HTTPS client gateway on port 9443. Sign in there to access your files.";
   case "norole" -> "Your Microsoft account has no Relay role yet. Ask your administrator to assign one.";
   case "entra" -> "Microsoft sign-in did not finish. Try again, or contact your administrator.";
   case "again" -> "For security, please sign in with Microsoft again.";
   case "company" -> "Local sign-in is turned off for this account. Use Sign in with Microsoft.";
   default -> "Sign-in failed. Check your username and password. After 5 failed attempts the account is locked for 15 minutes.";
  };
  return new ClassPathResource("login.html").getContentAsString(StandardCharsets.UTF_8)
    .replace("{{token}}",csrf.getToken())
    .replace("{{company}}",entra.getIfAvailable()==null?"":"<a class='company' href='/oauth2/authorization/entra'>Sign in with Microsoft</a><p class='or'>or use a local account</p>")
    .replace("{{error}}",error==null?"":"<p class='warn' role='alert'>"+message+"</p>");
 }
}
