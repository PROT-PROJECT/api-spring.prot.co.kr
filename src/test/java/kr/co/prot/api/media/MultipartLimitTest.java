package kr.co.prot.api.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;
import javax.imageio.ImageIO;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/**
 * 웹은 모든 저장을 multipart 로 보낸다. 내장 Tomcat 의 한도(칸 수 max-part-count, 글 합계 max-http-form-post-size 1MB)를 넘으면 RequestNormalizeFilter 가 본문을 {} 로 읽어
 * 정상 요청이 "입력해주세요" 로 막힌다. MockMvc 는 Tomcat 을 거치지 않으므로 실제 서버(RANDOM_PORT)로 보낸다
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class MultipartLimitTest {

    static final String TAG = "mp-limit-test";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaStorage storage;

    long owner;

    @BeforeEach
    void seed() {
        clean();
        String t = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
        jdbc.sql("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')").update();
        owner = jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @AfterEach
    void clean() {
        java.util.List<Long> ids = jdbc.sql("select id from media where model_type = 'image' and name = 'mp-limit.png'").query(Long.class).list();
        ids.forEach(i -> storage.deleteAll(i + "/"));
        jdbc.sql("delete from media where model_type = 'image' and name = 'mp-limit.png'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    HttpResponse<String> post(int textParts, int textBytesEach) throws Exception {
        return post(textParts, textBytesEach, 0);
    }

    /** fileExtraBytes: 사진 뒤에 붙이는 덤 바이트 (PNG 는 IEND 뒤를 무시한다) */
    HttpResponse<String> post(int textParts, int textBytesEach, int fileExtraBytes) throws Exception {
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        png.write(new byte[fileExtraBytes]);
        String b = "----t" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        for (int i = 0; i < textParts; i++) {
            body.write(("--" + b + "\r\nContent-Disposition: form-data; name=\"extra" + i + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write("가".repeat(textBytesEach / 3).getBytes(StandardCharsets.UTF_8));
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"mp-limit.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(png.toByteArray());
        body.write(("\r\n--" + b + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/images"))
                .header("Content-Type", "multipart/form-data; boundary=" + b).header("Accept", "application/json")
                .header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.5." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void manyFieldsStillParse() throws Exception {
        // 50칸(Tomcat 기본)을 넘는 요청: 루틴 저장은 운동 3개 x 2세트면 52칸
        for (int parts : new int[] {49, 52, 200}) {
            var res = post(parts, 30);
            assertEquals(200, res.statusCode(), parts + "칸: " + res.body());
            assertTrue(res.body().startsWith("\""), "이미지 주소가 와야 한다");
        }
    }

    @Test
    void longTextStillParses() throws Exception {
        // 글 합계가 1MB 한도(server.tomcat.max-http-form-post-size = RequestNormalizeFilter.MAX_BODY) 바로 안: 900KB
        var res = post(3, 300_000);
        assertEquals(200, res.statusCode(), res.body());
    }

    @Test
    void textBeyondTheLimitIsRefusedWithMessage() throws Exception {
        // 글 합계가 1MB 를 넘으면 빈 본문으로 읽지 않고 이유를 알려 주는 422 (message, errors)
        var res = post(3, 400_000);
        assertEquals(422, res.statusCode(), res.body());
        assertTrue(res.body().contains("요청 내용이 너무 큽니다"), res.body());
        assertTrue(res.body().contains("\"errors\""), res.body());
    }

    @Test
    void bigFileDoesNotCountTowardTheTextLimit() throws Exception {
        // 사진(파일 파트)은 디스크로 가서 글 한도에 들지 않는다: 3MB 짜리 파일 + 작은 글
        var res = post(2, 30, 3 * 1024 * 1024);
        assertEquals(200, res.statusCode(), res.body());
    }
}
