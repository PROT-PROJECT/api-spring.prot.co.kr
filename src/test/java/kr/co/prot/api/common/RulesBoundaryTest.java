package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Rules 의 경계 값 (PHP 의 Laravel 검증 문구와 같다) */
class RulesBoundaryTest {

    private static final Map<String, String> ATTR = Map.of("word", "검색어", "n", "숫자");

    private String message(Map<String, String> params, java.util.function.Consumer<Rules> rules) {
        Rules r = new Rules(params, ATTR);
        rules.accept(r);
        return assertThrows(ValidationFailedException.class, r::validate).toBody().get("message").toString();
    }

    @Test
    void 글자_수_경계는_코드포인트_기준() {
        new Rules(Map.of("word", "가".repeat(50)), ATTR).string("word", 50).validate();
        new Rules(Map.of("word", "😀".repeat(50)), ATTR).string("word", 50).validate();
        assertEquals("검색어는 50자를 초과할 수 없습니다.", message(Map.of("word", "😀".repeat(51)), r -> r.string("word", 50)));
    }

    @Test
    void 정수_범위_경계() {
        new Rules(Map.of("n", "1"), ATTR).integerBetween("n", 1, 100).validate();
        new Rules(Map.of("n", "100"), ATTR).integerBetween("n", 1, 100).validate();
        assertEquals("숫자는 최소 1 이상이어야 합니다.", message(Map.of("n", "0"), r -> r.integerBetween("n", 1, 100)));
        assertEquals("숫자는 100 이하여야 합니다.", message(Map.of("n", "101"), r -> r.integerBetween("n", 1, 100)));
        assertEquals("숫자는 정수여야 합니다.", message(Map.of("n", "1e2"), r -> r.integerBetween("n", 1, 100)));
    }

    @Test
    void 필수_값은_공백뿐이면_없는_것() {
        assertEquals("검색어을 입력해주세요.".replace("검색어을", "검색어를"), message(Map.of("word", "  "), r -> r.required("word")));
    }

    @Test
    void 허용_목록() {
        new Rules(Map.of("word", "a"), ATTR).in("word", List.of("a", "b")).validate();
        assertThrows(ValidationFailedException.class, () -> new Rules(Map.of("word", "c"), ATTR).in("word", List.of("a", "b")).validate());
    }

    @Test
    void 정수가_64비트를_넘으면_오류_문구이고_예외가_아니다() {
        for (String v : new String[]{"99999999999999999999", "9223372036854775808", "-9223372036854775809"}) {
            var rules = new Rules(java.util.Map.of("n", v), java.util.Map.of()).integerBetween("n", 1, Integer.MAX_VALUE);
            org.junit.jupiter.api.Assertions.assertThrows(ValidationFailedException.class, rules::validate, v);
            var within = new Rules(java.util.Map.of("n", v), java.util.Map.of()).integerWithin("n", 1, 5);
            org.junit.jupiter.api.Assertions.assertThrows(ValidationFailedException.class, within::validate, v);
        }
    }

    // Laravel TrimStrings: NBSP, 전각 공백, 제로폭 공백도 지우고, password/description 은 그대로 둔다. 빈 값은 null
    @Test
    void trimsLikeLaravel() {
        var r = new Rules(Map.of("name", "\u00a0\u3000홍 길동\u200b ", "blank", " \u3000\u200b", "password", " pw ", "description", " 글 \n"), Map.of());
        assertEquals("홍 길동", r.get("name"));
        assertEquals(null, r.get("blank"));
        assertEquals(" pw ", r.get("password"));
        assertEquals(" 글 \n", r.get("description"));
    }
}
