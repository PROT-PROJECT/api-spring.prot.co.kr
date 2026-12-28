package kr.co.prot.api.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    // 파싱하기 전에 값 개수를 센다: 한도(1만 개)를 넘는 JSON 은 422 로 막고, 한도 안은 지나간다
    @Test
    void jsonWithTooManyItemsIsRefusedBeforeItIsParsed() throws Exception {
        for (int n : new int[] {RequestNormalizeFilter.MAX_JSON_ITEMS - 1, RequestNormalizeFilter.MAX_JSON_ITEMS + 1}) {
            StringBuilder sb = new StringBuilder("{\"ids\":[");
            for (int i = 0; i < n; i++) {
                sb.append(i == 0 ? "" : ",").append(i);
            }
            sb.append("]}");
            var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
            req.setContentType("application/json");
            req.setContent(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var res = new org.springframework.mock.web.MockHttpServletResponse();
            boolean[] passed = {false};
            new RequestNormalizeFilter().doFilter(req, res, (rq, rs) -> passed[0] = true);
            // 값은 배열 하나(1) + 항목 n개 + 가장 바깥 객체(1) 이다
            assertEquals(n + 2 <= RequestNormalizeFilter.MAX_JSON_ITEMS, passed[0], "n=" + n);
            if (!passed[0]) {
                assertEquals(422, res.getStatus());
                assertTrue(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).startsWith("{\"message\":\"요청 항목이 너무 많습니다."));
            }
        }
    }

    // PHP max_input_vars: form 본문의 칸이 1000개를 넘으면 나머지는 버린다 (a[]= 를 100만 개 보내 서버를 느리게 하는 것을 막는다)
    @Test
    void formBodyKeepsOnlyTheFirstThousandVars() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            sb.append(i == 0 ? "" : "&").append("a[]=").append(i);
        }
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        req.setContentType("application/x-www-form-urlencoded");
        req.setContent(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String[] seen = new String[1];
        new RequestNormalizeFilter().doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(),
                (rq, rs) -> seen[0] = new String(rq.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        var list = new tools.jackson.databind.json.JsonMapper().readTree(seen[0]).get("a");
        assertEquals(RequestNormalizeFilter.MAX_INPUT_VARS, list.size());
        assertEquals("999", list.get(999).asString());
    }
}
