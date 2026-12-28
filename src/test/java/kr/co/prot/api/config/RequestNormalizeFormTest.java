package kr.co.prot.api.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 웹 화면(form.js)이 보내는 키 표기를 PHP 처럼 중첩 배열로 푸는지 */
class RequestNormalizeFormTest {

    private static Map<String, Object> nest(String... kv) {
        var pairs = new java.util.ArrayList<String[]>();
        for (int i = 0; i < kv.length; i += 2) {
            pairs.add(new String[] {kv[i], kv[i + 1]});
        }
        return RequestNormalizeFilter.nest(pairs);
    }

    @Test
    void nestedAndLists() {
        assertEquals(Map.of("a", List.of("1", "2")), nest("a[0]", "1", "a[1]", "2"));
        assertEquals(Map.of("a", List.of("1", "2")), nest("a[]", "1", "a[]", "2"));
        assertEquals(Map.of("a", Map.of("b", Map.of("c", "x"))), nest("a[b][c]", "x"));
        assertEquals(Map.of("a", List.of(Map.of("id", "3"), Map.of("id", "4"))), nest("a[0][id]", "3", "a[1][id]", "4"));
    }

    @Test
    void notAList() {
        assertEquals(Map.of("a", Map.of("1", "x", "3", "y")), nest("a[1]", "x", "a[3]", "y"));
        assertEquals(Map.of("n", "2"), nest("n", "1", "n", "2"));
        assertEquals(Map.of("a[b", "x"), nest("a[b", "x"));
    }

    private static String clean(String json) {
        return new String(RequestNormalizeFilter.trimAndNullEmpty(json.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void emptyStringsBecomeNullLikeLaravel() {
        assertEquals("{\"keywords\":null,\"a\":\"x\"}", clean("{\"keywords\":\"\",\"a\":\" x \"}"));
        assertEquals("{\"b\":{\"c\":null,\"d\":\"1\"},\"l\":[null,\"2\"]}", clean("{\"b\":{\"c\":\"  \",\"d\":\"1\"},\"l\":[\"\",\" 2\"]}"));
        // 비밀번호, description 은 trim 하지 않는다 (빈 값만 null)
        assertEquals("{\"password\":\" p \",\"description\":\" d \"}", clean("{\"password\":\" p \",\"description\":\" d \"}"));
        assertEquals("{\"password\":null}", clean("{\"password\":\"\"}"));
        // 바꿀 것이 없으면 받은 본문 그대로 (숫자 모양도 그대로)
        assertEquals("{\"n\":1.50,\"t\":\"x\"}", clean("{\"n\":1.50,\"t\":\"x\"}"));
    }

    @Test
    void numbersAndNonJsonBodiesSurvive() {
        // 다른 칸을 고쳐 다시 쓸 때도 큰 정수와 소수의 값이 바뀌지 않는다
        assertEquals("{\"a\":null,\"big\":12345678901234567890,\"d\":1.1,\"neg\":-5}", clean("{\"a\":\"\",\"big\":12345678901234567890,\"d\":1.1,\"neg\":-5}"));
        // JSON 이 아니거나 객체가 아닌 본문은 받은 그대로
        assertEquals("not json", clean("not json"));
        assertEquals("[\"\"]", clean("[\"\"]"));
        assertEquals("", clean(""));
    }
}
