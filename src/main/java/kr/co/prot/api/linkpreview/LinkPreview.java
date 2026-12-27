package kr.co.prot.api.linkpreview;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SNIHostName;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP Services\LinkPreview 의 옮김. 서버가 대신 주소를 여는 기능이라 내부망을 읽는 데 쓰이지 않게 한다 (SSRF).
 * PHP 와 같은 보호: http, https 의 기본 포트만, 호스트의 모든 IP 가 공개 주소일 때만 연다. 연결은 확인한 IP 로 고정하고(소켓을 그 IP 로 직접 연다, TLS 는 호스트 이름으로 SNI 와 인증서 확인),
 * 리다이렉트(최대 3번)도 매번 같은 확인을 한다. HTML 은 2MB 를 넘거나 5초를 넘기면 받기를 멈추고 빈 미리보기로 둔다.
 * 같은 주소는 하루(읽은 값이 없으면 10분) 동안 다시 읽지 않는다 (PHP 는 파일 캐시, 여기는 메모리).
 */
@Component
public class LinkPreview {

    static final int TIMEOUT_SECONDS = 5;
    static final int CONNECT_TIMEOUT_SECONDS = 3;
    static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    /** PHP 는 curl 이 받은 만큼(압축된 크기)만 센다. 압축을 푼 크기가 이보다 크면 메모리를 지키려고 멈춘다 (PHP 에는 없는 추가 보호) */
    static final int MAX_DECODED_BYTES = 4 * 1024 * 1024;
    static final int MAX_HEADER_BYTES = 100 * 1024;
    static final int MAX_REDIRECTS = 3;
    /** 리다이렉트를 합친 요청 전체 제한, DNS 조회 제한 */
    static final long TOTAL_TIMEOUT_NANOS = 8_000_000_000L;
    static final long DNS_TIMEOUT_MS = 3000;
    static final long CACHE_MS = 86_400_000L;
    static final long EMPTY_CACHE_MS = 600_000L;
    static final int MAX_TEXT_WIDTH = 200;
    static final String USER_AGENT = "Mozilla/5.0 (compatible; PROT-LinkPreview/1.0)";
    static final String YOUTUBE_OEMBED_URL = "https://www.youtube.com/oembed";
    static final List<String> YOUTUBE_HOSTS = List.of("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be");
    static final Map<String, Integer> DEFAULT_PORTS = Map.of("http", 80, "https", 443);

    /** 호스트 이름의 IP 들 (HostResolver). 이미 IP 면 그 IP 하나, 찾지 못하면 빈 목록 */
    interface Resolver {
        List<byte[]> resolve(String host);
    }

    private record Entry(Map<String, Object> preview, long expiresAt) {
    }

    private final Resolver resolver;
    /** 시험용: 기본 포트를 다른 포트로 바꿔 연결한다 (운영에서는 항상 그대로) */
    private final Function<Integer, Integer> connectPort;
    private final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();
    private final JsonMapper json = JsonMapper.builder().build();

