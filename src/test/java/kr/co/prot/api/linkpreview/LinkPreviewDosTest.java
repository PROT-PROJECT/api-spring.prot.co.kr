package kr.co.prot.api.linkpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 악의적인 HTML 로 서버를 붙잡지 못하게 한다 (정규식 제곱 시간). 모든 입력이 1초 안에 끝나야 한다. 네트워크 없음 */
class LinkPreviewDosTest {

    private static final Pattern OLD_META_CHARSET = Pattern.compile("(<meta[^>]+charset=[\"']?)([\\w-]+)", Pattern.CASE_INSENSITIVE);

    @SuppressWarnings("unchecked")
    private static Map<String, String> parse(String html) throws Exception {
        var m = LinkPreview.class.getDeclaredMethod("parseHtml", String.class, String.class);
        m.setAccessible(true);
        return (Map<String, String>) m.invoke(null, html, "https://example.com/");
    }

    private static void fast(String name, java.util.concurrent.Callable<?> task) {
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> task.call(), name);
    }

    @Test
    void meta_반복은_1초_안에() {
        String html = "<meta".repeat(400_000);
        fast("toUtf8", () -> LinkPreview.toUtf8(html.getBytes(StandardCharsets.ISO_8859_1), "text/html"));
        fast("toUtf8 euc-kr", () -> LinkPreview.toUtf8(("<meta charset=euc-kr>" + html).getBytes(StandardCharsets.ISO_8859_1), "text/html"));
        fast("parse", () -> parse(html));
        String withCharset = "<meta charset=".repeat(150_000);
        fast("charset 반복", () -> LinkPreview.toUtf8(withCharset.getBytes(StandardCharsets.ISO_8859_1), "text/html"));
    }

    @Test
    void title_안의_꺾쇠_반복은_1초_안에() {
        String html = "<title>" + "<".repeat(1_000_000) + "</title";
        fast("title <", () -> parse(html));
        fast("title < >", () -> parse("<title>" + "<a".repeat(500_000) + "</title>"));
        fast("title &", () -> parse("<title>" + "&".repeat(1_500_000) + "</title>"));
        fast("meta &", () -> parse("<meta property=\"og:title\" content=\"" + "&#".repeat(700_000) + "\">"));
    }

    @Test
    void 공백이_아닌_자르기_글자_반복은_1초_안에() {
        fast("NUL 반복", () -> parse("<meta property=\"og:title\" content=\"" + "\0".repeat(1_000_000) + "x\">"));
        fast("NUL 끝", () -> parse("<meta property=\"og:title\" content=\"x" + "\0".repeat(1_000_000) + "\">"));
        fast("공백 반복", () -> parse("<meta property=\"og:title\" content=\"" + " \u00a0".repeat(500_000) + "x\">"));
    }

    @Test
    void 태그_속성_반복은_1초_안에() {
        fast("속성", () -> parse("<a " + "b=\"".repeat(600_000)));
        fast("meta 많이", () -> parse("<meta a=b>".repeat(200_000)));
        fast("꺾쇠", () -> parse("<".repeat(2_000_000)));
        fast("주석", () -> parse("<!--".repeat(500_000)));
        fast("script", () -> parse("<script>".repeat(250_000)));
    }

    @Test
    void 새_charset_스캔은_옛_정규식과_같은_값을_낸다() {
        String[] pieces = {"<meta", "<META", " ", "charset=", "CHARSET=", "charset", "=", "\"", "'", "utf-8", "euc-kr", "x_y", ">", "<", "a", "-", "\n"};
        Random random = new Random(7);
        for (int round = 0; round < 20_000; round++) {
            StringBuilder sb = new StringBuilder();
            int len = random.nextInt(14);
            for (int k = 0; k < len; k++) {
                sb.append(pieces[random.nextInt(pieces.length)]);
            }
            String s = sb.toString();
            Matcher m = OLD_META_CHARSET.matcher(s);
            StringBuilder expected = new StringBuilder();
            while (m.find()) {
                expected.append(m.start(2)).append('-').append(m.end(2)).append(',');
            }
            StringBuilder actual = new StringBuilder();
            for (int[] r : LinkPreview.metaCharsets(s, Integer.MAX_VALUE)) {
                actual.append(r[0]).append('-').append(r[1]).append(',');
            }
            assertEquals(expected.toString(), actual.toString(), s);
        }
    }

    @Test
    void 태그_지우기는_옛_정규식과_같다() {
        String[] pieces = {"<", ">", "a", "<b>", "</i>", " ", "<<", ">>"};
        Random random = new Random(11);
        for (int round = 0; round < 10_000; round++) {
            StringBuilder sb = new StringBuilder();
            for (int k = random.nextInt(12); k > 0; k--) {
                sb.append(pieces[random.nextInt(pieces.length)]);
            }
            assertEquals(sb.toString().replaceAll("<[^>]*>", ""), HtmlScan.stripTags(sb.toString()), sb.toString());
        }
    }

    @Test
    void 시간이_지나면_포기한다() {
        long start = System.nanoTime();
        assertEquals(null, LinkPreview.within(200, () -> {
            Thread.sleep(5000);
            return "late";
        }));
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2000);
        assertEquals("ok", LinkPreview.within(2000, () -> "ok"));
    }

    @Test
    void 일꾼_스레드는_16개까지만_가득_차면_바로_포기한다() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(16);
        for (int i = 0; i < 16; i++) {
            callers.submit(() -> LinkPreview.within(10_000, () -> {
                release.await();
                return "x";
            }));
        }
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (LinkPreview.WORKERS.getActiveCount() < 16 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        try {
            assertEquals(16, LinkPreview.WORKERS.getActiveCount());
            long start = System.nanoTime();
            assertEquals(null, LinkPreview.within(5000, () -> "17번째"));
            assertTrue((System.nanoTime() - start) / 1_000_000 < 500);
            assertTrue(LinkPreview.WORKERS.getPoolSize() <= 16);
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void 압축_푼_크기_한도는_4MB() {
        assertEquals(4 * 1024 * 1024, LinkPreview.MAX_DECODED_BYTES);
        assertTrue(LinkPreview.MAX_BODY_BYTES <= LinkPreview.MAX_DECODED_BYTES);
    }
}
