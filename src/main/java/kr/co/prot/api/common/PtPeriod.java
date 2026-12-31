package kr.co.prot.api.common;

import java.time.LocalDate;

/** PHP PtTicket::getExpiredOn — PT 이용권의 만료일. 시작일이 1일 차다 */
public final class PtPeriod {
    /** 기간 없는 PT 는 이 만료일로 저장한다. 만료 비교가 그대로 통한다 */
    public static final LocalDate NO_END = LocalDate.of(9999, 12, 31);

    private PtPeriod() {
    }

    /** validDays 가 null 이면 개월 상품, 0 이면 기간 없음, N 이면 N일 */
    public static LocalDate expiredOn(LocalDate startedOn, Object validDays, Object validMonths) {
        if (validDays == null) {
            return startedOn.plusMonths(((Number) validMonths).longValue()).minusDays(1);
        }
        long days = ((Number) validDays).longValue();
        return days == 0 ? NO_END : startedOn.plusDays(days - 1);
    }
}
