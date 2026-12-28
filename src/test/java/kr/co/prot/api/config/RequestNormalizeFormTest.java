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
}
