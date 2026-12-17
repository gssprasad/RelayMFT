package mft;
import org.springframework.jdbc.core.JdbcTemplate;
import org.slf4j.LoggerFactory;
final class TraceLog {
 static void add(JdbcTemplate db,String id,String stage,String detail){
  db.update("insert into flow_log(trace_id,stamp,stage,detail) values(?,?,?,?)",id,System.currentTimeMillis(),stage,detail);
  var logger=LoggerFactory.getLogger("relay.delivery");
  if(stage.contains("FAILED"))logger.warn("trace={} stage={} detail={}",id,stage,detail);
  else logger.info("trace={} stage={} detail={}",id,stage,detail);
 }
}
