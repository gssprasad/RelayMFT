package mft;

import java.util.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.cert.CertificateFactory;
import javax.net.ssl.*;
import org.springframework.web.bind.annotation.*;
import static mft.App.check;

@RestController
@RequestMapping("/api/certificates")
class Certificates {
 final Engine engine;
 Certificates(Engine engine){this.engine=engine;}
 record Entry(String id,String category,String base64,String password){}
 record Info(String id,String category,String subject,String issuer,String fingerprint,long from,long expires){}
 static Info info(String id,String category,X509Certificate cert)throws Exception{
  return new Info(id,category,cert.getSubjectX500Principal().getName(),cert.getIssuerX500Principal().getName(),
    FileOps.hash(cert.getEncoded()),cert.getNotBefore().getTime(),cert.getNotAfter().getTime());
 }
 static X509Certificate parse(byte[] bytes)throws Exception{
  return (X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(bytes));
 }
 static KeyStore store(Entry entry)throws Exception{
  byte[] bytes=Base64.getDecoder().decode(entry.base64);
  var ks=KeyStore.getInstance("PKCS12");
  if(entry.category.equals("trust")){
   ks.load(null,null);ks.setCertificateEntry("trust",parse(bytes));
  }else{
   ks.load(new ByteArrayInputStream(bytes),entry.password.toCharArray());
   check(ks.size()==1);
   var alias=ks.aliases().nextElement();
   check(ks.getKey(alias,entry.password.toCharArray()) instanceof PrivateKey);
  }
  return ks;
 }
 static X509Certificate leaf(KeyStore store)throws Exception{return (X509Certificate)store.getCertificate(store.aliases().nextElement());}
 static Entry load(Engine e,String id,String category)throws Exception{
  var bytes=e.db.queryForObject("select cert_data from cert_store where cert_id=? and category=?",(rs,n)->rs.getBytes(1),id,category);
  return e.catalog.json.readValue(e.jobs.crypt("tls/"+id,bytes,false),Entry.class);
 }
 static SSLContext context(Engine e,Map<String,String> settings)throws Exception{
  String ca=settings.get("TRUST_ID"),identity=settings.get("IDENTITY_ID");
  if(ca==null&&identity==null)return null;
  TrustManager[] trust=null;KeyManager[] keys=null;
  if(ca!=null){
   var ks=store(load(e,ca,"trust"));leaf(ks).checkValidity();
   var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(ks);trust=tm.getTrustManagers();
  }
  if(identity!=null){
   var entry=load(e,identity,"identity");var ks=store(entry);leaf(ks).checkValidity();
   var km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(ks,entry.password.toCharArray());keys=km.getKeyManagers();
  }
  var context=SSLContext.getInstance("TLS");context.init(keys,trust,null);return context;
 }
 @GetMapping List<Info> list()throws Exception{
  var result=new ArrayList<Info>();
  for(var row:engine.db.queryForList("select cert_id,category from cert_store order by cert_id")){
   var id=row.get("CERT_ID").toString();var type=row.get("CATEGORY").toString();
   result.add(info(id,type,leaf(store(load(engine,id,type)))));
  }
  var gateway=Path.of("/run/relay/gateway.crt");
  if(Files.isRegularFile(gateway))result.add(info("client-gateway","gateway",parse(Files.readAllBytes(gateway))));
  return result;
 }
 @PostMapping void add(@RequestBody Entry entry)throws Exception{
  synchronized(engine){
   Catalog.valid(entry.id);
   check(!entry.id.equals("client-gateway")&&Set.of("trust","identity").contains(entry.category)&&entry.base64!=null&&entry.base64.length()<350000);
   try{
    if(entry.category.equals("identity"))check(entry.password!=null&&!entry.password.isBlank());
    var certificate=leaf(store(entry));certificate.checkValidity();
    if(entry.category.equals("trust")){
     byte[] raw=Base64.getDecoder().decode(entry.base64);
     check(!new String(raw,java.nio.charset.StandardCharsets.US_ASCII).contains("PRIVATE KEY"));
    }
   }catch(Exception bad){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);}
   Catalog.conflict(engine.db.queryForObject("select count(*) from cert_store where cert_id=?",Integer.class,entry.id)>0);
   byte[] sealed=engine.jobs.crypt("tls/"+entry.id,engine.catalog.json.writeValueAsBytes(entry),true);
   engine.tx.executeWithoutResult(s->{
    engine.db.update("insert into cert_store(cert_id,category,cert_data) values(?,?,?)",entry.id,entry.category,sealed);
    engine.catalog.audit("Import certificate",entry.id);
   });
  }
 }
 @PostMapping("/{id}/delete") void remove(@PathVariable String id){
  synchronized(engine){
   for(String server:engine.db.queryForList("select server_id from relay_servers",String.class)){
    var settings=engine.catalog.profile(server).config();
    Catalog.conflict(id.equals(settings.get("TRUST_ID"))||id.equals(settings.get("IDENTITY_ID")));
   }
   engine.tx.executeWithoutResult(s->{
    check(engine.db.update("delete from cert_store where cert_id=?",id)==1);engine.catalog.audit("Remove certificate",id);
   });
  }
 }
}
