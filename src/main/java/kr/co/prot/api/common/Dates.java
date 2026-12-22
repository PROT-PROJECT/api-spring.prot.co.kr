package kr.co.prot.api.common;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public final class Dates {

    public static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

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
}
