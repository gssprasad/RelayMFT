package mft;

import java.util.*;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payload-keys")
class PayloadKeys {
 final Engine e;
 PayloadKeys(Engine engine){e=engine;}
 record NewKey(String label){}
 record Metadata(String label,long created,boolean active){}
 @GetMapping List<Metadata> list(){
  return e.db.query("select label,created_ms from payload_keys order by key_no desc",
   (r,i)->new Metadata(r.getString(1),r.getLong(2),i==0));
 }
 @PostMapping void rotate(@RequestBody NewKey request)throws Exception{
  Catalog.valid(request.label);
  byte[] raw=new SecureRandom().generateSeed(32);
  byte[] sealed;
  try{sealed=e.jobs.crypt("payload/"+request.label,raw,true);}finally{Arrays.fill(raw,(byte)0);}
  e.tx.executeWithoutResult(s->{
   e.db.update("insert into payload_keys(label,created_ms,sealed) values(?,?,?)",request.label,System.currentTimeMillis(),sealed);
   e.catalog.audit("Activate payload key",request.label);
  });
 }
 static final long MAGIC=0x524c594b45593031L;
 static final int OVERHEAD=44;
 static byte[] apply(Engine e,byte[] data,boolean encrypt,boolean chunk,byte[] nonce)throws Exception{
  if(!encrypt&&(data.length<OVERHEAD||ByteBuffer.wrap(data).getLong()!=MAGIC))return null;
  var rows=encrypt?e.db.queryForList("select top 1 key_no,label,sealed from payload_keys order by key_no desc"):
   e.db.queryForList("select key_no,label,sealed from payload_keys where key_no=?",ByteBuffer.wrap(data).getLong(8));
  if(rows.isEmpty()){
   if(encrypt)return null;
   throw new java.security.GeneralSecurityException("Unknown payload key");
  }
  var row=rows.getFirst();
  var header=ByteBuffer.allocate(16).putLong(MAGIC).putLong(((Number)row.get("KEY_NO")).longValue()).array();
  var iv=encrypt?nonce:Arrays.copyOfRange(data,16,28);
  byte[] key=e.jobs.crypt("payload/"+row.get("LABEL"),(byte[])row.get("SEALED"),false);
  try{
   var cipher=Cipher.getInstance("AES/GCM/NoPadding");
   cipher.init(encrypt?Cipher.ENCRYPT_MODE:Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
   cipher.updateAAD(header);cipher.updateAAD(new byte[]{(byte)(chunk?1:0)});
   return encrypt?ByteBuffer.allocate(data.length+OVERHEAD).put(header).put(iv).put(cipher.doFinal(data)).array():cipher.doFinal(data,28,data.length-28);
  }finally{Arrays.fill(key,(byte)0);}
 }
 static byte[] chunk(Engine e,byte[] data,boolean encrypt)throws Exception{
  var result=apply(e,data,encrypt,true,encrypt?new SecureRandom().generateSeed(12):null);
  return result==null?e.jobs.crypt("mq-wire/v1",data,encrypt):result;
 }
}
