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

    private static String passedBody(String type, byte[] body) throws Exception {
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        req.setContentType(type);
        req.setContent(body);
        String[] seen = new String[1];
        new RequestNormalizeFilter().doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(),
                (rq, rs) -> seen[0] = new String(rq.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        return seen[0];
    }

    private static final String FORM = "application/x-www-form-urlencoded";

    // PHP 8.5 로 확인: form 본문은 & 로 나눈 조각을 앞에서부터 1001개(빈 조각, 빈 이름 조각도 센다)까지만 읽는다
    @Test
    void formBodyKeepsTheFirstThousandAndOnePieces() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            sb.append(i == 0 ? "" : "&").append("a[]=").append(i);
        }
        var list = new tools.jackson.databind.json.JsonMapper().readTree(passedBody(FORM, sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))).get("a");
        assertEquals(RequestNormalizeFilter.MAX_INPUT_VARS + 1, list.size());
        assertEquals("1000", list.get(1000).asString());
    }

    @Test
    void emptyPiecesCountTowardTheFormLimitLikePhp() throws Exception {
        // 앞에 & 가 1000개면 그 뒤 a=1 은 1001번째 조각이라 남고, 1001개면 버려진다 (PHP 와 같음)
        assertEquals("{\"a\":\"1\"}", passedBody(FORM, ("&".repeat(1000) + "a=1").getBytes()));
        assertEquals("{}", passedBody(FORM, ("&".repeat(1001) + "a=1").getBytes()));
        // 이름 없는 조각(=x)도 센다: =x 1000개 뒤 b=2 는 1001번째라 남고, 1001개 뒤는 버려진다
        assertEquals("{\"b\":\"2\"}", passedBody(FORM, ("=x&".repeat(1000) + "b=2").getBytes()));
        assertEquals("{}", passedBody(FORM, ("=x&".repeat(1001) + "b=2").getBytes()));
    }

    @Test
    void hugeFormBodiesAreReadPieceByPieceNotSplitWhole() throws Exception {
        // & 만 800만 개, 한 줄로 긴 값, 아주 긴 이름: 조각을 1001개만 읽으므로 빠르고 가볍다
        byte[] amps = new byte[8 * 1024 * 1024 - 100];
        java.util.Arrays.fill(amps, (byte) '&');
        long t = System.nanoTime();
        assertEquals("{}", passedBody(FORM, amps));
        String longValue = "a=" + "x".repeat(8 * 1024 * 1024 - 100);
        assertEquals(longValue.length() - 2, new tools.jackson.databind.json.JsonMapper().readTree(passedBody(FORM, longValue.getBytes())).get("a").asString().length());
        assertEquals("{}", passedBody(FORM, ("k".repeat(RequestNormalizeFilter.MAX_KEY_LENGTH + 1) + "=1").getBytes()));
        assertEquals(1, new tools.jackson.databind.json.JsonMapper().readTree(passedBody(FORM, ("k".repeat(RequestNormalizeFilter.MAX_KEY_LENGTH) + "=1").getBytes())).size());
        assertTrue((System.nanoTime() - t) / 1_000_000 < 5000);
    }

    // PHP 8.5 로 확인: 대괄호가 64개 겹친 칸은 남고 65개부터는 그 칸만 버려진다 (같은 이름의 다른 칸은 그대로)
    @Test
    void nestingLevelFollowsPhp() throws Exception {
        var mapper = new tools.jackson.databind.json.JsonMapper();
        for (int brackets : new int[] {63, 64, 65, 66}) {
            var json = mapper.readTree(passedBody(FORM, ("a" + "[b]".repeat(brackets) + "=1").getBytes()));
            int depth = 0;
            for (var n = json.get("a"); n != null && n.isObject(); n = n.get("b")) {
                depth++;
            }
            assertEquals(brackets <= RequestNormalizeFilter.MAX_INPUT_NESTING ? 1 : 0, json.size(), "대괄호 " + brackets);
            if (brackets <= RequestNormalizeFilter.MAX_INPUT_NESTING) {
                assertEquals(brackets, depth, "대괄호 " + brackets);
            }
        }
        assertEquals("{\"a\":{\"x\":\"1\",\"y\":\"3\"}}", passedBody(FORM, ("a[x]=1&a" + "[b]".repeat(70) + "=2&a[y]=3").getBytes()));
        assertEquals("{\"c\":\"1\"}", passedBody(FORM, ("a" + "[b]".repeat(70) + "=2&c=1").getBytes()));
    }

    @Test
    void absurdlyDeepOrUnclosedKeysNeitherOverflowNorEat() throws Exception {
        // 대괄호 200만 개(예전 정규식은 스택이 넘쳐 서버 오류), 닫히지 않은 [ 400만 개
        assertEquals("{}", passedBody(FORM, ("a" + "[b]".repeat(2_000_000) + "=1").getBytes()));
        assertEquals("{}", passedBody(FORM, ("a" + "[".repeat(4_000_000) + "=1").getBytes()));
        assertEquals(java.util.List.of("a", "b", "", "c"), RequestNormalizeFilter.keyPath("a[b][][c]"));
        assertEquals(java.util.List.of("a[b"), RequestNormalizeFilter.keyPath("a[b"));
        assertEquals(java.util.List.of("[a]"), RequestNormalizeFilter.keyPath("[a]"));
        assertEquals(java.util.List.of("a[b]c"), RequestNormalizeFilter.keyPath("a[b]c"));
        assertEquals(java.util.List.of("a", "[b"), RequestNormalizeFilter.keyPath("a[[b]"));
    }

    // 예전 정규식(KEY, SEG)과 같은 결과인가: 여러 모양의 칸 이름을 맞대어 본다
    @Test
    void keyPathMatchesTheOldRegex() {
        var key = java.util.regex.Pattern.compile("^([^\\[]+)((?:\\[[^\\]]*\\])*)$");
        var seg = java.util.regex.Pattern.compile("\\[([^\\]]*)\\]");
        String[] parts = {"a", "bc", "[", "]", "[x]", "[]", "1", " ", "%", "한"};
        var rnd = new java.util.Random(7);
        for (int i = 0; i < 20000; i++) {
            StringBuilder sb = new StringBuilder();
            for (int n = 1 + rnd.nextInt(6); n > 0; n--) {
                sb.append(parts[rnd.nextInt(parts.length)]);
            }
            String k = sb.toString();
            var m = key.matcher(k);
            java.util.List<String> expect = new java.util.ArrayList<>();
            if (m.matches()) {
                expect.add(m.group(1));
                var sm = seg.matcher(m.group(2));
                while (sm.find()) {
                    expect.add(sm.group(1));
                }
            } else {
                expect.add(k);
            }
            assertEquals(expect, RequestNormalizeFilter.keyPath(k), "key=" + k);
        }
    }

    // multipart 의 칸 이름도 같은 길을 지난다 (a[b]… 65단은 버리고, 5만 글자를 넘는 이름도 서버 오류 없이 버린다)
    @Test
    void multipartFieldNamesGoThroughTheSameNesting() throws Exception {
        for (String name : new String[] {"a" + "[b]".repeat(65), "k".repeat(RequestNormalizeFilter.MAX_KEY_LENGTH + 1)}) {
            var req = new org.springframework.mock.web.MockMultipartHttpServletRequest();
            req.setMethod("POST");
            req.setRequestURI("/api/x");
            req.setContentType("multipart/form-data; boundary=x");
            req.addPart(new org.springframework.mock.web.MockPart(name, "1".getBytes()));
            req.addPart(new org.springframework.mock.web.MockPart("ok", "2".getBytes()));
            String[] seen = new String[1];
            new RequestNormalizeFilter().doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(),
                    (rq, rs) -> seen[0] = new String(rq.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertEquals("{\"ok\":\"2\"}", seen[0]);
        }
    }

    // JSON 중첩: 깊은 본문은 읽다가 멈추고 빈 본문으로 넘어가며 서버가 죽지 않는다 (Jackson 한도 500단)
    @Test
    void deepJsonDoesNotOverflow() throws Exception {
        assertEquals("{\"a\":{\"a\":1}}", passedBody("application/json", "{\"a\":{\"a\":1}}".getBytes()));
        for (int depth : new int[] {2000, 600_000}) {
            String body = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth);
            assertEquals("{}", passedBody("application/json", body.getBytes()), "깊이 " + depth);
        }
        assertEquals("{}", passedBody("application/json", "[".repeat(4_000_000).getBytes()));
    }
}
