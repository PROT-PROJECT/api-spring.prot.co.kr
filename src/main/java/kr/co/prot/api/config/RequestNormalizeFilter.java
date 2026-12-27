package kr.co.prot.api.config;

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
 *   multipart 는 건드리지 않는다. 8MB(PHP post_max_size)를 넘는 본문도 빈 입력이다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestNormalizeFilter extends OncePerRequestFilter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_BODY = 8 * 1024 * 1024;
    private static final byte[] EMPTY_OBJECT = "{}".getBytes(StandardCharsets.UTF_8);

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String type = req.getContentType() == null ? "" : req.getContentType().toLowerCase();
        if (type.startsWith("multipart/")) {
            chain.doFilter(req, res);
            return;
        }
        Map<String, String[]> query = parse(req.getQueryString());
        byte[] body = null;
        String method = req.getMethod();
        if (!method.equals("GET") && !method.equals("HEAD") && !method.equals("OPTIONS") && !method.equals("TRACE")) {
            byte[] raw = read(req);
            body = raw.length == 0 ? raw : normalize(raw, type);
        }
        chain.doFilter(new Normalized(req, query, body), res);
    }

    private static byte[] read(HttpServletRequest req) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (var in = req.getInputStream()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > MAX_BODY) {
                    return EMPTY_OBJECT;
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static byte[] normalize(byte[] raw, String type) {
        if (type.contains("/json") || type.contains("+json")) {
            try {
                return JSON.readTree(raw).isObject() ? raw : EMPTY_OBJECT;
            } catch (RuntimeException e) {
                return EMPTY_OBJECT;
            }
        }
        if (type.startsWith("application/x-www-form-urlencoded")) {
            Map<String, Object> o = new LinkedHashMap<>();
            parse(new String(raw, StandardCharsets.UTF_8)).forEach((k, v) -> o.put(k.endsWith("[]") ? k.substring(0, k.length() - 2) : k, k.endsWith("[]") ? List.of(v) : v[v.length - 1]));
            return JSON.writeValueAsBytes(o);
        }
        return EMPTY_OBJECT;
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

        Normalized(HttpServletRequest req, Map<String, String[]> query, byte[] body) {
            super(req);
            this.query = query;
            this.body = body;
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