    /** 최대 16개, 대기열 없음. 가득 차면 일을 받지 않고 빈 미리보기로 둔다 (느린 DNS 요청이 스레드를 무한히 쌓지 못하게) */
    static final java.util.concurrent.ThreadPoolExecutor WORKERS = new java.util.concurrent.ThreadPoolExecutor(0, 16, 30, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "link-preview-worker");
                t.setDaemon(true);
                return t;
            });

    /** 별도 스레드에서 돌려 시간이 지나면 포기한다 (null). 안의 일은 모두 입력 길이에 비례하게 끝나도록 짜 두었고 이것은 마지막 안전장치다 */
    static <T> T within(long millis, java.util.concurrent.Callable<T> task) {
        java.util.concurrent.Future<T> f;
        try {
            f = WORKERS.submit(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return null;
        }
        try {
            return f.get(Math.max(1, millis), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            return null;
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            return null;
        }
    }

    public LinkPreview() {
        this(LinkPreview::systemResolve, p -> p);
    }

    LinkPreview(Resolver resolver, Function<Integer, Integer> connectPort) {
        this.resolver = resolver;
        this.connectPort = connectPort;
    }

    public Map<String, Object> getPreview(String url) {
        long now = System.currentTimeMillis();
        Entry cached = cache.get(url);
        if (cached != null && cached.expiresAt > now) {
            return cached.preview;
        }
        Map<String, Object> preview = readPreview(url);
        boolean empty = preview.get("title") == null && preview.get("image_url") == null;
        if (cache.size() > 5000) {
            cache.values().removeIf(e -> e.expiresAt <= now);
            if (cache.size() > 5000) {
                cache.clear();
            }
        }
        cache.put(url, new Entry(preview, now + (empty ? EMPTY_CACHE_MS : CACHE_MS)));
        return preview;
    }

    private Map<String, Object> readPreview(String url) {
        String host = host(url);
        boolean isYoutube = YOUTUBE_HOSTS.contains(host);
        Map<String, String> values = isYoutube ? readYoutube(url) : readHtmlPage(url);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("domain", host.startsWith("www.") ? host.substring(4) : host);
        out.put("title", values.get("title"));
        out.put("site_name", values.get("site_name"));
        out.put("image_url", values.get("image_url"));
        out.put("is_youtube", isYoutube ? 1 : 0);
        return out;
    }

    // ---- YouTube ----

    private Map<String, String> readYoutube(String url) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).followRedirects(HttpClient.Redirect.NORMAL).build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(YOUTUBE_OEMBED_URL + "?url=" + URLEncoder.encode(url, StandardCharsets.UTF_8) + "&format=json"))
                    .timeout(Duration.ofSeconds(TIMEOUT_SECONDS)).header("Accept", "application/json").GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Map.of();
            }
            JsonNode node = json.readTree(response.body());
            Map<String, String> out = new LinkedHashMap<>();
            out.put("title", toText(text(node, "title")));
            out.put("site_name", toText(text(node, "author_name")));
            out.put("image_url", toHttpUrl(text(node, "thumbnail_url")));
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }

    // ---- HTML 페이지 ----

    private Map<String, String> readHtmlPage(String url) {
        long deadline = System.nanoTime() + TOTAL_TIMEOUT_NANOS;
        Page page = fetchHtml(url, deadline);
        if (page == null) {
            return Map.of();
        }
        Map<String, String> parsed = within((deadline - System.nanoTime()) / 1_000_000L, () -> parseHtml(page.html, page.url));
        return parsed == null ? Map.of() : parsed;
    }

    private record Page(String html, String url) {
    }

    /** 리다이렉트를 따라가며 HTML 을 읽는다. 공개 주소가 아니거나 HTML 이 아니거나 응답이 없으면 null */
    Page fetchHtml(String url) {
        return fetchHtml(url, System.nanoTime() + TOTAL_TIMEOUT_NANOS);
    }

    /** deadline: 리다이렉트를 합친 전체 마감 (System.nanoTime) */
    Page fetchHtml(String url, long deadline) {
        String current = url;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            if (deadline - System.nanoTime() <= 0) {
                return null;
            }
            byte[] ip = getPublicIp(current);
            if (ip == null) {
                return null;
            }
            Url u = Url.parse(current);
            Response r;
            try {
                r = get(u, ip, deadline);
            } catch (IOException | RuntimeException e) {
                return null;
            }
            if (r == null) {
                return null;
            }
            if (r.status >= 300 && r.status < 400) {
                String location = r.header("location");
                if (location.isEmpty()) {
                    return null;
                }
                current = toAbsoluteUrl(location, current);
                if (current == null) {
                    return null;
                }
                continue;
            }
            String contentType = r.header("content-type").toLowerCase(Locale.ROOT);
            if (r.status < 200 || r.status >= 300 || !contentType.contains("html")) {
                return null;
            }
            String html = within((deadline - System.nanoTime()) / 1_000_000L, () -> toUtf8(r.body, contentType));
            return html == null ? null : new Page(html, current);
        }
        return null;
    }

    /**
     * 주소를 열어도 되는 IP. http, https 의 기본 포트이고 호스트의 IP 가 모두 공개 주소일 때 첫 IP, 아니면 null.
     * IP 하나라도 공개 주소가 아니면 열지 않는다 (DNS 가 여러 IP 를 줄 때 내부 IP 가 섞인 경우)
     */
    byte[] getPublicIp(String url) {
        Url u = Url.parse(url);
        if (u == null) {
            return null;
        }
        Integer defaultPort = DEFAULT_PORTS.get(u.scheme.toLowerCase(Locale.ROOT));
        if (defaultPort == null || (u.port != null && !u.port.equals(defaultPort))) {
            return null;
        }
        String host = host(url);
        if (host.isEmpty()) {
            return null;
        }
        List<byte[]> ips = resolver.resolve(host);
        if (ips.isEmpty()) {
            return null;
        }
        for (byte[] ip : ips) {
            if (!isPublicIp(ip)) {
                return null;
            }
        }
        return ips.get(0);
    }

    // ---- 공개 IP 판정 (PHP FILTER_FLAG_GLOBAL_RANGE 와 같은 결과, 시험으로 PHP 와 맞춰 봤다) ----

    static boolean isPublicIp(byte[] ip) {
        if (ip.length == 4) {
            int a = ip[0] & 0xff, b = ip[1] & 0xff, c = ip[2] & 0xff;
            return !(a == 0 || a == 10 || (a == 100 && b >= 64 && b <= 127) || a == 127 || (a == 169 && b == 254) || (a == 172 && b >= 16 && b <= 31)
                    || (a == 192 && b == 0 && c == 0) || (a == 192 && b == 0 && c == 2) || (a == 192 && b == 168) || (a == 198 && (b == 18 || b == 19))
                    || (a == 198 && b == 51 && c == 100) || (a == 203 && b == 0 && c == 113) || a >= 240);
        }
        if (ip.length != 16) {
            return false;
        }
        int h0 = ((ip[0] & 0xff) << 8) | (ip[1] & 0xff);
        int h1 = ((ip[2] & 0xff) << 8) | (ip[3] & 0xff);
        boolean first10Zero = true;
        for (int i = 0; i < 10; i++) {
            first10Zero &= ip[i] == 0;
        }
        // IPv4 를 품은 IPv6(::ffff:127.0.0.1, ::127.0.0.1)와 NAT64(64:ff9b::/32)는 그 IPv4 로 연결되기도 해서 공개 주소로 보지 않는다
        if (first10Zero || (h0 == 0x0064 && h1 == 0xff9b)) {
            return false;
        }
        boolean zero3 = ip[4] == 0 && ip[5] == 0 && ip[6] == 0 && ip[7] == 0;
        return !((h0 == 0x0100 && h1 == 0 && zero3)
                || (h0 == 0x2001 && (h1 <= 0x01ff || h1 == 0x0db8))
                || h0 == 0x2002
                || (h0 & 0xfe00) == 0xfc00
                || (h0 & 0xffc0) == 0xfe80);
    }

    /** IP 글자(점 4 토막, 콜론 IPv6)를 바이트로. 아니면 null (PHP FILTER_VALIDATE_IP 처럼 엄격하게) */
    static byte[] literal(String host) {
        if (host.indexOf(':') < 0) {
            String[] parts = host.split("\\.", -1);
            if (parts.length != 4) {
                return null;
            }
            byte[] out = new byte[4];
            for (int i = 0; i < 4; i++) {
                String p = parts[i];
                if (!p.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(p) > 255) {
                    return null;
                }
                out[i] = (byte) Integer.parseInt(p);
            }
            return out;
        }
        if (!host.matches("[0-9a-fA-F:.]+")) {
            return null;
        }
        int dbl = host.indexOf("::");
        if (dbl >= 0 && host.indexOf("::", dbl + 1) >= 0) {
            return null;
        }
        String head = dbl >= 0 ? host.substring(0, dbl) : host;
        String tail = dbl >= 0 ? host.substring(dbl + 2) : "";
        List<Integer> left = groups(head), right = groups(tail);
        if (left == null || right == null) {
            return null;
        }
        int total = left.size() + right.size();
        if (dbl >= 0 ? total > 7 : total != 8) {
            return null;
        }
        List<Integer> all = new ArrayList<>(left);
        for (int i = 0; i < 8 - total; i++) {
            all.add(0);
        }
        all.addAll(right);
        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) {
            out[i * 2] = (byte) (all.get(i) >> 8);
            out[i * 2 + 1] = (byte) (all.get(i) & 0xff);
        }
        return out;
    }

    /** "a:b:1.2.3.4" 처럼 마지막에 IPv4 가 올 수 있다 */
    private static List<Integer> groups(String s) {
        List<Integer> out = new ArrayList<>();
        if (s.isEmpty()) {
            return out;
        }
        String[] parts = s.split(":", -1);
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.indexOf('.') >= 0) {
                byte[] v4 = i == parts.length - 1 ? literal(p) : null;
                if (v4 == null || v4.length != 4) {
                    return null;
                }
                out.add(((v4[0] & 0xff) << 8) | (v4[1] & 0xff));
                out.add(((v4[2] & 0xff) << 8) | (v4[3] & 0xff));
            } else {
                if (!p.matches("[0-9a-fA-F]{1,4}")) {
                    return null;
                }
                out.add(Integer.parseInt(p, 16));
            }
        }
        return out;
    }

    private static List<byte[]> systemResolve(String host) {
        byte[] lit = literal(host);
        if (lit != null) {
            return List.of(lit);
        }
        // 0x7f.1, 2130706433 같은 옛 표기는 PHP 의 DNS 조회(dns_get_record)가 찾지 못한다. 시스템 해석기가 IP 로 읽지 않게 막는다
        if (host.matches("(?i)(0x[0-9a-f]+|[0-9]+)(\\.(0x[0-9a-f]+|[0-9]+))*") || host.indexOf(':') >= 0 || host.indexOf('%') >= 0) {
            return List.of();
        }
        List<byte[]> found = within(DNS_TIMEOUT_MS, () -> {
            List<byte[]> out = new ArrayList<>();
            for (InetAddress a : InetAddress.getAllByName(host)) {
                out.add(a.getAddress());
            }
            return out;
        });
        return found == null ? List.of() : found;
    }

    // ---- HTTP 요청 (확인한 IP 로 소켓을 직접 연다) ----

    private record Response(int status, Map<String, String> headers, byte[] body) {
        String header(String name) {
            return headers.getOrDefault(name, "");
        }
    }

    private Response get(Url u, byte[] ip, long overall) throws IOException {
        long deadline = Math.min(System.nanoTime() + TIMEOUT_SECONDS * 1_000_000_000L, overall);
        String scheme = u.scheme.toLowerCase(Locale.ROOT);
        int port = connectPort.apply(DEFAULT_PORTS.get(scheme));
        String host = host(u.raw);
        String target = requestTarget(u);
        if (target == null) {
            return null;
        }
        String hostHeader = u.host.startsWith("[") ? u.host : host;
        InetAddress address = InetAddress.getByAddress(host.startsWith("[") ? "ipv6" : host, ip);
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(address, port), (int) Math.max(1, Math.min(CONNECT_TIMEOUT_SECONDS * 1000L, (deadline - System.nanoTime()) / 1_000_000L)));
            Socket socket = plain;
            if ("https".equals(scheme)) {
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, host.replaceAll("^\\[|\\]$", ""), port, true);
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                if (literal(host.replaceAll("^\\[|\\]$", "")) == null) {
                    params.setServerNames(List.of(new SNIHostName(host)));
                }
                tls.setSSLParameters(params);
                setTimeout(tls, deadline);
                tls.startHandshake();
                socket = tls;
            }
            String request = "GET " + target + " HTTP/1.1\r\nHost: " + hostHeader + "\r\nUser-Agent: " + USER_AGENT
                    + "\r\nAccept: text/html,application/xhtml+xml\r\nAccept-Encoding: gzip, deflate\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return readResponse(socket, deadline);
        } finally {
            plain.close();
        }
    }

    private static void setTimeout(Socket socket, long deadline) throws IOException {
        long remaining = (deadline - System.nanoTime()) / 1_000_000L;
        if (remaining <= 0) {
            throw new IOException("시간 초과");
        }
        socket.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
    }

    /** 요청 줄의 경로와 쿼리 (점 토막을 정리하고, 글자 아닌 바이트는 %XX 로). 공백이나 제어문자가 있으면 null */
    static String requestTarget(Url u) {
        String path = u.path == null || u.path.isEmpty() ? "/" : u.path;
        String target = removeDotSegments(path) + (u.query != null ? "?" + u.query : "");
        StringBuilder out = new StringBuilder();
        for (byte b : target.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c <= 0x20 || c == 0x7f) {
                return null;
            }
            if (c >= 0x80) {
                out.append('%').append(String.format("%02X", c));
            } else {
                out.append((char) c);
            }
        }
        return out.toString();
    }

    static String removeDotSegments(String path) {
        List<String> out = new ArrayList<>();
        String[] segs = path.split("/", -1);
        for (int i = 1; i < segs.length; i++) {
            String s = segs[i];
            boolean last = i == segs.length - 1;
            if (s.equals(".")) {
                if (last) {
                    out.add("");
                }
            } else if (s.equals("..")) {
                if (!out.isEmpty()) {
                    out.remove(out.size() - 1);
                }
                if (last) {
                    out.add("");
                }
            } else {
                out.add(s);
            }
        }
        return "/" + String.join("/", out);
    }

    private Response readResponse(Socket socket, long deadline) throws IOException {
        InputStream in = new java.io.BufferedInputStream(socket.getInputStream(), 8192);
        while (true) {
            String status = readLine(in, socket, deadline, new int[]{0});
            if (status == null) {
                return null;
            }
            Matcher m = Pattern.compile("^HTTP/1\\.[01] (\\d{3})").matcher(status);
            if (!m.find()) {
                return null;
            }
            int code = Integer.parseInt(m.group(1));
            Map<String, String> headers = new LinkedHashMap<>();
            int[] used = {0};
            String line;
            while ((line = readLine(in, socket, deadline, used)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.putIfAbsent(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
                }
            }
            if (code >= 100 && code < 200) {
                continue;
            }
            if (code == 204 || code == 304) {
                return new Response(code, headers, new byte[0]);
            }
            byte[] raw = readBody(in, socket, headers, deadline);
            if (raw == null) {
                return null;
            }
            return new Response(code, headers, decode(raw, headers.getOrDefault("content-encoding", "")));
        }
    }

    private static String readLine(InputStream in, Socket socket, long deadline, int[] used) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            setTimeout(socket, deadline);
            int c = in.read();
            if (c < 0) {
                return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
            }
            if (++used[0] > MAX_HEADER_BYTES) {
                throw new IOException("헤더가 너무 큼");
            }
            if (c == '\n') {
                String s = line.toString(StandardCharsets.ISO_8859_1);
                return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
            }
            line.write(c);
        }
    }

    /** 받은 바이트(압축된 채로)가 MAX_BODY_BYTES 를 넘으면 받기를 멈춘다 (null) */
    private static byte[] readBody(InputStream in, Socket socket, Map<String, String> headers, long deadline) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String te = headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT);
        byte[] buf = new byte[16384];
        if (te.contains("chunked")) {
            while (true) {
                String sizeLine = readLine(in, socket, deadline, new int[]{0});
                if (sizeLine == null) {
                    return null;
                }
                int semi = sizeLine.indexOf(';');
                long size;
                try {
                    size = Long.parseLong((semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim(), 16);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (size == 0) {
                    return out.toByteArray();
                }
                if (out.size() + size > MAX_BODY_BYTES) {
                    return null;
                }
                long left = size;
                while (left > 0) {
                    setTimeout(socket, deadline);
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        return null;
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
                readLine(in, socket, deadline, new int[]{0});
            }
        }
        String cl = headers.get("content-length");
        long length = -1;
        if (cl != null) {
            try {
                length = Long.parseLong(cl.trim());
            } catch (NumberFormatException e) {
                return null;
            }
            if (length > MAX_BODY_BYTES) {
                return null;
            }
        }
        while (length < 0 || out.size() < length) {
            setTimeout(socket, deadline);
            int n = in.read(buf, 0, length < 0 ? buf.length : (int) Math.min(buf.length, length - out.size()));
            if (n < 0) {
                return length < 0 ? out.toByteArray() : null;
            }
            out.write(buf, 0, n);
            if (out.size() > MAX_BODY_BYTES) {
                return null;
            }
        }
        return out.toByteArray();
    }

    private static byte[] decode(byte[] raw, String encoding) throws IOException {
        String e = encoding.toLowerCase(Locale.ROOT).trim();
        if (!e.equals("gzip") && !e.equals("x-gzip") && !e.equals("deflate")) {
            return raw;
        }
        try (InputStream in = e.equals("deflate") ? new InflaterInputStream(new java.io.ByteArrayInputStream(raw)) : new GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_DECODED_BYTES) {
                    throw new IOException("압축을 푼 크기가 너무 큼");
                }
            }
            return out.toByteArray();
        }
    }

    // ---- PHP parse_url 과 같은 쪽 ----

    /** parse_url 로 읽는 주소 조각. raw 는 원래 주소. 읽을 수 없으면 parse 가 null (PHP 는 false) */
    static final class Url {
        final String raw, scheme, host, path, query;
        final Integer port;

        private Url(String raw, String scheme, String host, Integer port, String path, String query) {
            this.raw = raw;
            this.scheme = scheme;
            this.host = host;
            this.port = port;
            this.path = path;
            this.query = query;
        }

        private static final Pattern SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.\\-]*):");

        static Url parse(String url) {
            Matcher sm = SCHEME.matcher(url);
            if (!sm.find()) {
                return null;
            }
            String scheme = sm.group(1);
            String rest = url.substring(sm.end());
            if (!rest.startsWith("//")) {
                return null;
            }
            rest = rest.substring(2);
            int end = rest.length();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    end = i;
                    break;
                }
            }
            String authority = rest.substring(0, end);
            String after = rest.substring(end);
            int at = authority.lastIndexOf('@');
            String hostPort = at >= 0 ? authority.substring(at + 1) : authority;
            String host = hostPort;
            Integer port = null;
            if (hostPort.startsWith("[")) {
                int close = hostPort.indexOf(']');
                if (close < 0) {
                    return null;
                }
                host = hostPort.substring(0, close + 1);
                String tail = hostPort.substring(close + 1);
                if (!tail.isEmpty()) {
                    if (!tail.startsWith(":")) {
                        return null;
                    }
                    port = port(tail.substring(1));
                    if (port == null && !tail.substring(1).isEmpty()) {
                        return null;
                    }
                }
            } else {
                int colon = hostPort.lastIndexOf(':');
                if (colon >= 0) {
                    host = hostPort.substring(0, colon);
                    String p = hostPort.substring(colon + 1);
                    port = port(p);
                    if (port == null && !p.isEmpty()) {
                        return null;
                    }
                }
            }
            if (host.isEmpty()) {
                return null;
            }
            String path = null, query = null;
            int hash = after.indexOf('#');
            if (hash >= 0) {
                after = after.substring(0, hash);
            }
            int q = after.indexOf('?');
            if (q >= 0) {
                query = after.substring(q + 1);
                after = after.substring(0, q);
            }
            if (!after.isEmpty()) {
                path = after;
            }
            return new Url(url, scheme, host, port, path, query);
        }

        private static Integer port(String s) {
            if (!s.matches("[0-9]{1,5}")) {
                return null;
            }
            int p = Integer.parseInt(s);
            return p > 65535 ? null : p;
        }
    }

    /** 소문자 호스트. IPv6 주소의 대괄호는 뗀다 (PHP getHost) */
    static String host(String url) {
        Url u = Url.parse(url);
        return u == null ? "" : u.host.toLowerCase(Locale.ROOT).replaceAll("^[\\[\\]]+|[\\[\\]]+$", "");
    }

    /** 상대 주소(/image.jpg, //cdn.example.com/a.jpg)를 그 페이지 기준 절대 주소로. http, https 가 아니면 null (PHP toAbsoluteUrl) */
    static String toAbsoluteUrl(String value, String pageUrl) {
        if (value == null) {
            return null;
        }
        Url page = Url.parse(pageUrl);
        if (value.startsWith("//")) {
            return toHttpUrl((page == null ? "" : page.scheme) + ":" + value);
        }
        if (Url.SCHEME.matcher(value).find()) {
            return toHttpUrl(value);
        }
        if (page == null) {
            return null;
        }
        String origin = page.scheme + "://" + page.host;
        if (value.startsWith("/")) {
            return origin + value;
        }
        String path = page.path == null ? "" : page.path;
        String directory = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : "";
        return origin + directory + "/" + value;
    }

    static String toHttpUrl(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = Url.SCHEME.matcher(value);
        if (!m.find()) {
            return null;
        }
        String scheme = m.group(1).toLowerCase(Locale.ROOT);
        return scheme.equals("http") || scheme.equals("https") ? value : null;
    }

    // ---- HTML 읽기 ----

    private static Map<String, String> parseHtml(String html, String pageUrl) {
        HtmlScan scan = HtmlScan.of(html);
        Map<String, String> out = new LinkedHashMap<>();
        String ogTitle = scan.meta("property", "og:title");
        String title = toText(ogTitle);
        if (title == null) {
            title = toText(scan.meta("name", "twitter:title"));
        }
        if (title == null) {
            title = toText(scan.title);
        }
        out.put("title", title);
        out.put("site_name", toText(scan.meta("property", "og:site_name")));
        String image = toText(scan.meta("property", "og:image"));
        if (image == null) {
            image = toText(scan.meta("name", "twitter:image"));
        }
        out.put("image_url", toAbsoluteUrl(image, pageUrl));
        return out;
    }

    private static final Pattern HEADER_CHARSET = Pattern.compile("charset=[\"']?([\\w-]+)", Pattern.CASE_INSENSITIVE);

    /** 응답 헤더나 HTML 의 charset 이 UTF-8 이 아니면 UTF-8 로 바꾼다 (EUC-KR, CP949 사이트). 모르는 charset 이면 그대로 둔다 (PHP toUtf8) */
    static String toUtf8(byte[] body, String contentType) {
        String latin = new String(body, StandardCharsets.ISO_8859_1);
        Matcher header = HEADER_CHARSET.matcher(contentType);
        String charset = header.find() ? header.group(1) : null;
        if (charset == null) {
            int[] meta = metaCharsets(latin, 1).stream().findFirst().orElse(null);
            charset = meta == null ? "UTF-8" : latin.substring(meta[0], meta[1]);
        }
        charset = charset.toUpperCase(Locale.ROOT);
        if (charset.equals("UTF-8")) {
            return new String(body, StandardCharsets.UTF_8);
        }
        Charset cs;
        try {
            cs = Charset.forName(switch (charset) {
                case "CP949", "UHC", "MS949" -> "x-windows-949";
                default -> charset;
            });
        } catch (Exception e) {
            return new String(body, StandardCharsets.UTF_8);
        }
        String decoded = new String(body, cs);
        StringBuilder out = new StringBuilder();
        int from = 0;
        for (int[] m : metaCharsets(decoded, Integer.MAX_VALUE)) {
            out.append(decoded, from, m[0]).append("UTF-8");
            from = m[1];
        }
        return out.append(decoded, from, decoded.length()).toString();
    }

    private static boolean wordChar(char c) {
        return c == '_' || c == '-' || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean foldAt(String s, int i, String lowerWord) {
        if (i < 0 || i + lowerWord.length() > s.length()) {
            return false;
        }
        for (int k = 0; k < lowerWord.length(); k++) {
            char c = s.charAt(i + k);
            if (c >= 'A' && c <= 'Z') {
                c += 32;
            }
            if (c != lowerWord.charAt(k)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 정규식 `(<meta[^>]+charset=["']?)([\w-]+)` (대소문자 무시)이 찾는 charset 값 위치 [시작, 끝) 들 (최대 limit 개).
     * 정규식은 `<meta` 가 길게 이어지고 '>' 가 없으면 제곱으로 느려져(2MB 에 수십 분) 한 번에 훑는 방식으로 같은 결과를 낸다.
     * 정규식의 `[^>]+` 는 욕심쟁이라 같은 태그 안에서 값이 있는 마지막 `charset=` 을 쓴다
     */
    static List<int[]> metaCharsets(String s, int limit) {
        int n = s.length();
        // 값이 있는 charset= 의 위치(오름차순)와 그 값의 시작
        List<int[]> cands = new ArrayList<>();
        for (int p = s.indexOf('=', 7); p >= 0; p = s.indexOf('=', p + 1)) {
            int start = p - 7;
            if (!foldAt(s, start, "charset=")) {
                continue;
            }
            int v = p + 1;
            if (v < n && (s.charAt(v) == '"' || s.charAt(v) == '\'')) {
                v++;
            }
            if (v < n && wordChar(s.charAt(v))) {
                cands.add(new int[]{start, v});
            }
        }
        List<int[]> out = new ArrayList<>();
        int pos = 0;
        int gt = -2;   // 마지막으로 찾은 '>' (캐시), -1 이면 더 이상 없음
        for (int i = s.indexOf('<'); i >= 0 && out.size() < limit; i = s.indexOf('<', i + 1)) {
            if (i < pos || !foldAt(s, i, "<meta")) {
                continue;
            }
            if (gt != -1 && gt < i + 5) {
                gt = s.indexOf('>', i + 5);
            }
            int e = gt < 0 ? n : gt;
            // e 보다 앞이고 i+6 이상인 값 있는 charset= 중 가장 뒤의 것
            int lo = 0, hi = cands.size() - 1, best = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (cands.get(mid)[0] < e) {
                    best = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            if (best < 0 || cands.get(best)[0] < i + 6) {
                continue;
            }
            int v = cands.get(best)[1];
            int end = v;
            while (end < n && wordChar(s.charAt(end))) {
                end++;
            }
            out.add(new int[]{v, end});
            pos = end;
        }
        return out;
    }

    /** 앞뒤 공백을 지우고 길면 자른 글자. 비었으면 null (PHP toText, Str::limit 은 글자 폭 기준) */
    static String toText(String value) {
        if (value == null) {
            return null;
        }
        String text = trim(value.replaceAll("(?U)\\s+", " "));
        if (text.isEmpty()) {
            return null;
        }
        if (width(text) <= MAX_TEXT_WIDTH) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int w = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int cw = width(cp);
            if (w + cw > MAX_TEXT_WIDTH) {
                break;
            }
            w += cw;
            sb.appendCodePoint(cp);
            i += Character.charCount(cp);
        }
        return trimEnd(sb.toString()) + "...";
    }

    // PHP trim 의 기본 글자 (정규식 [..]+$ 는 같은 글자가 길게 이어지면 제곱으로 느려져 손으로 자른다)
    private static boolean trimmable(char c) {
        return c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\u000B' || c == '\0';
    }

    static String trimEnd(String s) {
        int e = s.length();
        while (e > 0 && trimmable(s.charAt(e - 1))) {
            e--;
        }
        return s.substring(0, e);
    }

    static String trim(String s) {
        int b = 0;
        while (b < s.length() && trimmable(s.charAt(b))) {
            b++;
        }
        return trimEnd(s.substring(b));
    }

    static int width(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            w += width(cp);
            i += Character.charCount(cp);
        }
        return w;
    }

    static int width(int cp) {
        return EastAsianWidth.isWide(cp) ? 2 : 1;
    }
}
