package kr.co.prot.api.common;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public final class Dates {

    public static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    /** 예약, 상담을 받는 기간(오늘부터 며칠). PHP Availability::BOOKING_DAYS 와 같게 둔다 */
    public static final int BOOKING_DAYS = 14;

    private Dates() {
    }

    /** 모델의 created_at 같은 타임스탬프를 리소스가 그대로 내보낼 때 Laravel 이 쓰는 UTC ISO 8601 (마이크로초 6자리 + Z) */
    public static String isoUtc(String dbValue) {
        if (dbValue == null) {
            return null;
        }
        return LocalDateTime.parse(dbValue.substring(0, 19).replace(' ', 'T')).atZone(SEOUL)
                .withZoneSameInstant(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'"));
    }

    /** 모델이 날짜로 바꾸지 않는 datetime 컬럼을 응답이 그대로 내보낼 때의 'Y-m-d H:i:s' 문자열 */
    public static String plain(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof LocalDateTime t) {
            return t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        }
        return v.toString();
    }
}
