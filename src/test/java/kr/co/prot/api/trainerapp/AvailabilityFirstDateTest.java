package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** 가능시간의 첫 날짜 계산. 시험의 오늘은 2026-05-13(수)로 고정한다 */
class AvailabilityFirstDateTest {

    static final LocalDate TODAY = LocalDate.of(2026, 5, 13);

    static LocalDate first(String day, boolean thisWeek, String date) {
        return TrainerAvailabilityWriteController.firstDate(day, thisWeek, date == null ? null : LocalDate.parse(date), TODAY);
    }

    @Test
    void thisWeekUsesTheWeekOfTheChosenDate() {
        assertEquals(LocalDate.of(2026, 5, 22), first("FRI", true, "2026-05-20"));   // 다음 주 수요일을 골랐다: 그 주 금요일
        assertEquals(LocalDate.of(2026, 5, 18), first("MON", true, "2026-05-18"));   // 월요일을 골랐고 그날이 월요일
        assertEquals(LocalDate.of(2026, 5, 23), first("SAT", true, "2026-05-22"));
        assertEquals(LocalDate.of(2026, 5, 24), first("SUN", true, "2026-05-24"));   // 일요일을 골라도 그 주(월요일 시작)의 일요일
    }

    @Test
    void repeatingStartsAtTheFirstMatchingDayAfterTheWeekStart() {
        assertEquals(LocalDate.of(2026, 5, 22), first("FRI", false, "2026-05-24"));   // 일요일을 골라도 그 주 월요일부터 센다
        assertEquals(LocalDate.of(2026, 5, 18), first("MON", false, "2026-05-20"));
        assertEquals(LocalDate.of(2026, 5, 25), first("MON", false, "2026-05-25"));
    }

    @Test
    void pastWeeksAreCountedFromToday() {
        assertEquals(LocalDate.of(2026, 5, 14), first("THU", false, "2026-05-04"));   // 지난 주를 골랐다: 오늘부터
        assertEquals(LocalDate.of(2026, 5, 15), first("FRI", true, "2026-05-04"));    // 이번 주만이면 이번 주 그 요일
        assertEquals(LocalDate.of(2026, 5, 11), first("MON", true, "2026-05-04"));    // 이번 주에 이미 지난 요일은 호출한 쪽이 거절한다
        assertEquals(LocalDate.of(2026, 5, 14), first("THU", false, "2026-05-11"));   // 이번 주 월요일: 오늘이 더 늦다
    }

    @Test
    void withoutDateItIsTodayAsBefore() {
        assertEquals(LocalDate.of(2026, 5, 15), first("FRI", true, null));
        assertEquals(LocalDate.of(2026, 5, 15), first("FRI", false, null));
        assertEquals(LocalDate.of(2026, 5, 13), first("WED", false, null));
        assertEquals(LocalDate.of(2026, 5, 18), first("MON", false, null));
        assertEquals(LocalDate.of(2026, 5, 11), first("MON", true, null));
    }
}
