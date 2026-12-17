package mft;

import java.sql.SQLException;
import java.sql.Types;
import java.util.function.Supplier;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.*;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

/** SQL Server can only seek varchar indexes with varchar parameters, so plain text is sent as varchar and the rest as nvarchar. */
@Configuration
class Database {
 static final int TRIES=5;
 static boolean contention(Throwable error){
  for(Throwable t=error;t!=null;t=t.getCause()){
   if(t instanceof ConcurrencyFailureException||t instanceof SQLException sql&&sql.getErrorCode()==1205)return true;
   if(t.getCause()==t)break;
  }
  return false;
 }
 static <T> T patient(Supplier<T> work){
  for(int n=1;;n++)try{return work.get();}
  catch(RuntimeException error){
   if(n>=TRIES||TransactionSynchronizationManager.isActualTransactionActive()||!contention(error))throw error;
   try{Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(20L*n,80L*n));}
   catch(InterruptedException stop){Thread.currentThread().interrupt();throw error;}
  }
 }
 static boolean plain(String text){for(int i=0;i<text.length();i++)if(text.charAt(i)>126)return false;return true;}
 static final class Template extends JdbcTemplate {
  Template(DataSource source){super(source);}
  @Override protected PreparedStatementSetter newArgPreparedStatementSetter(Object[] args){
   if(args==null)return super.newArgPreparedStatementSetter(args);
   var typed=args.clone();
   for(int i=0;i<typed.length;i++)if(typed[i] instanceof String text&&!plain(text))typed[i]=new SqlParameterValue(Types.NVARCHAR,text);
   return super.newArgPreparedStatementSetter(typed);
  }
  @Override public int update(String sql,Object... args){return patient(()->super.update(sql,args));}
 }
 static final class Transactions extends TransactionTemplate {
  Transactions(PlatformTransactionManager manager){super(manager);}
  @Override public <T> T execute(TransactionCallback<T> action){return patient(()->super.execute(action));}
 }
 @Bean static BeanPostProcessor sqlServerText(){
  return new BeanPostProcessor(){
   @Override public Object postProcessBeforeInitialization(Object bean,String name){
    if(bean instanceof HikariDataSource pool&&pool.getJdbcUrl()!=null&&pool.getJdbcUrl().startsWith("jdbc:sqlserver:"))pool.addDataSourceProperty("sendStringParametersAsUnicode","false");
    return bean;
   }
  };
 }
 @Bean JdbcTemplate jdbcTemplate(DataSource source){return new Template(source);}
 @Bean TransactionTemplate transactionTemplate(PlatformTransactionManager manager){return new Transactions(manager);}
}
