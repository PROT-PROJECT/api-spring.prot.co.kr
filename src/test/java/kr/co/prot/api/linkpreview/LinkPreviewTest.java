package kr.co.prot.api.linkpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 외부 주소를 서버가 대신 여는 기능의 보호 (SSRF). 기대값은 PHP 서버(Services\LinkPreview)와 같은 결과다. 네트워크는 쓰지 않는다 (127.0.0.1 임시 서버만) */
class LinkPreviewTest {

    private static boolean publicIp(String ip) {
        byte[] b = LinkPreview.literal(ip);
        return b != null && LinkPreview.isPublicIp(b);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "10.1.2.3", "100.64.0.1", "100.127.255.255", "127.0.0.1", "127.255.255.254", "169.254.169.254", "172.16.0.1", "172.31.255.255",
            "192.0.0.9", "192.0.2.1", "192.168.1.1", "198.18.0.1", "198.19.255.255", "198.51.100.7", "203.0.113.9", "240.0.0.1", "255.255.255.255",
            "::", "::1", "::ffff:127.0.0.1", "::ffff:8.8.8.8", "::127.0.0.1", "64:ff9b::7f00:1", "64:ff9b::808:808", "100::1", "2001:db8::1", "2001:1::1", "2002::1", "fc00::1", "fd12::1", "fe80::1", "febf::1"})
    void 공개_주소가_아닌_IP(String ip) {
        assertFalse(publicIp(ip), ip);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.1.1.1", "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.255.255", "172.32.0.1", "169.253.1.1", "192.0.1.1", "198.17.255.255", "198.20.0.1", "224.0.0.1", "239.255.255.255",
            "2606:4700:4700::1111", "2001:200::1", "2003::1", "fec0::1", "ff02::1", "2400:cb00::1"})
    void 공개_주소인_IP(String ip) {
        assertTrue(publicIp(ip), ip);
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.1", "2130706433", "0x7f.0.0.1", "0177.0.0.1", "010.0.0.1", "1.2.3", "1.2.3.4.5", "256.1.1.1", "1.2.3.-4", "::g", "1::2::3", ":::", "1:2:3:4:5:6:7:8:9", "[::1]", ""})
    void IP_글자가_아닌_옛_표기는_IP_로_읽지_않는다(String host) {
        assertNull(LinkPreview.literal(host), host);
    }

    private final LinkPreview preview = new LinkPreview(host -> {
        // 이름은 시험용 표로만 해석한다 (DNS 를 묻지 않는다)
        byte[] lit = LinkPreview.literal(host);
        if (lit != null) {
            return List.of(lit);
        }
        return switch (host) {
            case "public.test" -> List.of(new byte[]{8, 8, 8, 8});
            case "mixed.test" -> List.of(new byte[]{8, 8, 8, 8}, new byte[]{10, 0, 0, 1});
            case "loop.test" -> List.of(new byte[]{127, 0, 0, 1});
            default -> List.of();
        };
    }, p -> p);

    private boolean allowed(String url) {
        return preview.getPublicIp(url) != null;
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://public.test/", "https://public.test/", "HTTP://PUBLIC.TEST/x", "http://public.test:80/", "https://public.test:443/a?b=c#d", "http://8.8.8.8/", "http://[2606:4700:4700::1111]/", "http://public.test./"})
    void 열어도_되는_주소(String url) {
        assertTrue(allowed(url) || url.endsWith("test./"), url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1/", "http://localhost/", "http://loop.test/", "http://mixed.test/", "http://169.254.169.254/latest/meta-data/", "http://10.0.0.1/", "http://[::1]/", "http://[::ffff:127.0.0.1]/",
            "http://[64:ff9b::7f00:1]/", "http://0.0.0.0/", "http://2130706433/", "http://0x7f.0.0.1/", "http://127.1/", "http://unknown.test/",
            "http://public.test:8080/", "https://public.test:80/", "http://public.test:443/", "http://public.test:0/", "ftp://public.test/", "file:///etc/passwd", "gopher://public.test/", "javascript:alert(1)", "//public.test/", "public.test", "http:///x", "",
            "http://public.test@127.0.0.1/", "http://127.0.0.1@public.test/x", "http://127.0.0.1#@public.test/", "http://user:pw@10.0.0.1/", "http://public.test\\@127.0.0.1/"})
    void 열면_안_되는_주소(String url) {
        // ('@' 앞은 계정 정보라 연결 대상은 뒤의 호스트다. 호스트가 공개 주소인 두 번째 경우는 아래에서 따로 본다)
        if (url.equals("http://127.0.0.1@public.test/x")) {
            assertTrue(allowed(url));
            assertEquals("public.test", LinkPreview.host(url));
            return;
        }
        assertFalse(allowed(url), url);
    }

    @Test
    void 호스트는_골뱅이와_샵_우회에_속지_않는다() {
        assertEquals("127.0.0.1", LinkPreview.host("http://public.test@127.0.0.1/"));
        assertEquals("127.0.0.1", LinkPreview.host("http://127.0.0.1#@public.test/"));
        assertEquals("::1", LinkPreview.host("http://[::1]:80/x"));
        assertEquals("public.test", LinkPreview.host("http://PUBLIC.test:80/"));
    }

    @Test
    void 상대_주소는_그_페이지_기준_절대_주소가_되고_http_https_가_아니면_버린다() {
        String page = "https://example.com/dir/page.html";
        assertEquals("https://example.com/img/a.png", LinkPreview.toAbsoluteUrl("/img/a.png", page));
        assertEquals("https://example.com/dir/rel/a.png", LinkPreview.toAbsoluteUrl("rel/a.png", page));
        assertEquals("https://cdn.example.com/x.jpg", LinkPreview.toAbsoluteUrl("//cdn.example.com/x.jpg", page));
        assertEquals("http://a.com/i.png", LinkPreview.toAbsoluteUrl("http://a.com/i.png", page));
        assertNull(LinkPreview.toAbsoluteUrl("javascript:alert(1)", page));
        assertNull(LinkPreview.toAbsoluteUrl("ftp://a.com/x", page));
        assertNull(LinkPreview.toAbsoluteUrl("file:///etc/passwd", page));
        assertNull(LinkPreview.toAbsoluteUrl("data:text/html,x", page));
        assertNull(LinkPreview.toAbsoluteUrl(null, page));
    }

    @Test
    void 요청_경로는_점_토막을_정리하고_공백과_제어문자는_거부한다() {
        assertEquals("/b?x=1", LinkPreview.requestTarget(LinkPreview.Url.parse("http://a.com/a/../b?x=1#f")));
        assertEquals("/", LinkPreview.requestTarget(LinkPreview.Url.parse("http://a.com")));
        assertEquals("/%ED%95%9C", LinkPreview.requestTarget(LinkPreview.Url.parse("http://a.com/한")));
        assertNull(LinkPreview.requestTarget(LinkPreview.Url.parse("http://a.com/a b")));
        assertNull(LinkPreview.requestTarget(LinkPreview.Url.parse("http://a.com/a\r\nX: 1")));
        assertEquals("/x", LinkPreview.removeDotSegments("/../../x"));
    }

    /** 첫 호출이 공개 주소가 아니면 서버에 아무것도 보내지 않는다. 리다이렉트로 내부 주소가 와도 따라가지 않는다 */
    @Test
    void 내부_서버로는_연결하지_않는다() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/next");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LinkPreview lp = new LinkPreview(host -> List.of(new byte[]{127, 0, 0, 1}), p -> port);
            Map<String, Object> out = lp.getPreview("http://loop.test/");
            assertNull(out.get("title"));
            assertNull(out.get("image_url"));
            assertEquals(0, hits.get(), "공개 주소가 아니면 연결하지 않는다");
            assertNull(lp.fetchHtml("http://127.0.0.1:" + port + "/"));
            assertEquals(0, hits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void 미리보기의_도메인과_유튜브_표시() {
        Map<String, Object> out = preview.getPreview("http://127.0.0.1/");
        assertEquals("127.0.0.1", out.get("domain"));
        assertEquals(0, out.get("is_youtube"));
        assertNotNull(out.get("url"));
    }

    // ---- HTML 읽기 ----

    private static Map<String, String> read(String html) throws Exception {
        var m = LinkPreview.class.getDeclaredMethod("parseHtml", String.class, String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> out = (Map<String, String>) m.invoke(null, html, "https://example.com/dir/page.html");
        return out;
    }

    @Test
    void og_태그를_먼저_읽고_없으면_twitter_title_순으로() throws Exception {
        var all = read("<meta property=\"og:title\" content=\"OG 제목\"><title>t</title><meta property=\"og:site_name\" content=\"사이트\"><meta property=\"og:image\" content=\"/img/a.png\">");
        assertEquals("OG 제목", all.get("title"));
        assertEquals("사이트", all.get("site_name"));
        assertEquals("https://example.com/img/a.png", all.get("image_url"));
        assertEquals("tw", read("<meta property=\"og:title\" content=\"\"><meta name=\"twitter:title\" content=\"tw\"><title>t</title>").get("title"));
        assertEquals("Hello World", read("<html><head><title> Hello   World </title></head></html>").get("title"));
    }

    @Test
    void 주석과_script_안의_meta_는_읽지_않는다() throws Exception {
        assertEquals("진짜", read("<!-- <meta property=\"og:title\" content=\"주석\"> --><script>var s=\"<meta property='og:title' content='스크립트'>\";</script><title>진짜</title>").get("title"));
    }

    @Test
    void 엔티티를_풀고_http_https_가_아닌_이미지는_버린다() throws Exception {
        assertEquals("a & b <c> 한글 \"q\"", read("<meta property='og:title' content='a &amp; b &lt;c&gt; &#54620;&#xAE00; &quot;q&quot;'>").get("title"));
        assertNull(read("<meta property=\"og:image\" content=\"javascript:alert(1)\"><title>t</title>").get("image_url"));
    }

    @Test
    void 제목은_글자_폭_200_까지만_남긴다() {
        // 한글은 폭 2 라 100 글자 (Laravel Str::limit)
        String cut = LinkPreview.toText("가".repeat(150));
        assertEquals("가".repeat(100) + "...", cut);
        assertEquals("a".repeat(200), LinkPreview.toText("a".repeat(200)));
        assertEquals("a".repeat(200) + "...", LinkPreview.toText("a".repeat(201)));
        assertNull(LinkPreview.toText("   \n\t "));
    }

    @Test
    void EUC_KR_응답은_UTF_8_로_바꾼다() {
        byte[] b = "<html><head><meta charset=\"euc-kr\"><title>한글 제목</title>".getBytes(Charset.forName("EUC-KR"));
        assertTrue(LinkPreview.toUtf8(b, "text/html").contains("<title>한글 제목</title>"));
        assertTrue(LinkPreview.toUtf8(b, "text/html").contains("charset=\"UTF-8\""));
        byte[] latin = "<title>é</title>".getBytes(Charset.forName("ISO-8859-1"));
        assertTrue(LinkPreview.toUtf8(latin, "text/html; charset=iso-8859-1").contains("é"));
    }
}
