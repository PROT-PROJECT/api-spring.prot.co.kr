package kr.co.prot.api.config;

import kr.co.prot.api.common.Rules;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP(Laravel) 가 입력을 읽는 방식에 맞춘다.
 * - 쿼리: 같은 키가 겹치면 마지막 값(a=1&a=2 → 2), 깨진 퍼센트 인코딩·빈 키는 건너뛰거나 글자 그대로 둔다. 오류로 막지 않는다.
 *   단 a[]=1&a[]=2 처럼 [] 로 끝나는 키는 값을 모두 둔다.
 * - 본문: JSON 이 아니거나 깨졌거나 객체가 아니면 빈 입력으로 본다 (PHP 는 422 검증 오류가 된다). form-urlencoded 는 JSON 객체로 바꿔 준다.
 *   multipart/form-data 는 글 필드만 form 과 같게 JSON 으로 바꾼다 (웹 화면은 쓰기를 모두 multipart 로 보낸다). 파일 파트는 요청 속성(media.Uploads)에 모으고 본문에는 그 자리에 표식 글자(~upload:N~)를 둔다. 중첩 키 a[b], a[0], a[] 는 PHP 처럼 배열이 된다. POST 의 _method 필드, 쿼리, 헤더로 메서드를 바꾼다 (PHP 와 같게). 8MB(PHP post_max_size)를 넘는 본문도 빈 입력이다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestNormalizeFilter extends OncePerRequestFilter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    // 한 요청이 메모리로 읽는 본문의 한도: JSON, form 은 본문 전체, multipart 는 글 칸의 합계 (파일 파트는 디스크로 가고 요청 전체 한도는 spring.servlet.multipart.max-request-size).
    // 웹의 정상 요청은 수 KB 이고 서버가 검사하는 가장 긴 글도 2048자라 1MB 면 넉넉하다. 본문은 읽은 뒤 서너 번 복사되므로 8MB 를 여러 개 동시에 받으면 256m 힙에서 서버가 죽었다
    static final int MAX_BODY = 1024 * 1024;
    // 동시에 메모리에 들고 있는 본문 바이트의 합계 예산. 본문 하나는 읽기 전에 Content-Length (없으면 MAX_BODY) 만큼 예약하고 요청이 끝나면 돌려준다.
    // 모자라면 읽지 않고 503 (Retry-After). 복사본까지 치면 예산의 4~5배가 힙에 놓일 수 있어 256m 힙에서도 버티는 값이다
    static final long BUFFER_BUDGET = 16L * 1024 * 1024;
    private final java.util.concurrent.atomic.AtomicLong buffered = new java.util.concurrent.atomic.AtomicLong();
    // 본문을 읽고 풀어 쓰는 일을 동시에 하는 요청 수. multipart 는 getParts() 가 칸마다 객체를 만들고 form, JSON 도 읽은 뒤 트리를 만들어, 작은 요청 수백 개가 한꺼번에 오면 바이트 예산(위)으로는 막지 못하는 힙을 먹는다.
    // 컨트롤러에 넘기기 전에 돌려주므로 오래 걸리는 처리(사진 변환 등)가 자리를 잡고 있지 않는다. 자리가 안 나면 PARSE_WAIT_SECONDS 뒤 503 (Retry-After)
    static final int PARSE_PERMITS = 8;
    static final long PARSE_WAIT_SECONDS = 5;
    // 칸이 이보다 많은 multipart 는 요청이 끝날 때까지 자리를 쥔다. 읽은 뒤에도 칸마다 만든 객체가 요청에 남아 있어서다.
    // 웹의 정상 저장은 가장 큰 것(루틴)이 50칸 안팎이라 여기에 걸리지 않고, 사진 저장 같은 일반 요청은 읽은 직후 자리를 돌려준다
    static final int HOLD_PARTS = 200;
    private final java.util.concurrent.Semaphore parsing;
    private final long parseWaitMillis;

    public RequestNormalizeFilter() {
        this(PARSE_PERMITS, PARSE_WAIT_SECONDS * 1000);
    }

    RequestNormalizeFilter(int parsePermits, long parseWaitMillis) {
        this.parsing = new java.util.concurrent.Semaphore(parsePermits);
        this.parseWaitMillis = parseWaitMillis;
    }
    // PHP max_file_uploads 기본값. 한 요청에서 이보다 많은 파일은 받지 않는다 (PHP 도 넘는 파일은 버린다). 파일마다 변환이 돌아 한 요청이 서버를 오래 잡지 못하게 하는 한도이기도 하다
    static final int MAX_FILES = 20;
    // JSON 본문에 든 값(글자, 숫자, 배열, 객체)의 수 한도. 웹의 정상 사용은 루틴 저장 52칸 안팎이고 multipart 는 칸 1000개(PHP max_input_vars)라 그 10배다.
    // 수십만 개짜리 배열은 읽는 것만으로 힙을 먹고 항목마다 검사가 돌아 서버가 죽을 수 있어, 파싱하기 전에 토큰만 세어 막는다
    public static final int MAX_JSON_ITEMS = 10_000;
    // PHP max_input_vars. form 본문은 & 로 나눈 조각을 앞에서부터 (빈 조각도 세어) 1001개까지만 읽고 나머지는 버린다 (PHP 8.5 로 확인: 1000개 뒤 하나가 더 남는다)
    static final int MAX_INPUT_VARS = 1000;
    // PHP max_input_nesting_level. a[b][c] 처럼 대괄호가 이보다 많이 겹친 칸은 통째로 버린다 (PHP 8.5 로 확인: 대괄호 64개는 남고 65개는 버려진다. 같은 이름의 다른 칸은 그대로)
    static final int MAX_INPUT_NESTING = 64;
    // 칸 이름 한 개의 글자 수 한도. Jackson 이 JSON 필드 이름을 5만 글자까지만 읽어(StreamReadConstraints), 그보다 긴 이름은 컨트롤러에서 서버 오류(500)가 된다. 어느 라우트도 이런 이름은 쓰지 않아 버린다
    static final int MAX_KEY_LENGTH = 50_000;
    private static final byte[] EMPTY_OBJECT = "{}".getBytes(StandardCharsets.UTF_8);

    /** 예산에서 n 바이트를 예약한다. 모자라면 false */
    private boolean reserve(long n) {
        while (true) {
            long now = buffered.get();
            if (now + n > BUFFER_BUDGET) {
                return false;
            }
            if (buffered.compareAndSet(now, now + n)) {
                return true;
            }
        }
    }

    /** 지금 예약된 바이트 (시험용) */
    long bufferedBytes() {
        return buffered.get();
    }

    /** 칸 이름을 풀어 만든 맵과 값의 총수가 MAX_JSON_ITEMS 를 넘었다 (JSON 본문의 한도와 같다). 맵을 더 만들지 않고 422 로 끝낸다 */
    static final class TooManyItemsException extends RuntimeException {
        TooManyItemsException() {
            super("요청 항목이 너무 많습니다.", null, false, false);
        }
    }

    private static void refuseTooManyItems(HttpServletResponse res) throws IOException {
        refuseInvalid(res, "요청 항목이 너무 많습니다. (최대 " + MAX_JSON_ITEMS + "개)");
    }

    /** 422 {message, errors} (검증 실패와 같은 모양) */
    private static void refuseInvalid(HttpServletResponse res, String message) throws IOException {
        res.setStatus(422);
        res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write("{\"message\":\"" + message + "\",\"errors\":{\"request\":[\"" + message + "\"]}}");
    }

    /** 칸 이름을 풀어 만든 맵을 JSON 으로 쓴다. 제어문자 한 글자가 6바이트(\\u00XX)가 되는 등 원본보다 커질 수 있어 결과도 본문 한도(MAX_BODY)를 넘으면 받지 않는다 */
    private static byte[] serialize(Map<String, Object> nested) {
        byte[] json = JSON.writeValueAsBytes(nested);
        if (json.length > MAX_BODY) {
            throw new PayloadLimitException();
        }
        return json;
    }

    /** multipart 가 Tomcat 한도(글 합계 1MB, 칸 1000개, 파일 32MB, 요청 64MB)를 넘었다 */
    static final class PayloadLimitException extends RuntimeException {
        PayloadLimitException() {
            super("multipart 본문이 한도를 넘었습니다.", null, false, false);
        }
    }

    private static void refuse(HttpServletResponse res, int status, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        if (status == 503) {
            res.setHeader("Retry-After", "1");
        }
        res.getWriter().write("{\"message\":\"" + message + "\"}");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        long[] held = {0};
        try {
            normalizeAndContinue(req, res, chain, held);
        } finally {
            // 요청이 끝나면 (오류, 중단 포함) 예약한 바이트를 돌려준다
            buffered.addAndGet(-held[0]);
        }
    }

    private void normalizeAndContinue(HttpServletRequest req, HttpServletResponse res, FilterChain chain, long[] held) throws ServletException, IOException {
        String type = req.getContentType() == null ? "" : req.getContentType().toLowerCase();
        Map<String, String[]> query = parse(req.getQueryString());
        byte[] body = null;
        String method = req.getMethod();
        String override = null;
        boolean permit = false;
        boolean[] heavy = {false};
        try {
            if (!method.equals("GET") && !method.equals("HEAD") && !method.equals("OPTIONS") && !method.equals("TRACE")) {
                if (!acquireParsing(res)) {
                    return;
                }
                permit = true;
                byte[] raw;
                if (type.startsWith("multipart/")) {
                    // 웹 화면(axios)은 GET 이 아닌 요청을 모두 multipart 로 보낸다. 글 필드만 PHP 가 읽는 모양의 JSON 으로 바꾼다 (파일 파트는 요청 속성에 모은다)
                    try {
                        raw = multipartToJson(req, held, heavy);
                    } catch (TooManyItemsException e) {
                        refuseTooManyItems(res);
                        return;
                    } catch (PayloadLimitException e) {
                        refuseInvalid(res, "요청 내용이 너무 큽니다. (글 합계 최대 1MB, 전체 최대 64MB)");
                        return;
                    }
                    if (raw == null) {
                        refuse(res, 503, "서버가 바빠 요청을 받지 못했습니다. 잠시 후 다시 시도해주세요.");
                        return;
                    }
                } else {
                    long length = req.getContentLengthLong();
                    if (length > MAX_BODY) {
                        refuse(res, 413, "요청 본문이 너무 큽니다. (최대 1MB)");
                        return;
                    }
                    long want = length >= 0 ? length : MAX_BODY;
                    if (!reserve(want)) {
                        refuse(res, 503, "서버가 바빠 요청을 받지 못했습니다. 잠시 후 다시 시도해주세요.");
                        return;
                    }
                    held[0] = want;
                    raw = read(req);
                    if (raw == null) {
                        refuse(res, 413, "요청 본문이 너무 큽니다. (최대 1MB)");
                        return;
                    }
                    if (raw.length > 0 && isJson(type) && tooManyItems(raw)) {
                        refuseTooManyItems(res);
                        return;
                    }
                    try {
                        raw = raw.length == 0 ? raw : normalize(raw, type);
                    } catch (TooManyItemsException e) {
                        refuseTooManyItems(res);
                        return;
                    } catch (PayloadLimitException e) {
                        refuseInvalid(res, "요청 내용이 너무 큽니다. (최대 1MB)");
                        return;
                    }
                }
                if (method.equals("DELETE")) {
                    try {
                        raw = mergeQuery(raw, req.getQueryString());
                        if (tooManyItems(raw)) {
                            refuseTooManyItems(res);
                            return;
                        }
                    } catch (TooManyItemsException e) {
                        refuseTooManyItems(res);
                        return;
                    } catch (PayloadLimitException e) {
                        refuseInvalid(res, "요청 내용이 너무 큽니다. (최대 1MB)");
                        return;
                    }
                }
                Cleaned cleaned = normalizeBody(raw);
                body = cleaned.bytes();
                if (method.equals("POST")) {
                    override = methodOverride(req, cleaned.method(), query);
                    if (override != null && !ALLOWED_OVERRIDE.contains(override)) {
                        res.setStatus(400);
                        res.setContentType("application/json;charset=UTF-8");
                        res.getWriter().write("{\"message\":\"Bad Request\"}");
                        return;
                    }
                }
            }
            // 컨트롤러에 넘기기 전에 자리를 돌려준다 (본문은 이미 다 풀었다). 칸이 아주 많은 multipart 만 요청이 끝날 때까지 쥔다
            if (permit && !heavy[0]) {
                parsing.release();
                permit = false;
            }
            chain.doFilter(new Normalized(req, query, body, override), res);
        } finally {
            if (permit) {
                parsing.release();
            }
        }
    }

    /** 본문 읽기 자리를 얻는다. 못 얻으면 503 을 써 두고 false */
    private boolean acquireParsing(HttpServletResponse res) throws IOException {
        try {
            if (parsing.tryAcquire(parseWaitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        refuse(res, 503, "서버가 바빠 요청을 받지 못했습니다. 잠시 후 다시 시도해주세요.");
        return false;
    }

    // Symfony Request::getMethod: POST 일 때만, 헤더 X-HTTP-Method-Override, 본문(JSON 이든 form 이든)의 _method, 쿼리의 _method 순서
    private static final java.util.Set<String> ALLOWED_OVERRIDE = java.util.Set.of("HEAD", "GET", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "PATCH", "PURGE", "TRACE");

    private static String methodOverride(HttpServletRequest req, String bodyMethod, Map<String, String[]> query) {
        String o = req.getHeader("X-HTTP-Method-Override");
        if (o == null || o.isEmpty()) {
            o = bodyMethod;
            if (o == null && query.containsKey("_method")) {
                o = query.get("_method")[0];
            }
        }
        return o == null || o.isEmpty() ? null : o.toUpperCase();
    }

    // NormalizeLineEndings 미들웨어: 글자 값의 CRLF 를 LF 로 (브라우저는 multipart 글 필드의 줄바꿈을 CRLF 로 보낸다). 최상위 비밀번호 칸은 그대로 둔다
    private static final java.util.Set<String> KEEP_LINE_ENDINGS = java.util.Set.of("current_password", "password", "password_confirmation");
    // TrimStrings, ConvertEmptyStringsToNull 미들웨어: 모든 글자 값(중첩 배열 안까지)의 앞뒤 공백을 지우고 빈 문자열은 null 로. 최상위 비밀번호, description 칸은 trim 하지 않는다 (빈 값은 null)
    private static final java.util.Set<String> KEEP_TRIM = java.util.Set.of("current_password", "password", "password_confirmation", "description");

    /** 정리한 본문과, 줄바꿈을 정리한 뒤 공백을 정리하기 전의 _method 글자 (메서드 덮어쓰기가 보는 값) */
    record Cleaned(byte[] bytes, String method) {
    }

    /** JSON 본문에 줄바꿈 \\r 이스케이프가 있는가. 본문을 글자로 한 번 더 복사하지 않고 바이트로 찾는다 */
    private static boolean hasEscapedCr(byte[] raw) {
        for (int i = 0; i + 1 < raw.length; i++) {
            if (raw[i] == '\\' && raw[i + 1] == 'r') {
                return true;
            }
        }
        return false;
    }

    /**
     * 줄바꿈 정리와 공백 정리를 한 번의 파싱으로 한다 (본문을 두 번 읽고 두 번 쓰지 않는다). 바뀐 게 없으면 받은 바이트를 그대로 돌려준다.
     * 이 단계의 본문은 앞 단계가 만든 JSON 객체라 파싱에 실패하거나 객체가 아니면 그대로 둔다
     */
    @SuppressWarnings("unchecked")
    static Cleaned normalizeBody(byte[] raw) {
        if (raw.length == 0) {
            return new Cleaned(raw, null);
        }
        try {
            Object tree = JSON.readValue(raw, Object.class);
            if (!(tree instanceof Map)) {
                return new Cleaned(raw, null);
            }
            Map<String, Object> m = (Map<String, Object>) tree;
            boolean crlf = hasEscapedCr(raw);
            if (crlf) {
                m.replaceAll((k, v) -> KEEP_LINE_ENDINGS.contains(k) ? v : lf(v));
            }
            String method = m.get("_method") instanceof String str ? str : null;
            boolean[] changed = {crlf};
            m.replaceAll((k, v) -> v instanceof String str && KEEP_TRIM.contains(k) ? (str.isEmpty() ? mark(changed) : str) : clean(v, changed));
            return new Cleaned(changed[0] ? JSON.writeValueAsBytes(m) : raw, method);
        } catch (RuntimeException e) {
            return new Cleaned(raw, null);
        }
    }

    /** 공백과 빈 문자열만 정리한다 (시험용) */
    static byte[] trimAndNullEmpty(byte[] raw) {
        return normalizeBody(raw).bytes();
    }

    private static Object mark(boolean[] changed) {
        changed[0] = true;
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Object clean(Object v, boolean[] changed) {
        if (v instanceof String str) {
            String t = Rules.phpTrim(str);
            if (t.isEmpty()) {
                return mark(changed);
            }
            changed[0] |= !t.equals(str);
            return t;
        }
        if (v instanceof Map) {
            ((Map<String, Object>) v).replaceAll((k, x) -> clean(x, changed));
        } else if (v instanceof List) {
            ((List<Object>) v).replaceAll(x -> clean(x, changed));
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private static Object lf(Object v) {
        if (v instanceof String str) {
            return str.replace("\r\n", "\n");
        }
        if (v instanceof Map) {
            ((Map<String, Object>) v).replaceAll((k, x) -> lf(x));
        } else if (v instanceof List) {
            ((List<Object>) v).replaceAll(RequestNormalizeFilter::lf);
        }
        return v;
    }

    /** multipart 의 글 칸을 JSON 으로 바꾼다. 글 칸 합계를 예산에서 예약하지 못하면 null (바쁨) */
    private byte[] multipartToJson(HttpServletRequest req, long[] held, boolean[] heavy) {
        try {
            List<String[]> pairs = new java.util.ArrayList<>();
            List<kr.co.prot.api.media.Upload> files = new java.util.ArrayList<>();
            String nonce = kr.co.prot.api.media.Uploads.newNonce();
            java.util.Collection<jakarta.servlet.http.Part> parts;
            try {
                parts = req.getParts();
            } catch (IllegalStateException e) {
                // Tomcat 이 한도(max-http-form-post-size, max-part-count, max-file-size, max-request-size)를 넘은 요청에 던진다
                throw new PayloadLimitException();
            }
            heavy[0] = parts.size() > HOLD_PARTS;
            // 파일 파트는 이미 디스크에 있다. 메모리로 읽는 것은 글 칸뿐이라 그 크기(글 칸 합계는 Tomcat 이 max-http-form-post-size 로 이미 막았다)만큼 예약한다
            long text = 0;
            for (var part : parts) {
                if (part.getSubmittedFileName() == null) {
                    text += part.getSize() + part.getName().length();
                }
            }
            if (!reserve(text)) {
                return null;
            }
            held[0] = text;
            for (var part : parts) {
                if (part.getSubmittedFileName() != null) {
                    // 파일을 고르지 않은 칸(이름도 내용도 없음)은 PHP 에서도 값이 없다
                    if (part.getSubmittedFileName().isEmpty() && part.getSize() == 0) {
                        continue;
                    }
                    if (files.size() >= MAX_FILES) {
                        continue;
                    }
                    // 파일은 요청 속성에 모아 두고, 본문 JSON 의 그 자리에는 이 요청만 아는 값이 든 표식 글자를 넣는다 (kr.co.prot.api.media.Uploads)
                    pairs.add(new String[] {part.getName(), kr.co.prot.api.media.Uploads.marker(nonce, files.size())});
                    files.add(new kr.co.prot.api.media.Upload(part));
                    continue;
                }
                pairs.add(new String[] {part.getName(), new String(part.getInputStream().readAllBytes(), StandardCharsets.UTF_8)});
            }
            byte[] json = serialize(nest(pairs));
            if (!files.isEmpty()) {
                req.setAttribute(kr.co.prot.api.media.Uploads.ATTR, new kr.co.prot.api.media.Uploads(files, nonce));
            }
            return json;
        } catch (TooManyItemsException | PayloadLimitException e) {
            throw e;
        } catch (IOException | ServletException | RuntimeException e) {
            // 한도(칸 수, 글 합계, 요청 크기)를 넘으면 여기로 온다. 값은 남기지 않고 종류만 기록해 "입력해주세요" 의 원인을 찾을 수 있게 한다
            org.slf4j.LoggerFactory.getLogger(RequestNormalizeFilter.class).warn("multipart 본문을 읽지 못해 빈 본문으로 처리함: {}", e.getClass().getSimpleName());
            return EMPTY_OBJECT;
        }
    }

    /**
     * 칸 이름 a[b][c] 를 [a, b, c] 로 나눈다. 모양이 맞지 않으면(여는 대괄호가 맨 앞이거나 닫히지 않음) 이름 전체가 한 칸이다.
     * 정규식은 대괄호가 수천 개 겹치면 스택이 넘쳐 서버 오류가 나므로 직접 읽는다. 대괄호가 MAX_INPUT_NESTING 개를 넘으면 null (그 칸은 버린다)
     */
    static List<String> keyPath(String key) {
        int open = key.indexOf('[');
        if (open < 0 || open == 0) {
            return List.of(key);
        }
        List<String> path = new java.util.ArrayList<>();
        path.add(key.substring(0, open));
        int pos = open;
        while (pos < key.length()) {
            if (key.charAt(pos) != '[') {
                return List.of(key);
            }
            int close = key.indexOf(']', pos + 1);
            if (close < 0) {
                return List.of(key);
            }
            if (path.size() > MAX_INPUT_NESTING) {
                return null;
            }
            path.add(key.substring(pos + 1, close));
            pos = close + 1;
        }
        return path;
    }

    /** PHP 의 입력 해석: a[b][c]=1, a[0]=x, a[]=y 는 중첩 배열이 된다. 키 번호가 0 부터 이어지면 목록이다. 값은 모두 문자열 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> nest(List<String[]> pairs) {
        Map<String, Object> root = new LinkedHashMap<>();
        // 만든 맵과 값의 총수. 작은 본문이 칸 이름의 대괄호로 수만 개의 맵을 만들게 하지 못하도록 한도(MAX_JSON_ITEMS)를 넘기 전에 멈춘다
        int items = 1;
        for (String[] kv : pairs) {
            List<String> path = kv[0].length() > MAX_KEY_LENGTH ? null : keyPath(kv[0]);
            if (path == null) {
                continue;
            }
            Map<String, Object> cur = root;
            for (int i = 0; i < path.size(); i++) {
                String k = path.get(i).isEmpty() ? String.valueOf(nextIndex(cur)) : path.get(i);
                if (i == path.size() - 1) {
                    if (++items > MAX_JSON_ITEMS) {
                        throw new TooManyItemsException();
                    }
                    cur.put(k, kv[1]);
                } else {
                    Object child = cur.get(k);
                    if (!(child instanceof Map)) {
                        if (++items > MAX_JSON_ITEMS) {
                            throw new TooManyItemsException();
                        }
                        child = new LinkedHashMap<String, Object>();
                        cur.put(k, child);
                    }
                    cur = (Map<String, Object>) child;
                }
            }
        }
        // 루트는 키가 0, 1, ... 이어도 목록으로 바꾸지 않는다 (?0=1 이 ClassCastException 으로 500 이 되던 것). 아래 칸만 목록이 된다
        root.replaceAll((k, v) -> finish(v));
        return root;
    }

    private static int nextIndex(Map<String, Object> m) {
        int max = -1;
        for (String k : m.keySet()) {
            if (k.matches("\\d{1,9}")) {
                max = Math.max(max, Integer.parseInt(k));
            }
        }
        return max + 1;
    }

    @SuppressWarnings("unchecked")
    private static Object finish(Object o) {
        if (!(o instanceof Map)) {
            return o;
        }
        Map<String, Object> m = (Map<String, Object>) o;
        m.replaceAll((k, v) -> finish(v));
        int i = 0;
        for (String k : m.keySet()) {
            if (!k.equals(String.valueOf(i++))) {
                return m;
            }
        }
        return m.isEmpty() ? m : new java.util.ArrayList<>(m.values());
    }

    /** 본문을 MAX_BODY 까지 읽는다. 넘으면 null */
    private static byte[] read(HttpServletRequest req) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (var in = req.getInputStream()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > MAX_BODY) {
                    return null;
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static boolean isJson(String type) {
        return type.contains("/json") || type.contains("+json");
    }

    /** JSON 본문의 값 개수가 한도를 넘는가. 파서 토큰만 훑어 트리를 만들지 않는다 (JSON 이 아니면 false, 그 뒤 처리가 빈 입력으로 본다) */
    static boolean tooManyItems(byte[] raw) {
        try (var parser = JSON.createParser(raw)) {
            int n = 0;
            for (var t = parser.nextToken(); t != null; t = parser.nextToken()) {
                if ((t.isScalarValue() || t.isStructStart()) && ++n > MAX_JSON_ITEMS) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /**
     * DELETE 의 쿼리를 본문에 합친다. 웹 화면(axios)은 DELETE 의 값을 본문이 아니라 쿼리(?ids[]=1, ?withdraw_reason=PRICE)로 보내고,
     * PHP 는 쿼리와 본문을 합쳐 읽는다 (최상위 키 기준, 같은 키는 본문이 이긴다). 컨트롤러는 본문만 읽으므로 여기서 한 번에 맞춘다.
     * a[], a[0], a[b] 는 form 본문과 같은 방법(nest)으로 배열이 된다. 다른 메서드는 웹이 쿼리를 쓰지 않아 건드리지 않는다.
     */
    @SuppressWarnings("unchecked")
    static byte[] mergeQuery(byte[] raw, String qs) {
        if (qs == null || qs.isEmpty()) {
            return raw;
        }
        Map<String, Object> query = nest(formPairs(qs.getBytes(StandardCharsets.UTF_8)));
        if (query.isEmpty()) {
            return raw;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        if (raw.length > 0) {
            try {
                if (JSON.readValue(raw, Object.class) instanceof Map<?, ?> m) {
                    merged.putAll((Map<String, Object>) m);
                }
            } catch (RuntimeException e) {
                // 객체가 아닌 본문은 빈 입력으로 본다 (normalize 가 이미 그렇게 바꿔 둔다)
            }
        }
        // 본문이 null 로 보낸 키도 본문 값이다 (putIfAbsent 는 null 을 없는 것으로 본다)
        query.forEach((k, v) -> {
            if (!merged.containsKey(k)) {
                merged.put(k, v);
            }
        });
        return serialize(merged);
    }

    private static byte[] normalize(byte[] raw, String type) {
        if (isJson(type)) {
            try {
                return JSON.readTree(raw).isObject() ? raw : EMPTY_OBJECT;
            } catch (RuntimeException e) {
                return EMPTY_OBJECT;
            }
        }
        if (type.startsWith("application/x-www-form-urlencoded")) {
            return serialize(nest(formPairs(raw)));
        }
        return EMPTY_OBJECT;
    }

    /** form 본문을 & 로 한 조각씩 읽는다. 조각이 MAX_INPUT_VARS+1 개 차면 거기서 멈춘다 (본문 전체를 문자열 배열로 쪼개지 않아, 한 줄로 긴 본문이나 & 만 가득한 본문도 메모리를 먹지 않는다) */
    static List<String[]> formPairs(byte[] raw) {
        List<String[]> pairs = new java.util.ArrayList<>();
        int pos = 0;
        for (int piece = 0; piece <= MAX_INPUT_VARS && pos <= raw.length; piece++) {
            int end = pos;
            int eq = -1;
            while (end < raw.length && raw[end] != '&') {
                if (eq < 0 && raw[end] == '=') {
                    eq = end;
                }
                end++;
            }
            if (end > pos) {
                String key = decode(new String(raw, pos, (eq < 0 ? end : eq) - pos, StandardCharsets.UTF_8));
                if (!key.isEmpty()) {
                    pairs.add(new String[] {key, eq < 0 ? "" : decode(new String(raw, eq + 1, end - eq - 1, StandardCharsets.UTF_8))});
                }
            }
            pos = end + 1;
        }
        return pairs;
    }

    // PHP parse_str 와 비슷하게: & 로 나누고 첫 = 에서 키와 값을 나눈다. 깨진 %XX 는 글자 그대로 둔다
    static Map<String, String[]> parse(String qs) {
        Map<String, String[]> m = new LinkedHashMap<>();
        if (qs == null || qs.isEmpty()) {
            return m;
        }
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = decode(eq < 0 ? pair : pair.substring(0, eq));
            if (key.isEmpty()) {
                continue;
            }
            String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
            String[] old = m.get(key);
            if (old != null && key.endsWith("[]")) {
                String[] more = java.util.Arrays.copyOf(old, old.length + 1);
                more[old.length] = value;
                m.put(key, more);
            } else {
                m.put(key, new String[] {value});
            }
        }
        return m;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // 깨진 %XX 가 있으면 올바른 부분만 풀고 나머지는 그대로 둔다
            StringBuilder b = new StringBuilder();
            var bytes = new ByteArrayOutputStream();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length() + 0 && Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0) {
                    bytes.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                }
                if (bytes.size() > 0) {
                    b.append(bytes.toString(StandardCharsets.UTF_8));
                    bytes.reset();
                }
                b.append(c == '+' ? ' ' : c);
            }
            if (bytes.size() > 0) {
                b.append(bytes.toString(StandardCharsets.UTF_8));
            }
            return b.toString();
        }
    }

    private static class Normalized extends HttpServletRequestWrapper {
        private final Map<String, String[]> query;
        private final byte[] body;
        private final String method;

        Normalized(HttpServletRequest req, Map<String, String[]> query, byte[] body, String method) {
            super(req);
            this.query = query;
            this.body = body;
            this.method = method;
        }

        @Override
        public String getMethod() {
            return method == null ? super.getMethod() : method;
        }

        @Override
        public String getParameter(String name) {
            String[] v = query.get(name);
            return v == null ? null : v[0];
        }

        @Override
        public String[] getParameterValues(String name) {
            return query.get(name);
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            return Collections.unmodifiableMap(query);
        }

        @Override
        public Enumeration<String> getParameterNames() {
            return Collections.enumeration(query.keySet());
        }

        private boolean json() {
            return body != null && body.length > 0;
        }

        // Spring MVC 는 헤더로 형식을 판단하므로 헤더도 바꾼다
        @Override
        public String getHeader(String name) {
            if (json() && name.equalsIgnoreCase("Content-Type")) {
                return "application/json";
            }
            if (body != null && name.equalsIgnoreCase("Content-Length")) {
                return String.valueOf(body.length);
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            String v = getHeader(name);
            return (json() && name.equalsIgnoreCase("Content-Type")) || (body != null && name.equalsIgnoreCase("Content-Length")) ? Collections.enumeration(List.of(v)) : super.getHeaders(name);
        }

        @Override
        public String getContentType() {
            return body != null && body.length > 0 ? "application/json" : super.getContentType();
        }

        @Override
        public String getCharacterEncoding() {
            return body != null && body.length > 0 ? "UTF-8" : super.getCharacterEncoding();
        }

        @Override
        public int getContentLength() {
            return body != null ? body.length : super.getContentLength();
        }

        @Override
        public long getContentLengthLong() {
            return body != null ? body.length : super.getContentLengthLong();
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (body == null) {
                return super.getInputStream();
            }
            var in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                public boolean isFinished() { return in.available() == 0; }
                public boolean isReady() { return true; }
                public void setReadListener(ReadListener l) { }
                public int read() { return in.read(); }
                public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
            };
        }

        @Override
        public BufferedReader getReader() throws IOException {
            return body == null ? super.getReader() : new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
