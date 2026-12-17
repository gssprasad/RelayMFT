package mft;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.*;
import java.util.*;
import com.fasterxml.jackson.annotation.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import static mft.App.check;

@JsonIgnoreProperties(ignoreUnknown=true)
record RouteOptions(String onExists,Integer settleSeconds,boolean text,String sourceCharset,String destCharset,String lineEnding,
  String split,String splitValue,boolean merge,String joinWith,boolean plainMq,String onSuccess,String onFailure,boolean subfolders,String keepDelimiter,String beforeCall,boolean mftProperties){
 static final ObjectMapper JSON=new ObjectMapper();
 static final RouteOptions NONE=new RouteOptions(null,null,false,null,null,null,null,null,false,null,false,null,null,false,null,null,false);
 static final int MAX_PARTS=9999;
 static long patience=20_000;
 RouteOptions{
  onExists=blank(onExists)?"ERROR":onExists;
  settleSeconds=settleSeconds==null?2:settleSeconds;
  sourceCharset=blank(sourceCharset)?"UTF-8":sourceCharset;
  destCharset=blank(destCharset)?"UTF-8":destCharset;
  lineEnding=blank(lineEnding)?"KEEP":lineEnding;
  split=blank(split)?"NONE":split;
  splitValue=splitValue==null?"":splitValue;
  joinWith=joinWith==null?"":joinWith;
  onSuccess=blank(onSuccess)?null:onSuccess;
  onFailure=blank(onFailure)?null:onFailure;
  keepDelimiter=blank(keepDelimiter)?"NONE":keepDelimiter;
  beforeCall=blank(beforeCall)?null:beforeCall;
 }
 static boolean blank(String s){return s==null||s.isBlank();}
 static RouteOptions of(Map<String,Object> route){
  Object raw=route.get("OPTIONS_DATA");
  if(raw==null)return NONE;
  try{return JSON.readValue(raw.toString(),RouteOptions.class);}catch(Exception bad){throw new IllegalStateException("Unreadable route options",bad);}
 }
 String json(){try{return JSON.writeValueAsString(this);}catch(Exception ex){throw new IllegalStateException(ex);}}
 boolean overwrite(){return onExists.equals("OVERWRITE");}
 void validate(String source,List<String> targets,String mode,boolean chunks,Engine e){
  boolean toQueues=targets.stream().allMatch(ChunkTransfer::broker);
  check(Set.of("ERROR","OVERWRITE").contains(onExists)&&(!overwrite()||targets.stream().allMatch(Catalog::folder)));
  check(settleSeconds>=0&&settleSeconds<=3600);
  check(Set.of("KEEP","LF","CRLF").contains(lineEnding)&&Set.of("NONE","SIZE","DELIMITER","PATTERN").contains(split)&&Set.of("NONE","BEFORE","AFTER").contains(keepDelimiter));
  if(text){
   check(mode.equals("PLAIN")&&!chunks);
   try{check(Charset.forName(sourceCharset).newDecoder()!=null&&Charset.forName(destCharset).canEncode());}
   catch(IllegalArgumentException unknown){check(false);}
  }
  if(!split.equals("NONE")){
   check(toQueues&&!chunks&&!mode.equals("ENCRYPT")&&!mode.startsWith("PGP_ENCRYPT"));
   if(split.equals("SIZE"))check(splitValue.matches("[1-9][0-9]{0,7}")&&Integer.parseInt(splitValue)<=FileOps.MAX);
   else if(split.equals("PATTERN")){
    check(!splitValue.isEmpty()&&splitValue.length()<=200);
    try{check(!java.util.regex.Pattern.compile(splitValue).matcher("").matches());}catch(java.util.regex.PatternSyntaxException bad){check(false);}
   }
   else check(bytes(splitValue).length>0&&bytes(splitValue).length<=64);
  }
  check(!merge||ChunkTransfer.broker(source)&&!mode.equals("DECRYPT")&&!mode.startsWith("PGP_DECRYPT"));
  check(bytes(joinWith).length<=64);
  check(!subfolders||source.matches("(file|sftp):.*")&&targets.stream().allMatch(t->t.matches("(file|sftp):.*")));
  check(!plainMq&&!mftProperties||targets.stream().allMatch(t->t.startsWith("ibm:")));
  check(!(plainMq&&mftProperties)&&!(mftProperties&&chunks));
  for(String hook:new String[]{onSuccess,onFailure,beforeCall})if(hook!=null)check(e.notices.usable(hook));
 }
 static byte[] bytes(String value){
  if(value.matches("0x([0-9a-fA-F]{2})+"))return HexFormat.of().parseHex(value.substring(2));
  var out=new StringBuilder();
  for(int i=0;i<value.length();i++){
   char c=value.charAt(i);
   if(c!='\\'||i+1==value.length()){out.append(c);continue;}
   char n=value.charAt(++i);
   switch(n){case 'n'->out.append('\n');case 'r'->out.append('\r');case 't'->out.append('\t');case '\\'->out.append('\\');default->out.append('\\').append(n);}
  }
  return out.toString().getBytes(StandardCharsets.UTF_8);
 }
 byte[] convert(byte[] input,boolean queue)throws CharacterCodingException{
  var decoder=Charset.forName(sourceCharset).newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
  String value=decoder.decode(ByteBuffer.wrap(input)).toString();
  if(!lineEnding.equals("KEEP"))value=value.replaceAll("\r\n|[\n\r\u0085]",lineEnding.equals("LF")?"\n":"\r\n");
  var encoder=(queue?StandardCharsets.UTF_8:Charset.forName(destCharset)).newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
  var encoded=encoder.encode(CharBuffer.wrap(value));
  byte[] result=new byte[encoded.remaining()];encoded.get(result);return result;
 }
 List<byte[]> parts(byte[] data){
  if(split.equals("NONE"))return List.of(data);
  var result=new ArrayList<byte[]>();
  int from=0;
  if(split.equals("SIZE")){
   int size=Integer.parseInt(splitValue);
   for(;from<data.length;from+=size){room(result);result.add(Arrays.copyOfRange(data,from,Math.min(data.length,from+size)));}
  }else{
   byte[] mark=split.equals("PATTERN")?null:bytes(splitValue);
   var matcher=mark==null?java.util.regex.Pattern.compile(splitValue).matcher(new Patience(new String(data,StandardCharsets.ISO_8859_1))):null;
   for(int i=0;mark==null||i+mark.length<=data.length;){
    int at=i,end;
    if(mark==null){
     if(!matcher.find())break;
     at=matcher.start();end=matcher.end();
     if(at==end)throw new IllegalStateException("The split pattern matched nothing");
    }else{
     if(!Arrays.equals(data,i,i+mark.length,mark,0,mark.length)){i++;continue;}
     end=i+mark.length;
    }
    int stop=keepDelimiter.equals("AFTER")?end:at,next=keepDelimiter.equals("BEFORE")?at:end;
    if(!keepDelimiter.equals("BEFORE")||stop>from){room(result);result.add(Arrays.copyOfRange(data,from,stop));}
    from=next;i=end;
   }
   if(from<data.length){room(result);result.add(Arrays.copyOfRange(data,from,data.length));}
  }
  return result.isEmpty()?List.of(new byte[0]):result;
 }
 private static final class Patience implements CharSequence {
  final CharSequence text;final long limit=System.nanoTime()+patience*1_000_000L;int reads;
  Patience(CharSequence text){this.text=text;}
  public char charAt(int i){if((++reads&0xffff)==0&&System.nanoTime()>limit)throw new IllegalStateException("The split pattern takes too long on this file");return text.charAt(i);}
  public int length(){return text.length();}
  public CharSequence subSequence(int from,int to){return text.subSequence(from,to);}
  public String toString(){return text.toString();}
 }
 private static void room(List<byte[]> parts){if(parts.size()>=MAX_PARTS)throw new IllegalStateException("File splits into more than "+MAX_PARTS+" messages");}
 static byte[] join(List<byte[]> parts,byte[] mark){
  var out=new ByteArrayOutputStream();
  for(int i=0;i<parts.size();i++){if(i>0)out.writeBytes(mark);out.writeBytes(parts.get(i));}
  return out.toByteArray();
 }
}
