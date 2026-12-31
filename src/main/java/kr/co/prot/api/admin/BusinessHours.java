package kr.co.prot.api.admin;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 긴급 신고의 운영시간: 평일 09:00~22:00 (서울), 주말과 공휴일(holidays) 제외 */
final class BusinessHours {

    private static final LocalTime OPEN = LocalTime.of(9, 0);
    private static final LocalTime CLOSE = LocalTime.of(22, 0);

    private BusinessHours() {
    }

    static boolean isDayOff(JdbcClient jdbc, LocalDateTime t) {
        DayOfWeek day = t.getDayOfWeek();
        return day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY
                || jdbc.sql("select count(*) from holidays where date = :d").param("d", t.toLocalDate()).query(Long.class).single() > 0;
    }

    /** from 부터 운영시간으로 seconds 가 지난 시각. 운영시간 밖이면 다음 운영 시작부터 세고, 그날 남은 시간이 모자라면 다음 운영일 09:00 부터 이어서 센다 */
    static LocalDateTime after(JdbcClient jdbc, LocalDateTime from, long seconds) {
        LocalDateTime t = from;
        long remaining = seconds;
        while (true) {
            if (isDayOff(jdbc, t) || !t.toLocalTime().isBefore(CLOSE)) {
                t = t.toLocalDate().plusDays(1).atTime(OPEN);
                continue;
            }
            if (t.toLocalTime().isBefore(OPEN)) {
                t = t.toLocalDate().atTime(OPEN);
            }
            long left = Duration.between(t, t.toLocalDate().atTime(CLOSE)).getSeconds();
            if (remaining <= left) {
                return t.plusSeconds(remaining);
            }
            remaining -= left;
            t = t.toLocalDate().plusDays(1).atTime(OPEN);
        }
    }
}
