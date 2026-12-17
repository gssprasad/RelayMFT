package mft;

import java.io.*;
import org.springframework.context.annotation.*;
import org.springframework.core.convert.support.GenericConversionService;

@Configuration
class SharedSessions {
 static final ObjectInputFilter KNOWN=ObjectInputFilter.Config.createFilter("maxdepth=40;maxbytes=1048576;java.**;javax.security.**;org.springframework.security.**;org.springframework.util.**;mft.**;!*");
 static byte[] write(Object value){
  var bytes=new ByteArrayOutputStream();
  try(var out=new ObjectOutputStream(bytes)){out.writeObject(value);}catch(IOException ex){throw new IllegalStateException(ex);}
  return bytes.toByteArray();
 }
 static Object read(byte[] bytes){
  try(var in=new ObjectInputStream(new ByteArrayInputStream(bytes))){in.setObjectInputFilter(KNOWN);return in.readObject();}
  catch(IOException|ClassNotFoundException|RuntimeException ex){
   org.slf4j.LoggerFactory.getLogger(SharedSessions.class).warn("A saved session could not be read, so its user signs in again: {}",ex.toString());return null;
  }
 }
 @Bean GenericConversionService springSessionConversionService(){
  var service=new GenericConversionService();
  service.addConverter(Object.class,byte[].class,SharedSessions::write);
  service.addConverter(byte[].class,Object.class,SharedSessions::read);
  return service;
 }
}
