package mft;

import java.util.*;
import java.security.*;
import java.nio.file.*;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.operator.jcajce.*;
import org.bouncycastle.bcpg.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:pgptest;MODE=MSSQLServer","relay.scheduler=false"})
class OpenPgpTest {
 @Autowired Engine e;
 @Autowired OpenPgp pgp;
 @BeforeEach void login(){
  org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
   new org.springframework.security.authentication.TestingAuthenticationToken("qa",""));
 }
 @AfterEach void cleanup(){org.springframework.security.core.context.SecurityContextHolder.clearContext();}
 OpenPgp.Entry key(String id,String type,byte[] bytes,String pass){
  return new OpenPgp.Entry(id,type,Base64.getEncoder().encodeToString(bytes),pass);
 }
 @Test void roundTrip()throws Exception{
  var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);
  var pair=new JcaPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL,generator.generateKeyPair(),new Date());
  var sha=new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
  var secret=new PGPSecretKey(PGPSignature.POSITIVE_CERTIFICATION,pair,"Relay test",sha,null,null,
    new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL,HashAlgorithmTags.SHA256),null);
  pgp.add(key("recipient","public",secret.getPublicKey().getEncoded(),""));
  pgp.add(key("local","private",secret.getEncoded(),""));
  assertThrows(Exception.class,()->pgp.add(key("wrong","public",secret.getEncoded(),"")));
  assertThrows(Exception.class,()->e.create(new Engine.RouteSpec("file:pgp-a","file:pgp-b","PGP_ENCRYPT:local",1)));
  e.create(new Engine.RouteSpec("file:pgp-a","file:pgp-b","PGP_ENCRYPT:recipient",1));
  assertThrows(Exception.class,()->pgp.remove("recipient"));
  var input=new byte[1049000];new SecureRandom().nextBytes(input);
  var encrypted=e.transform(input,"PGP_ENCRYPT:recipient");
  assertArrayEquals(input,e.transform(encrypted,"PGP_DECRYPT:local"));
  encrypted[encrypted.length-5]^=1;
  assertThrows(Exception.class,()->e.transform(encrypted,"PGP_DECRYPT:local"));
  assertThrows(Exception.class,()->e.transform(input,"PGP_DECRYPT:local"));
  assertEquals(2,pgp.list().size());
 }
 @Test @EnabledIfEnvironmentVariable(named="RELAY_GPG_TEST",matches="true")
 void gnuPg()throws Exception{
  var dir=Path.of("/pgtest");
  byte[] data=Files.readAllBytes(dir.resolve("original.bin")),priv=Files.readAllBytes(dir.resolve("private.asc"));
  assertThrows(Exception.class,()->pgp.add(key("bad-pass","private",priv,"wrong")));
  pgp.add(key("gnu-pub","public",Files.readAllBytes(dir.resolve("public.asc")),""));
  pgp.add(key("gnu-secret","private",priv,Files.readString(dir.resolve("pass")).strip()));
  assertArrayEquals(data,e.transform(Files.readAllBytes(dir.resolve("partner.asc")),"PGP_DECRYPT:gnu-secret"));
  var binary=PGPUtil.getDecoderStream(Files.newInputStream(dir.resolve("partner.asc"))).readAllBytes();
  binary[binary.length-1]^=1;
  assertThrows(Exception.class,()->e.transform(binary,"PGP_DECRYPT:gnu-secret"));
  Files.write(dir.resolve("relay.pgp"),e.transform(data,"PGP_ENCRYPT:gnu-pub"));
 }
}
