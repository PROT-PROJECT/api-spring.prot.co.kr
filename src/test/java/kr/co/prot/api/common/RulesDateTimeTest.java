package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** strtotime 이 읽는 시각 범위 (PHP date_parse 와 Carbon::parse 로 확인한 값): 시 24, 초 60 은 넘겨 읽고, 분 60, 초 61, 오프셋 +25:00 은 읽지 못한다 */
class RulesDateTimeTest {

    @Test
    void rangesFollowPhp() {
        assertEquals(LocalDateTime.of(2027, 1, 2, 0, 0, 0), Rules.parseDateTime("2027-01-01 24:00:00").local());
        assertEquals(LocalDateTime.of(2027, 1, 2, 0, 1, 0), Rules.parseDateTime("2027-01-01 24:01:00").local());
        assertEquals(LocalDateTime.of(2027, 1, 2, 0, 0, 0), Rules.parseDateTime("2027-01-01T23:59:60").local());
        assertEquals(LocalDateTime.of(2027, 1, 1, 7, 5, 9), Rules.parseDateTime("2027-1-1 7:05:09").local());
        assertEquals(LocalDateTime.of(2027, 1, 1, 0, 0, 0), Rules.parseDateTime("2027-01-01").local());
        for (String bad : new String[] {"2027-01-01 23:60:00", "2027-01-01 23:59:61", "2027-01-01 25:61:61", "2027-01-01 25:00", "2027-01-01 10:00:00+25:00", "2027-01-01 10:00:00+99:99", "2027-01-01 10:00:00+09:60", "2027-02-30", "2027-13-01", "abc"}) {
            assertNull(Rules.parseDateTime(bad), bad);
        }
        assertEquals(24 * 3600, Rules.parseDateTime("2027-01-01 10:00:00+24:00").offsetSeconds());
        assertEquals(-12 * 3600, Rules.parseDateTime("2027-01-01 10:00:00-12:00").offsetSeconds());
        assertEquals(9 * 3600, Rules.parseDateTime("2027-01-01 10:00:00+0900").offsetSeconds());
        assertEquals(0, Rules.parseDateTime("2027-01-01 10:00:00Z").offsetSeconds());
        assertNotNull(Rules.parseDateTime("2027-01-01 10:00:00.123456789"));
    }

    @Test
    void countsLargeListsInOneLoop() {
        var items = new java.util.ArrayList<String>();
        for (int i = 0; i < 200_000; i++) {
            items.add(i % 2 == 0 ? "A" : "B");
        }
        var counts = Rules.counts(items, x -> x);
        assertEquals(100_000, counts.get("A"));
        assertEquals(100_000, counts.get("B"));
    }
}
