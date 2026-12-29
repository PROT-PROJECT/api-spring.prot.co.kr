package kr.co.prot.api.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** S3MediaStorage 를 로컬의 가짜 S3(경로 방식 엔드포인트)에 붙여 올리기, 있는지 보기, 접두어로 지우기를 확인한다. 실제 버킷의 ACL, 목록 권한은 배포 때 한 번 확인해야 한다 */
class S3MediaStorageTest {

    static final String BUCKET = "test-bucket";
    static final Pattern KEY = Pattern.compile("<Key>(.*?)</Key>");

    HttpServer server;
    final Map<String, byte[]> objects = new TreeMap<>();
    final Map<String, Map<String, String>> headers = new ConcurrentHashMap<>();
    final List<String> deleteCalls = new ArrayList<>();
    S3MediaStorage s3;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        s3 = new S3MediaStorage(BUCKET, "ap-northeast-2", "http://127.0.0.1:" + server.getAddress().getPort(), true, "AKIATESTTESTTESTTEST", "secretsecretsecretsecretsecretsecretsecr", "public-read");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String query = ex.getRequestURI().getRawQuery() == null ? "" : ex.getRequestURI().getRawQuery();
        byte[] body = ex.getRequestBody().readAllBytes();
        String prefix = "/" + BUCKET + "/";
        synchronized (objects) {
            if (method.equals("PUT") && path.startsWith(prefix)) {
                String key = path.substring(prefix.length());
                // aws-chunked 로 오면 본문에 조각 표시가 섞이므로 원본이 들어 있는지만 본다
                objects.put(key, body);
                Map<String, String> h = new ConcurrentHashMap<>();
                ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(), v.get(0)));
                headers.put(key, h);
                ex.getResponseHeaders().add("ETag", "\"etag\"");
                ex.sendResponseHeaders(200, -1);
            } else if (method.equals("HEAD") && path.startsWith(prefix)) {
                ex.sendResponseHeaders(objects.containsKey(path.substring(prefix.length())) ? 200 : 404, -1);
            } else if (method.equals("GET") && path.equals("/" + BUCKET) && query.contains("list-type=2")) {
                String p = java.net.URLDecoder.decode(Pattern.compile("(?:^|&)prefix=([^&]*)").matcher(query).results().map(m -> m.group(1)).findFirst().orElse(""), StandardCharsets.UTF_8);
                StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Name>" + BUCKET + "</Name><Prefix>" + p + "</Prefix><MaxKeys>1000</MaxKeys><IsTruncated>false</IsTruncated>");
                int n = 0;
                for (var e : objects.entrySet()) {
                    if (e.getKey().startsWith(p)) {
                        xml.append("<Contents><Key>").append(e.getKey()).append("</Key><Size>").append(e.getValue().length).append("</Size></Contents>");
                        n++;
                    }
                }
                xml.append("<KeyCount>").append(n).append("</KeyCount></ListBucketResult>");
                send(ex, 200, xml.toString());
            } else if (method.equals("POST") && path.equals("/" + BUCKET) && query.startsWith("delete")) {
                var m = KEY.matcher(new String(body, StandardCharsets.UTF_8));
                StringBuilder errors = new StringBuilder();
                while (m.find()) {
                    // denied/ 아래는 지우지 못하는 키 (권한 없음). 응답은 200 이고 오류가 키마다 담겨 온다
                    if (m.group(1).startsWith("denied/")) {
                        errors.append("<Error><Key>").append(m.group(1)).append("</Key><Code>AccessDenied</Code><Message>Access Denied</Message></Error>");
                        continue;
                    }
                    objects.remove(m.group(1));
                    deleteCalls.add(m.group(1));
                }
                send(ex, 200, "<?xml version=\"1.0\" encoding=\"UTF-8\"?><DeleteResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" + errors + "</DeleteResult>");
            } else {
                send(ex, 400, "<Error><Code>InvalidRequest</Code><Message>" + method + " " + path + "?" + query + "</Message></Error>");
            }
        }
    }

    private static void send(HttpExchange ex, int status, String xml) throws IOException {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/xml");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @Test
    void putSetsHeadersAndDeleteAllRemovesOnlyThePrefix() {
        byte[] png = "PNGDATA-PNGDATA-PNGDATA".getBytes(StandardCharsets.UTF_8);
        s3.put("7/abc.png", png, "image/png");
        s3.put("7/conversions/abc-optimized.webp", "WEBP".getBytes(StandardCharsets.UTF_8), "image/webp");
        s3.put("70/other.png", png, "image/png");
        assertTrue(s3.exists("7/abc.png"));
        assertTrue(s3.exists("7/conversions/abc-optimized.webp"));
        assertFalse(s3.exists("7/none.png"));
        Map<String, String> h = headers.get("7/abc.png");
        assertEquals("image/png", h.get("content-type"));
        assertEquals("max-age=604800", h.get("cache-control"));
        assertEquals("public-read", h.get("x-amz-acl"));
        assertTrue(new String(objects.get("7/abc.png"), StandardCharsets.ISO_8859_1).contains("PNGDATA-PNGDATA-PNGDATA"), "본문이 그대로 올라간다");
        // 폴더(접두어 7/)만 지운다. 70/ 은 그대로
        s3.deleteAll("7/");
        assertFalse(s3.exists("7/abc.png"));
        assertFalse(s3.exists("7/conversions/abc-optimized.webp"));
        assertTrue(s3.exists("70/other.png"));
        assertEquals(List.of("7/abc.png", "7/conversions/abc-optimized.webp"), deleteCalls);
        // 지울 것이 없어도 오류가 아니다
        s3.deleteAll("7/");
    }

    @Test
    void deleteRemovesOnlyTheGivenKeysWithoutListing() {
        byte[] data = "X".getBytes(StandardCharsets.UTF_8);
        s3.put("8/a.png", data, "image/png");
        s3.put("8/conversions/a-optimized.webp", data, "image/webp");
        s3.put("8/other.png", data, "image/png");
        s3.delete(List.of("8/a.png", "8/conversions/a-optimized.webp", "8/없는 파일.png"));
        assertFalse(s3.exists("8/a.png"));
        assertFalse(s3.exists("8/conversions/a-optimized.webp"));
        assertTrue(s3.exists("8/other.png"), "같은 폴더의 다른 파일은 그대로 (Spatie 처럼 그 사진 파일만 지운다)");
        // 지울 것이 없어도 오류가 아니고, 목록을 부르지 않아 목록 권한이 없어도 된다
        s3.delete(List.of());
    }

    @Test
    void deleteFailsWhenTheStoreRejectsAKeyButStillDeletesTheOthers() {
        byte[] data = "X".getBytes(StandardCharsets.UTF_8);
        s3.put("9/a.png", data, "image/png");
        s3.put("denied/9/b.png", data, "image/png");
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> s3.delete(List.of("9/a.png", "denied/9/b.png")));
        assertTrue(e.getMessage().contains("AccessDenied") && e.getMessage().contains("1건"), e.getMessage());
        assertFalse(e.getMessage().contains("9/b.png"), "키는 메시지에 싣지 않는다");
        assertFalse(s3.exists("9/a.png"), "거부되지 않은 키는 지워진다");
        assertTrue(s3.exists("denied/9/b.png"));
    }

    @Test
    void blankBucketFailsOnlyWhenUsed() {
        var none = new S3MediaStorage("", "ap-northeast-2", null, false, null, null, null);
        try {
            none.exists("1/a.png");
            throw new AssertionError("버킷이 비면 쓰는 순간 실패해야 한다");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("AWS_BUCKET"));
        }
    }
}
