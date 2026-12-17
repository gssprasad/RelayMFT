package mft;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class TimingTest {
 @Test void weekdaysAndInclusiveDates(){
  var t=new Timing(0,false,"30 8 * * MON-FRI","America/Chicago",LocalDate.parse("2027-03-12"),LocalDate.parse("2027-03-15"));
  assertEquals(List.of(Instant.parse("2027-03-12T14:30:00Z"),Instant.parse("2027-03-15T13:30:00Z")),t.upcoming(0,5).stream().map(Instant::ofEpochMilli).toList());
 }
 @Test void secondsAndValidation(){
  assertEquals(List.of(5000L,10000L),new Timing(0,false,"*/5 * * * * *","UTC",null,null).upcoming(0,2));
  assertThrows(Exception.class,()->new Timing(0,false,"bad","UTC",null,null).first());
 }
}
