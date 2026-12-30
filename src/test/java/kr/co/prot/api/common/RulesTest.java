package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 기대하는 문구는 PHP 서버가 실제로 돌려준 응답에서 가져왔다 */
class RulesTest {

    private static final Map<String, String> ATTR = Map.of("latitude", "위도", "longitude", "경도", "per_page", "페이지 크기", "word", "검색어");

    private ValidationFailedException fail(Map<String, String> params) {
        return assertThrows(ValidationFailedException.class, () -> {
            Rules r = new Rules(params, ATTR).string("word", 50)
                    .numericBetween("latitude", -90, 90, "-90", "90").requiredWith("latitude", "longitude")
                    .numericBetween("longitude", -180, 180, "-180", "180").requiredWith("longitude", "latitude")
                    .bool("is_device_location").integerBetween("per_page", 1, 100);
            r.validate();
        });
    }

    @Test
    void 닉네임에_줄바꿈이나_제어_문자는_넣을_수_없다() {
        for (String bad : List.of("헬\n린이", "헬\t린이", "헬\u2028린이", "헬\u202E린이")) {
            assertThrows(ValidationFailedException.class, () -> new Rules(Map.of("nickname", bad), Map.of()).noControlChars("nickname").validate(), bad);
        }
        new Rules(Map.of("nickname", "헬린이 👨\u200D👩 ^^"), Map.of()).noControlChars("nickname").validate();
    }

    @Test
    void 위도만_오면_경도를_요구한다() {
        var body = fail(Map.of("latitude", "37.5")).toBody();
        assertEquals("위도가 있을 때 경도를 입력해주세요.", body.get("message"));
    }

    @Test
    void 필드마다_첫_실패만_세고_나머지는_외_N건으로_붙인다() {
        var body = fail(Map.of("latitude", "abc")).toBody();
        assertEquals("위도는 숫자여야 합니다. (외 1건)", body.get("message"));
        assertEquals(Map.of("latitude", List.of("위도는 숫자여야 합니다."), "longitude", List.of("위도가 있을 때 경도를 입력해주세요.")), body.get("errors"));
    }

    @Test
    void 페이지_크기_범위() {
        assertEquals("페이지 크기는 100 이하여야 합니다.", fail(Map.of("per_page", "500")).toBody().get("message"));
        assertEquals("페이지 크기는 최소 1 이상이어야 합니다.", fail(Map.of("per_page", "0")).toBody().get("message"));
        assertEquals("페이지 크기는 정수여야 합니다.", fail(Map.of("per_page", "1.5")).toBody().get("message"));
    }

    @Test
    void 공백뿐인_값은_없는_값으로_본다() {
        new Rules(Map.of("word", "   ", "latitude", ""), ATTR).string("word", 50).numericBetween("latitude", -90, 90, "-90", "90").validate();
    }

    @Test
    void 숫자만_있는_문자열은_date_규칙에서는_422_이고_순서_규칙에서만_날짜로_읽는다() {
        // date() 가 통과시키면 뒤 코드(split("-"), substring)가 500 이 난다
        assertThrows(ValidationFailedException.class, () -> new Rules(Map.of("d", "20301230"), Map.of()).date("d").validate());
        assertThrows(ValidationFailedException.class, () -> new Rules(Map.of("d", "1500"), Map.of()).date("d").validate());
        assertEquals(LocalDate.of(2030, 12, 30), Rules.phpDate("20301230"));
        assertNull(Rules.phpDate("20301340"));
        // 문자열로 온 값만 숫자로 읽고, JSON 숫자로 온 값은 읽지 못한 것으로 본다
        assertEquals(LocalDate.of(2030, 12, 30), Rules.ofBody(Map.of("d", "20301230"), Map.of()).phpDateOf("d"));
        assertNull(Rules.ofBody(Map.of("d", 20301230), Map.of()).phpDateOf("d"));
    }
}
