package kr.co.prot.api.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

/** PHP 가 쿼리를 읽는 방식: 겹치는 키는 마지막 값, 깨진 퍼센트 인코딩은 글자 그대로, 빈 키는 건너뜀 */
class RequestNormalizeFilterTest {

    @Test
    void duplicateKeysTakeLastButArrayKeysKeepAll() {
        var m = RequestNormalizeFilter.parse("page=1&page=2&ids[]=1&ids[]=2");
        assertEquals("2", m.get("page")[0]);
        assertArrayEquals(new String[] {"1", "2"}, m.get("ids[]"));
    }

    @Test
    void brokenPercentAndEmptyKeys() {
        var m = RequestNormalizeFilter.parse("=1&word=%zz&w2=%&w3=a+b&w4=%ED%95%9C&flag");
        assertFalse(m.containsKey(""));
        assertEquals("%zz", m.get("word")[0]);
        assertEquals("%", m.get("w2")[0]);
        assertEquals("a b", m.get("w3")[0]);
        assertEquals("한", m.get("w4")[0]);
        assertEquals("", m.get("flag")[0]);
    }

    @Test
    void filterPassesEmptyStringsOnAsNull() throws Exception {
        // trimAndNullEmpty 를 직접 부르는 시험은 필터에 연결이 끊겨도 통과하므로, 필터를 태워 넘어가는 본문을 본다
        var req = new org.springframework.mock.web.MockHttpServletRequest("PATCH", "/api/x");
        req.setContentType("application/json");
        req.setContent("{\"a\":\"\",\"b\":\" x \"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String[] seen = new String[1];
        new RequestNormalizeFilter().doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(),
                (rq, rs) -> seen[0] = new String(rq.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("{\"a\":null,\"b\":\"x\"}", seen[0]);
    }
}
