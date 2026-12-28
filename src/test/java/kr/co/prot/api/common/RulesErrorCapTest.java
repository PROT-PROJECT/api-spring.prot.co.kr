package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 항목마다 오류를 만드는 검사에 큰 배열이 와도 담는 오류는 한도 안이고, "(외 N건)" 개수는 그대로다 */
class RulesErrorCapTest {

    @SuppressWarnings("unchecked")
    static Map<String, Object> body(Rules r) {
        return assertThrows(ValidationFailedException.class, r::validate).toBody();
    }

    @Test
    void hugeListKeepsFirstErrorsAndCountsTheRest() {
        Rules r = new Rules(Map.of(), Map.of());
        long t = System.nanoTime();
        for (int i = 0; i < 300_000; i++) {
            r.addErrorAlso("items." + i, "items." + i, ":attribute(은)는 정수여야 합니다.");
            r.addErrorAlso("items." + i, "items." + i, ":attribute에 중복된 값이 있습니다.");
        }
        Map<String, Object> b = body(r);
        long ms = (System.nanoTime() - t) / 1_000_000;
        @SuppressWarnings("unchecked")
        Map<String, List<String>> errors = (Map<String, List<String>>) b.get("errors");
        assertEquals(Rules.MAX_ERROR_FIELDS, errors.size());
        assertEquals("items.0은 정수여야 합니다. (외 599999건)", b.get("message"), "첫 오류 문구와 전체 오류 개수(60만 건 중 첫 건 빼고)는 PHP 와 같다");
        assertEquals(List.of("items.0은 정수여야 합니다.", "items.0에 중복된 값이 있습니다."), errors.get("items.0"));
        assertTrue(ms < 5000, "60만 건이 " + ms + "ms 걸렸다");
    }

    @Test
    void smallRequestsAreNotTouched() {
        Rules r = new Rules(Map.of(), Map.of());
        for (int i = 0; i < 50; i++) {
            r.addErrorAlso("items." + i, "items." + i, ":attribute(은)는 정수여야 합니다.");
        }
        Map<String, Object> b = body(r);
        assertEquals(50, ((Map<?, ?>) b.get("errors")).size());
        assertEquals("items.0은 정수여야 합니다. (외 49건)", b.get("message"));
    }

    @Test
    void storedFieldsStillTakeMoreMessagesAndMergeKeepsTheCap() {
        Rules r = new Rules(Map.of(), Map.of());
        for (int i = 0; i < Rules.MAX_ERROR_FIELDS + 10; i++) {
            r.addErrorAlso("k" + i, "k" + i, ":attribute 오류");
        }
        r.addErrorAlso("k0", "k0", ":attribute 둘째");
        Rules other = new Rules(Map.of(), Map.of());
        other.addErrorAlso("k1", "k1", ":attribute 합침");
        other.addErrorAlso("zz", "zz", ":attribute 새 칸");
        r.merge(other);
        Map<String, Object> b = body(r);
        @SuppressWarnings("unchecked")
        Map<String, List<String>> errors = (Map<String, List<String>>) b.get("errors");
        assertEquals(Rules.MAX_ERROR_FIELDS, errors.size());
        assertEquals(2, errors.get("k0").size());
        assertEquals(2, errors.get("k1").size());
        // 담은 것 200칸 + 둘째 메시지 1 + 합친 1 = 202건, 못 담은 것 10칸 + 새 칸 1 = 11건
        assertEquals("k0 오류 (외 212건)", b.get("message"));
    }
}
