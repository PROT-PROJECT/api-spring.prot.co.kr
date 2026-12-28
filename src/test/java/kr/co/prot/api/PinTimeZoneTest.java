package kr.co.prot.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.TimeZone;
import org.junit.jupiter.api.Test;

/** main 이 JVM 기본 시간대를 서울로 고정한다 (JAVA_OPTS 에 -Duser.timezone 이 없어도) */
class PinTimeZoneTest {

    @Test
    void pinsSeoulWhateverTheServerDefaultWas() {
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            ProtApiApplication.pinTimeZone();
            assertEquals("Asia/Seoul", TimeZone.getDefault().getID());
            // Timestamp 를 LocalDateTime 으로 바꾸는 코드가 서울 벽시계를 낸다
            assertEquals(LocalDateTime.of(2027, 3, 9, 9, 10), Timestamp.valueOf("2027-03-09 09:10:00").toLocalDateTime());
            assertEquals(LocalDateTime.of(2027, 3, 9, 9, 10), Timestamp.from(java.time.Instant.parse("2027-03-09T00:10:00Z")).toLocalDateTime());
        } finally {
            TimeZone.setDefault(before);
        }
    }
}
