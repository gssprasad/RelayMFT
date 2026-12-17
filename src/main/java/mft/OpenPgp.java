package mft;

import java.io.*;
import java.util.*;
import java.security.SecureRandom;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.operator.jcajce.*;
import org.springframework.web.bind.annotation.*;
import static mft.App.check;

@RestController
class OpenPgp {
 static final BouncyCastleProvider BC=new BouncyCastleProvider();
 final Engine engine;
 OpenPgp(Engine engine){this.engine=engine;}
 record Entry(String id,String kind,String base64,String password){}
 record Info(String id,String kind,String fingerprint,long created){}
 record Material(PGPPublicKey primary,List<PGPPublicKey> recipients,Map<Long,PGPPrivateKey> secrets){}
 static boolean current(PGPPublicKey key){
  long age=System.currentTimeMillis()-key.getCreationTime().getTime();
  return !key.hasRevocation()&&age>=0&&(key.getValidSeconds()==0||age/1000<key.getValidSeconds());
 }
 static boolean usable(PGPPublicKey primary,PGPPublicKey key)throws Exception{
  if(!current(primary)||!current(key)||!key.isEncryptionKey()||key.getBitStrength()<224)return false;
  if((key.getAlgorithm()==1||key.getAlgorithm()==2)&&key.getBitStrength()<2048)return false;
  if(key.isMasterKey()){
   var userIds=key.getUserIDs();
   boolean certified=false;
   while(userIds.hasNext()){
    String uid=userIds.next();
    var certifications=key.getSignaturesForID(uid);
    while(certifications.hasNext()){
     var sig=certifications.next();
     if(!sig.isCertification()||sig.getKeyID()!=key.getKeyID())continue;
     sig.init(new JcaPGPContentVerifierBuilderProvider().setProvider(BC),key);
     if(!sig.verifyCertification(uid,key))continue;
     var flags=sig.getHashedSubPackets();
     if(flags!=null&&flags.hasSubpacket(27)&&(flags.getKeyFlags()&12)==0)return false;
     certified=true;
    }
   }
   return certified;
  }
  var signatures=key.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
  while(signatures.hasNext()){
   var sig=signatures.next();
   sig.init(new JcaPGPContentVerifierBuilderProvider().setProvider(BC),primary);
   if(!sig.verifyCertification(primary,key))continue;
   var sub=sig.getHashedSubPackets();
   if(sub!=null&&sub.hasSubpacket(27)&&(sub.getKeyFlags()&12)==0)continue;
   return true;
  }
  return false;
 }
 static Material parse(Entry entry)throws Exception{
  var decoder=PGPUtil.getDecoderStream(new ByteArrayInputStream(Base64.getDecoder().decode(entry.base64)));
  var packets=new PGPObjectFactory(decoder,new JcaKeyFingerprintCalculator());
  var ring=packets.nextObject();
  check(packets.nextObject()==null);
  List<PGPPublicKey> keys=new ArrayList<>();
  Map<Long,PGPPrivateKey> secrets=new HashMap<>();
  if(entry.kind.equals("public")){
   check(ring instanceof PGPPublicKeyRing);
   ((PGPPublicKeyRing)ring).getPublicKeys().forEachRemaining(keys::add);
  }else{
   check(entry.kind.equals("private")&&ring instanceof PGPSecretKeyRing);
   var chars=Objects.toString(entry.password,"").toCharArray();
   try{
    var unlock=new JcePBESecretKeyDecryptorBuilder().setProvider(BC).build(chars);
    for(var key:(PGPSecretKeyRing)ring){
     keys.add(key.getPublicKey());
     if(!key.isPrivateKeyEmpty()&&key.getPublicKey().isEncryptionKey())
      secrets.put(key.getKeyID(),key.extractPrivateKey(unlock));
    }
   }finally{Arrays.fill(chars,'\0');}
   check(!secrets.isEmpty());
  }
  var primary=keys.getFirst();
  check(primary.isMasterKey());
  var recipients=new ArrayList<PGPPublicKey>();
  if(entry.kind.equals("public")){
   for(var key:keys)if(usable(primary,key))recipients.add(key);
   check(!recipients.isEmpty());
  }
  return new Material(primary,recipients,secrets);
 }
 @GetMapping("/api/pgp-options") List<Info> list(){
  return engine.db.query("select key_id,kind,fingerprint,created_ms from pgp_keys order by key_id",
   (rs,i)->new Info(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4)));
 }
 @PostMapping("/api/pgp-keys") void add(@RequestBody Entry entry)throws Exception{
  Catalog.valid(entry.id);
  check(entry.base64!=null&&entry.base64.length()<=350000&&Set.of("public","private").contains(entry.kind));
  Material parsed;
  try{parsed=parse(entry);}catch(Exception invalid){throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);}
  var fingerprint=HexFormat.of().withUpperCase().formatHex(parsed.primary.getFingerprint());
  var sealed=engine.jobs.crypt("openpgp/"+entry.id,engine.catalog.json.writeValueAsBytes(entry),true);
  synchronized(engine){
   Catalog.conflict(engine.db.queryForObject("select count(*) from pgp_keys where key_id=?",Integer.class,entry.id)>0);
   engine.tx.executeWithoutResult(s->{
    engine.db.update("insert into pgp_keys(key_id,kind,fingerprint,created_ms,sealed) values(?,?,?,?,?)",entry.id,entry.kind,fingerprint,System.currentTimeMillis(),sealed);
    engine.catalog.audit("Import PGP "+entry.kind,entry.id);
   });
  }
 }
 @PostMapping("/api/pgp-keys/{id}/delete") void remove(@PathVariable String id){
  Catalog.valid(id);
  synchronized(engine){
   Catalog.conflict(engine.db.queryForObject("select count(*) from routes where retired=0 and mode in (?,?)",Integer.class,"PGP_ENCRYPT:"+id,"PGP_DECRYPT:"+id)>0);
   engine.tx.executeWithoutResult(s->{
    check(engine.db.update("delete from pgp_keys where key_id=?",id)==1);
    engine.catalog.audit("Remove PGP key",id);
   });
  }
 }
 static Material load(Engine e,String mode)throws Exception{
  check(mode.matches("PGP_(ENCRYPT|DECRYPT):[a-z0-9][a-z0-9_-]{0,31}"));
  String id=mode.split(":")[1],kind=mode.startsWith("PGP_ENCRYPT:")?"public":"private";
  var rows=e.db.query("select sealed from pgp_keys where key_id=? and kind=?",(rs,n)->rs.getBytes(1),id,kind);
  check(rows.size()==1);
  var entry=e.catalog.json.readValue(e.jobs.crypt("openpgp/"+id,rows.getFirst(),false),Entry.class);
  check(id.equals(entry.id)&&kind.equals(entry.kind));
  return parse(entry);
 }
 static byte[] apply(Engine e,String mode,byte[] bytes)throws Exception{
  var key=load(e,mode);
  return mode.startsWith("PGP_ENCRYPT:")?encrypt(key,bytes):decrypt(key,bytes);
 }
 static byte[] encrypt(Material key,byte[] data)throws Exception{
  var recipient=key.recipients.getLast();
  var generator=new PGPEncryptedDataGenerator(new JcePGPDataEncryptorBuilder(PGPEncryptedData.AES_256)
   .setWithIntegrityPacket(true).setSecureRandom(new SecureRandom()).setProvider(BC));
  generator.addMethod(new JcePublicKeyKeyEncryptionMethodGenerator(recipient).setProvider(BC));
  var output=new ByteArrayOutputStream();
  try(var encrypted=generator.open(output,new byte[65536]);
      var literal=new PGPLiteralDataGenerator().open(encrypted,PGPLiteralData.BINARY,"",data.length,new Date(0))){
   literal.write(data);
  }
  return output.toByteArray();
 }
 static void stream(Engine e,String mode,InputStream in,long size,OutputStream out)throws Exception{
  var key=load(e,mode);
  if(mode.startsWith("PGP_ENCRYPT:")){
   var generator=new PGPEncryptedDataGenerator(new JcePGPDataEncryptorBuilder(PGPEncryptedData.AES_256).setWithIntegrityPacket(true).setSecureRandom(new SecureRandom()).setProvider(BC));
   generator.addMethod(new JcePublicKeyKeyEncryptionMethodGenerator(key.recipients.getLast()).setProvider(BC));
   try(var encrypted=generator.open(out,new byte[65536]);var literal=new PGPLiteralDataGenerator().open(encrypted,PGPLiteralData.BINARY,"",size,new Date(0))){in.transferTo(literal);}
   return;
  }
  long limit=Math.max(1_073_741_824L,Math.multiplyExact(size,50));
  var outer=packets(PGPUtil.getDecoderStream(in));
  Object first=outer.nextObject();
  if(first instanceof PGPMarker)first=outer.nextObject();
  check(first instanceof PGPEncryptedDataList);
  for(var packet:(PGPEncryptedDataList)first){
   if(!(packet instanceof PGPPublicKeyEncryptedData message))continue;
   var privateKey=key.secrets.get(message.getKeyID());
   if(privateKey==null)continue;
   check(message.isIntegrityProtected()||message.isAEAD());
   var clear=message.getDataStream(new JcePublicKeyDataDecryptorFactoryBuilder().setProvider(BC).build(privateKey));
   var inner=packets(clear);Object content=inner.nextObject();var compressed=content instanceof PGPCompressedData packed?packed:null;
   var body=compressed==null?inner:packets(new BufferedInputStream(compressed.getDataStream(),65536));
   if(compressed!=null)content=body.nextObject();
   check(content instanceof PGPLiteralData);
   var data=((PGPLiteralData)content).getInputStream();var block=new byte[65536];long total=0;
   for(int n;(n=data.read(block))>=0;){total+=n;if(total>limit)throw new PGPException("The decrypted content is unexpectedly large");out.write(block,0,n);}
   check(body.nextObject()==null&&(compressed==null||inner.nextObject()==null)&&(message.isAEAD()||message.verify())&&outer.nextObject()==null);
   return;
  }
  throw new PGPException("No matching decryption key");
 }
 static PGPObjectFactory packets(InputStream in){return new PGPObjectFactory(in,new JcaKeyFingerprintCalculator());}
 static byte[] decrypt(Material key,byte[] data)throws Exception{
  var outer=packets(PGPUtil.getDecoderStream(new ByteArrayInputStream(data)));
  Object first=outer.nextObject();
  if(first instanceof PGPMarker)first=outer.nextObject();
  check(first instanceof PGPEncryptedDataList);
  for(var packet:(PGPEncryptedDataList)first){
   if(!(packet instanceof PGPPublicKeyEncryptedData message))continue;
   var privateKey=key.secrets.get(message.getKeyID());
   if(privateKey==null)continue;
   check(message.isIntegrityProtected()||message.isAEAD());
   // AEAD authenticates during reads. Consume to EOF before releasing any literal data.
   var clear=message.getDataStream(new JcePublicKeyDataDecryptorFactoryBuilder().setProvider(BC).build(privateKey));
   var inner=packets(clear);
   Object content=inner.nextObject();
   if(content instanceof PGPCompressedData compressed){
    var expanded=compressed.getDataStream().readNBytes(FileOps.MAX+4097);
    check(expanded.length<=FileOps.MAX+4096&&inner.nextObject()==null);
    inner=packets(new ByteArrayInputStream(expanded));content=inner.nextObject();
   }
   check(content instanceof PGPLiteralData);
   var bytes=((PGPLiteralData)content).getInputStream().readNBytes(FileOps.MAX+1);
   check(bytes.length<=FileOps.MAX&&inner.nextObject()==null&&(message.isAEAD()||message.verify())&&outer.nextObject()==null);
   return bytes;
  }
  throw new PGPException("No matching decryption key");
 }
}
