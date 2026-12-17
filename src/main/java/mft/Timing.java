package mft;

import java.time.*;
import java.util.*;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import static mft.App.check;

record Timing(int seconds,boolean watchArrivals,String cron,String zone,LocalDate startDate,LocalDate endDate){
 static Timing from(Map<String,Object> row){
  return new Timing((Integer)row.get("SECONDS"),Boolean.TRUE.equals(row.get("WATCH_ARRIVALS")),
   (String)row.get("CRON_EXPR"),(String)row.get("ZONE_ID"),date(row.get("START_ON")),date(row.get("END_ON")));
 }
 static LocalDate date(Object value){return value==null?null:LocalDate.parse(value.toString());}
 List<Long> upcoming(long after,int limit){
  try{
   check(cron!=null&&cron.length()<=160&&zone!=null&&zone.length()<=80);
   check(startDate==null||endDate==null||!endDate.isBefore(startDate));
   var tz=ZoneId.of(zone);
   String expression=cron.trim();
   if(expression.split("\\s+").length==5)expression="0 "+expression;
   var rule=CronExpression.parse(expression);
   var cursor=Instant.ofEpochMilli(after).atZone(tz);
   if(startDate!=null&&cursor.toLocalDate().isBefore(startDate))cursor=startDate.atStartOfDay(tz).minusSeconds(1);
   var times=new ArrayList<Long>();
   for(int i=0;i<limit;i++){
    cursor=rule.next(cursor);
    if(cursor==null||(endDate!=null&&cursor.toLocalDate().isAfter(endDate)))break;
    times.add(cursor.toInstant().toEpochMilli());
   }
   return times;
  }catch(IllegalArgumentException|DateTimeException|ArithmeticException invalid){
   throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid calendar");
  }
 }
 long first(){
  check(seconds>=0);
  if(cron==null)return 0;
  check(seconds==0&&!watchArrivals);
  var next=upcoming(System.currentTimeMillis(),1);
  check(!next.isEmpty());return next.getFirst();
 }
}
