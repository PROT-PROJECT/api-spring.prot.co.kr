package kr.co.prot.api.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** PHP 가 쿼리를 읽는 방식: 겹치는 키는 마지막 값, 깨진 퍼센트 인코딩은 글자 그대로, 빈 키는 건너뜀 */
class RequestNormalizeFilterTest {

    /** 필터를 태워 컨트롤러가 받는 본문을 돌려준다 */
    private static String bodyAfterFilter(String method, String query, String contentType, String content) throws Exception {
        var req = new org.springframework.mock.web.MockHttpServletRequest(method, "/api/x");
        req.setQueryString(query);
        if (contentType != null) {
            req.setContentType(contentType);
        }
        if (content != null) {
            req.setContent(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        String[] seen = new String[1];
        new RequestNormalizeFilter().doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(),
                (rq, rs) -> seen[0] = new String(rq.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        return seen[0];
    }

    @Test
    void deleteQueryIsMergedIntoTheBodyLikePhpInput() throws Exception {
        // 웹(axios)의 DELETE: params {ids:[1,2]} 는 ids[]=1&ids[]=2 (괄호는 %5B%5D 로 인코딩), 값은 공백을 다듬고 빈 문자열은 null
        assertEquals("{\"ids\":[\"1\",\"2\"]}", bodyAfterFilter("DELETE", "ids%5B%5D=1&ids%5B%5D=2", null, null));
        assertEquals("{\"ids\":[\"7\"]}", bodyAfterFilter("DELETE", "ids%5B0%5D=7", null, null));
        assertEquals("{\"withdraw_reason\":\"PRICE\",\"x\":null}", bodyAfterFilter("DELETE", "withdraw_reason=PRICE&x=", null, null));
    }

    @Test
    void deleteBodyWinsOverQueryOnTheSameTopLevelKey() throws Exception {
        String body = bodyAfterFilter("DELETE", "ids%5B%5D=1&keep=q", "application/json", "{\"ids\":[3]}");
        assertTrue(body.contains("\"ids\":[3]"), body);
        assertTrue(body.contains("\"keep\":\"q\""), body);
        // 본문이 객체가 아니면 빈 입력으로 보고 쿼리만 남는다
        assertEquals("{\"ids\":[\"5\"]}", bodyAfterFilter("DELETE", "ids%5B%5D=5", "application/json", "[1,2]"));
    }

    @Test
    void deleteBodyNullStaysNullAndNumericOnlyQueryDoesNotCrash() throws Exception {
        // 본문이 null 로 보낸 키는 본문 값이다 (쿼리 값으로 덮지 않는다)
        assertEquals("{\"ids\":null}", bodyAfterFilter("DELETE", "ids%5B%5D=1", "application/json", "{\"ids\":null}"));
        // ?0=1 처럼 숫자 키만 있어도 500 이 아니다 (루트는 목록으로 바꾸지 않는다)
        assertEquals("{\"0\":\"1\"}", bodyAfterFilter("DELETE", "0=1", null, null));
        assertEquals("{\"0\":\"1\"}", bodyAfterFilter("POST", null, "application/x-www-form-urlencoded", "0=1"));
    }

    @Test
    void deleteMergedBodyOverTheItemLimitIsRefusedWith422() throws Exception {
        // 본문은 한도 안이지만 쿼리를 합치면 한도를 넘는다
        var items = new StringBuilder("{\"a\":[");
        for (int i = 0; i < RequestNormalizeFilter.MAX_JSON_ITEMS - 10; i++) {
            items.append(i == 0 ? "" : ",").append('1');
        }
        items.append("]}");
        var q = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            q.append(i == 0 ? "" : "&").append("k").append(i).append("=v");
        }
        var req = new org.springframework.mock.web.MockHttpServletRequest("DELETE", "/api/x");
        req.setQueryString(q.toString());
        req.setContentType("application/json");
        req.setContent(items.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var res = new org.springframework.mock.web.MockHttpServletResponse();
        boolean[] reached = {false};
        new RequestNormalizeFilter().doFilter(req, res, (rq, rs) -> reached[0] = true);
        assertEquals(422, res.getStatus());
        assertFalse(reached[0]);
        assertTrue(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("요청 항목이 너무 많습니다."));
    }

    @Test
    void queryIsLeftAloneForOtherMethodsAndEmptyQueries() throws Exception {
        assertEquals("{}", bodyAfterFilter("PATCH", "ids%5B%5D=1", "application/json", "{}"));
        assertEquals("", bodyAfterFilter("DELETE", null, null, null));
        assertEquals("{\"a\":1}", bodyAfterFilter("DELETE", "", "application/json", "{\"a\":1}"));
    }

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
        // & 만 가득한 본문(한도 1MB 근처), 한 줄로 긴 값, 아주 긴 이름: 조각을 1001개만 읽으므로 빠르고 가볍다
        byte[] amps = new byte[RequestNormalizeFilter.MAX_BODY - 100];
        java.util.Arrays.fill(amps, (byte) '&');
        long t = System.nanoTime();
        assertEquals("{}", passedBody(FORM, amps));
        String longValue = "a=" + "x".repeat(RequestNormalizeFilter.MAX_BODY - 100);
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
        // 대괄호 30만 개(예전 정규식은 스택이 넘쳐 서버 오류), 닫히지 않은 [ 가 본문 한도까지
        assertEquals("{}", passedBody(FORM, ("a" + "[b]".repeat(300_000) + "=1").getBytes()));
        assertEquals("{}", passedBody(FORM, ("a" + "[".repeat(RequestNormalizeFilter.MAX_BODY - 100) + "=1").getBytes()));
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
        for (int depth : new int[] {2000, 150_000}) {   // 본문 한도(1MB) 안에서 가장 깊게
            String body = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth);
            assertEquals("{}", passedBody("application/json", body.getBytes()), "깊이 " + depth);
        }
        assertEquals("{}", passedBody("application/json", "[".repeat(RequestNormalizeFilter.MAX_BODY - 100).getBytes()));
    }

    // ---- 본문 메모리 한도(1MB)와 동시 예산(16MB) ----

    private static org.springframework.mock.web.MockHttpServletRequest jsonRequest(int bytes) {
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        req.setContentType("application/json");
        // {"a":"xxx…"} 모양으로 정확히 bytes 바이트
        req.setContent(("{\"a\":\"" + "x".repeat(bytes - 8) + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return req;
    }

    @Test
    void bodyOverTheLimitIsRefusedWithoutReading() throws Exception {
        for (String type : new String[] {"application/json", FORM}) {
            var req = jsonRequest(RequestNormalizeFilter.MAX_BODY + 1);
            req.setContentType(type);
            var res = new org.springframework.mock.web.MockHttpServletResponse();
            boolean[] passed = {false};
            var filter = new RequestNormalizeFilter();
            filter.doFilter(req, res, (rq, rs) -> passed[0] = true);
            assertEquals(413, res.getStatus(), type);
            assertFalse(passed[0]);
            assertEquals(0, filter.bufferedBytes());
        }
        // 한도 바로 아래는 지나간다
        var ok = new org.springframework.mock.web.MockHttpServletResponse();
        boolean[] passed = {false};
        new RequestNormalizeFilter().doFilter(jsonRequest(RequestNormalizeFilter.MAX_BODY), ok, (rq, rs) -> passed[0] = true);
        assertTrue(passed[0]);
    }

    @Test
    void chunkedBodyOverTheLimitIsRefusedWhileReading() throws Exception {
        // Content-Length 가 없는(-1) 요청은 읽다가 한도를 넘으면 멈춘다
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        req.setContentType("application/json");
        req.setContent(("{\"a\":\"" + "x".repeat(RequestNormalizeFilter.MAX_BODY) + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var res = new org.springframework.mock.web.MockHttpServletResponse();
        var filter = new RequestNormalizeFilter();
        filter.doFilter(req, res, (rq, rs) -> org.junit.jupiter.api.Assertions.fail("지나가면 안 된다"));
        assertEquals(413, res.getStatus());
        assertEquals(0, filter.bufferedBytes());
    }

    @Test
    void bufferBudgetRefusesWithRetryAfterAndGivesBackWhenDone() throws Exception {
        var filter = new RequestNormalizeFilter();
        int each = RequestNormalizeFilter.MAX_BODY - 100;
        int fit = (int) (RequestNormalizeFilter.BUFFER_BUDGET / each);   // 예산 안에 동시에 들어가는 요청 수
        var inside = new java.util.concurrent.CountDownLatch(fit);
        var release = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(fit);
        try {
            var done = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < fit; i++) {
                done.add(pool.submit(() -> {
                    var res = new org.springframework.mock.web.MockHttpServletResponse();
                    filter.doFilter(jsonRequest(each), res, (rq, rs) -> {
                        inside.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    return res.getStatus();
                }));
            }
            assertTrue(inside.await(20, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals((long) fit * each, filter.bufferedBytes());
            // 예산이 찼으니 하나 더는 읽지 않고 503
            var busy = new org.springframework.mock.web.MockHttpServletResponse();
            boolean[] passed = {false};
            filter.doFilter(jsonRequest(each), busy, (rq, rs) -> passed[0] = true);
            assertEquals(503, busy.getStatus());
            assertEquals("1", busy.getHeader("Retry-After"));
            assertFalse(passed[0]);
            // 작은 요청도 남은 예산(예산 - fit*each, 1MB 미만)보다 크면 막히고, 그 안이면 지나간다
            long left = RequestNormalizeFilter.BUFFER_BUDGET - (long) fit * each;
            assertEquals(503, sendJson((int) left + 100, filter));
            assertEquals(200, sendJson((int) left - 100, filter));
            // 글 칸이 남은 예산보다 큰 multipart 도 막는다
            var mp = new org.springframework.mock.web.MockMultipartHttpServletRequest();
            mp.setMethod("POST");
            mp.setRequestURI("/api/x");
            mp.setContentType("multipart/form-data; boundary=x");
            mp.addPart(new org.springframework.mock.web.MockPart("a", "x".repeat((int) left + 100).getBytes()));
            var mres = new org.springframework.mock.web.MockHttpServletResponse();
            filter.doFilter(mp, mres, (rq, rs) -> org.junit.jupiter.api.Assertions.fail("지나가면 안 된다"));
            assertEquals(503, mres.getStatus());
            release.countDown();
            for (var f : done) {
                assertEquals(200, f.get(20, java.util.concurrent.TimeUnit.SECONDS));
            }
            // 모두 끝나면 예약이 0 으로 돌아오고 다시 받는다
            assertEquals(0, filter.bufferedBytes());
            assertEquals(200, sendJson(each, filter));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static int sendJson(int bytes, RequestNormalizeFilter filter) throws Exception {
        var res = new org.springframework.mock.web.MockHttpServletResponse();
        boolean[] passed = {false};
        filter.doFilter(jsonRequest(Math.max(bytes, 20)), res, (rq, rs) -> passed[0] = true);
        return passed[0] ? 200 : res.getStatus();
    }

    @Test
    void reservationIsGivenBackWhenTheRequestFails() throws Exception {
        var filter = new RequestNormalizeFilter();
        try {
            filter.doFilter(jsonRequest(500_000), new org.springframework.mock.web.MockHttpServletResponse(), (rq, rs) -> {
                throw new IllegalStateException("컨트롤러 오류");
            });
        } catch (IllegalStateException expected) {
            // 요청이 오류로 끝나도 예약은 돌아온다
        }
        assertEquals(0, filter.bufferedBytes());
    }

    // 칸 이름의 [] 로 만드는 맵의 총수도 JSON 본문과 같은 한도(1만)가 있다. 한도를 넘으면 맵을 더 만들지 않고 422 로 끝낸다
    @Test
    void nestedFieldNamesAreCappedLikeJson() throws Exception {
        StringBuilder over = new StringBuilder();
        for (int i = 0; i < RequestNormalizeFilter.MAX_INPUT_VARS; i++) {
            over.append(i == 0 ? "" : "&").append("a").append(i).append("[]".repeat(RequestNormalizeFilter.MAX_INPUT_NESTING - 1)).append("=1");
        }
        var res = new org.springframework.mock.web.MockHttpServletResponse();
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        req.setContentType(FORM);
        req.setContent(over.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        boolean[] passed = {false};
        new RequestNormalizeFilter().doFilter(req, res, (rq, rs) -> passed[0] = true);
        assertFalse(passed[0]);
        assertEquals(422, res.getStatus());
        assertTrue(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("\"errors\":{\"request\""));

        // 한도 안(화면이 보내는 만큼)은 그대로 지나간다
        StringBuilder ok = new StringBuilder();
        for (int i = 0; i < RequestNormalizeFilter.MAX_INPUT_VARS; i++) {
            ok.append(i == 0 ? "" : "&").append("items[").append(i / 3).append("][f").append(i % 3).append("]=1");
        }
        assertTrue(passedBody(FORM, ok.toString().getBytes()).startsWith("{\"items\":["));
    }

    @Test
    void nestCountsOnlyWhatItBuilds() {
        // 같은 가지를 공유하는 칸은 중간 맵을 한 번만 센다: 3단 칸 5000개(가지 1개 공유)는 5001 + 1 개
        java.util.List<String[]> shared = new java.util.ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            shared.add(new String[] {"a[b][c" + i + "]", "1"});
        }
        assertEquals(1, RequestNormalizeFilter.nest(shared).size());
        java.util.List<String[]> distinct = new java.util.ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            distinct.add(new String[] {"a" + i + "[b][c]", "1"});   // 가지마다 맵 2개 + 값 1개 = 3개씩, 합 15000
        }
        org.junit.jupiter.api.Assertions.assertThrows(RequestNormalizeFilter.TooManyItemsException.class, () -> RequestNormalizeFilter.nest(distinct));
    }

    @Test
    void multipartFieldNamesAreCappedAndNotSwallowedAsEmptyBody() throws Exception {
        var req = new org.springframework.mock.web.MockMultipartHttpServletRequest();
        req.setMethod("POST");
        req.setRequestURI("/api/x");
        req.setContentType("multipart/form-data; boundary=x");
        for (int i = 0; i < 999; i++) {
            req.addPart(new org.springframework.mock.web.MockPart("a" + i + "[]".repeat(RequestNormalizeFilter.MAX_INPUT_NESTING - 1), "1".getBytes()));
        }
        var res = new org.springframework.mock.web.MockHttpServletResponse();
        boolean[] passed = {false};
        new RequestNormalizeFilter().doFilter(req, res, (rq, rs) -> passed[0] = true);
        assertFalse(passed[0]);
        assertEquals(422, res.getStatus());
    }

    // ---- 본문을 읽고 푸는 동시 처리 수 ----

    private static org.springframework.mock.web.MockHttpServletRequest slowBodyRequest(java.util.concurrent.CountDownLatch inside, java.util.concurrent.CountDownLatch release) {
        var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x") {
            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                inside.countDown();
                try {
                    release.await(20, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.getInputStream();
            }
        };
        req.setContentType("application/json");
        req.setContent("{\"a\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return req;
    }

    @Test
    void parsingSlotsAreLimitedAndGivenBack() throws Exception {
        var filter = new RequestNormalizeFilter(2, 200);
        var inside = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var done = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 2; i++) {
                done.add(pool.submit(() -> {
                    boolean[] passed = {false};
                    filter.doFilter(slowBodyRequest(inside, release), new org.springframework.mock.web.MockHttpServletResponse(), (rq, rs) -> passed[0] = true);
                    return passed[0];
                }));
            }
            assertTrue(inside.await(20, java.util.concurrent.TimeUnit.SECONDS));
            // 자리 2개가 읽는 중이라 세 번째는 기다리다 503
            var busy = new org.springframework.mock.web.MockHttpServletResponse();
            boolean[] passed = {false};
            filter.doFilter(jsonRequest(100), busy, (rq, rs) -> passed[0] = true);
            assertEquals(503, busy.getStatus());
            assertEquals("1", busy.getHeader("Retry-After"));
            assertFalse(passed[0]);
            // GET 은 본문이 없어 자리를 쓰지 않는다
            boolean[] get = {false};
            filter.doFilter(new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/x"), new org.springframework.mock.web.MockHttpServletResponse(), (rq, rs) -> get[0] = true);
            assertTrue(get[0]);
            release.countDown();
            for (var f : done) {
                assertTrue(f.get(20, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertEquals(200, sendJson(100, filter));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void parsingSlotIsGivenBackOnEveryExit() throws Exception {
        var filter = new RequestNormalizeFilter(1, 100);
        // 한도 초과(422), 크기 초과(413), 컨트롤러 오류, 정상 어느 쪽으로 끝나도 자리가 돌아와야 다음 요청이 지나간다
        StringBuilder over = new StringBuilder();
        for (int i = 0; i < RequestNormalizeFilter.MAX_INPUT_VARS; i++) {
            over.append(i == 0 ? "" : "&").append("a").append(i).append("[]".repeat(RequestNormalizeFilter.MAX_INPUT_NESTING - 1)).append("=1");
        }
        var tooMany = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        tooMany.setContentType(FORM);
        tooMany.setContent(over.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var r1 = new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(tooMany, r1, (rq, rs) -> org.junit.jupiter.api.Assertions.fail("지나가면 안 된다"));
        assertEquals(422, r1.getStatus());
        assertEquals(200, sendJson(100, filter));

        var r2 = new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(jsonRequest(RequestNormalizeFilter.MAX_BODY + 1), r2, (rq, rs) -> org.junit.jupiter.api.Assertions.fail("지나가면 안 된다"));
        assertEquals(413, r2.getStatus());
        assertEquals(200, sendJson(100, filter));

        try {
            filter.doFilter(jsonRequest(100), new org.springframework.mock.web.MockHttpServletResponse(), (rq, rs) -> {
                throw new IllegalStateException("컨트롤러 오류");
            });
        } catch (IllegalStateException expected) {
            // 컨트롤러가 던져도 자리는 이미 돌려줬다
        }
        assertEquals(200, sendJson(100, filter));
    }

    // 칸이 200개를 넘는 multipart 는 요청이 끝날 때까지 자리를 쥐고, 그 이하는 읽은 직후 돌려준다
    @Test
    void heavyMultipartHoldsItsSlotUntilTheRequestEnds() throws Exception {
        for (int parts : new int[] {RequestNormalizeFilter.HOLD_PARTS, RequestNormalizeFilter.HOLD_PARTS + 1}) {
            var filter = new RequestNormalizeFilter(1, 100);
            var inside = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var first = new org.springframework.mock.web.MockMultipartHttpServletRequest();
                first.setMethod("POST");
                first.setRequestURI("/api/x");
                first.setContentType("multipart/form-data; boundary=x");
                for (int i = 0; i < parts; i++) {
                    first.addPart(new org.springframework.mock.web.MockPart("a" + i, "1".getBytes()));
                }
                var done = pool.submit(() -> {
                    filter.doFilter(first, new org.springframework.mock.web.MockHttpServletResponse(), (rq, rs) -> {
                        inside.countDown();
                        try {
                            release.await(20, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    return true;
                });
                assertTrue(inside.await(20, java.util.concurrent.TimeUnit.SECONDS));
                // 첫 요청이 컨트롤러 안에 있는 동안 다른 요청이 지나가는가
                int status = sendJson(100, filter);
                assertEquals(parts > RequestNormalizeFilter.HOLD_PARTS ? 503 : 200, status, parts + "칸");
                release.countDown();
                assertTrue(done.get(20, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(200, sendJson(100, filter));   // 끝나면 자리가 돌아온다
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    // 풀어 쓴 JSON 이 원본보다 커질 수 있다(제어문자 1바이트가 6바이트). 결과도 본문 한도(1MB)를 넘으면 422
    @Test
    void serializedOutputIsCappedToo() throws Exception {
        for (int pieces : new int[] {100_000, 200_000}) {
            var res = new org.springframework.mock.web.MockHttpServletResponse();
            var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
            req.setContentType(FORM);
            req.setContent(("a=" + "%01".repeat(pieces)).getBytes(java.nio.charset.StandardCharsets.UTF_8));   // 원본 300KB / 600KB, 풀어 쓰면 600KB / 1.2MB
            boolean[] passed = {false};
            new RequestNormalizeFilter().doFilter(req, res, (rq, rs) -> passed[0] = true);
            assertEquals(pieces < 150_000, passed[0], "form " + pieces);
            if (!passed[0]) {
                assertEquals(422, res.getStatus());
                assertTrue(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("\"errors\""));
            }
        }
        for (int chars : new int[] {100_000, 200_000}) {   // multipart 는 제어문자 한 글자가 1바이트
            var res = new org.springframework.mock.web.MockHttpServletResponse();
            var mp = new org.springframework.mock.web.MockMultipartHttpServletRequest();
            mp.setMethod("POST");
            mp.setRequestURI("/api/x");
            mp.setContentType("multipart/form-data; boundary=x");
            mp.addPart(new org.springframework.mock.web.MockPart("a", "\u0001".repeat(chars).getBytes()));
            boolean[] passed = {false};
            new RequestNormalizeFilter().doFilter(mp, res, (rq, rs) -> passed[0] = true);
            assertEquals(chars < 150_000, passed[0], "multipart " + chars);
            if (!passed[0]) {
                assertEquals(422, res.getStatus());
            }
        }
    }

    // 줄바꿈 정리, 공백 정리, _method 읽기를 한 번의 파싱으로 하되 결과는 예전과 같다
    @Test
    void onePassCleaningKeepsEachStepsMeaning() {
        var c = RequestNormalizeFilter.normalizeBody("{\"_method\":\" patch\\r\\n\",\"a\":\" x\\r\\ny \",\"password\":\" p\\r\\n\",\"e\":\"  \",\"n\":[\" 1 \",{\"k\":\"\\r\\n\"}]}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var out = new tools.jackson.databind.json.JsonMapper().readTree(c.bytes());
        assertEquals("x\ny", out.get("a").asString());              // CRLF → LF 한 뒤 앞뒤 공백 제거
        assertEquals(" p\r\n", out.get("password").asString());     // 비밀번호는 둘 다 그대로
        assertTrue(out.get("e").isNull());                            // 공백뿐이면 null
        assertEquals("1", out.get("n").get(0).asString());
        assertTrue(out.get("n").get(1).get("k").isNull());            // CRLF → LF 한 뒤 공백뿐이라 null
        assertEquals(" patch\n", c.method());                         // 줄바꿈은 정리하고 공백은 정리하기 전 값 (예전 methodOverride 가 보던 값)
        // 바뀐 게 없으면 받은 바이트 그대로
        byte[] same = "{\"a\":1.10,\"b\":\"x\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(same, RequestNormalizeFilter.normalizeBody(same).bytes());
        assertEquals(null, RequestNormalizeFilter.normalizeBody(same).method());
    }

    // 웹은 PATCH 를 POST + _method=patch 로 보낸다 (multipart, form, JSON 모두). 한 번의 파싱으로 바꿔도 메서드는 그대로 덮어쓴다
    @Test
    void methodOverrideStillWorksOnEveryBodyType() throws Exception {
        String[] seen = new String[1];
        jakarta.servlet.FilterChain grab = (rq, rs) -> seen[0] = ((jakarta.servlet.http.HttpServletRequest) rq).getMethod();

        var mp = new org.springframework.mock.web.MockMultipartHttpServletRequest();
        mp.setMethod("POST");
        mp.setRequestURI("/api/x");
        mp.setContentType("multipart/form-data; boundary=x");
        mp.addPart(new org.springframework.mock.web.MockPart("_method", "patch".getBytes()));
        mp.addPart(new org.springframework.mock.web.MockPart("a", "1".getBytes()));
        new RequestNormalizeFilter().doFilter(mp, new org.springframework.mock.web.MockHttpServletResponse(), grab);
        assertEquals("PATCH", seen[0]);

        for (String[] c : new String[][] {{FORM, "_method=delete&a=1"}, {"application/json", "{\"_method\":\"put\",\"a\":1}"}}) {
            var req = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
            req.setContentType(c[0]);
            req.setContent(c[1].getBytes(java.nio.charset.StandardCharsets.UTF_8));
            new RequestNormalizeFilter().doFilter(req, new org.springframework.mock.web.MockHttpServletResponse(), grab);
            assertEquals(c[1].contains("delete") ? "DELETE" : "PUT", seen[0], c[0]);
        }
        // 허용하지 않는 메서드는 400
        var bad = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/x");
        bad.setContentType(FORM);
        bad.setContent("_method=bogus".getBytes());
        var res = new org.springframework.mock.web.MockHttpServletResponse();
        new RequestNormalizeFilter().doFilter(bad, res, (rq, rs) -> org.junit.jupiter.api.Assertions.fail("지나가면 안 된다"));
        assertEquals(400, res.getStatus());
    }
}
