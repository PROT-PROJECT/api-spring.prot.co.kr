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
 * 웹은 모든 저장을 multipart 로 보낸다. 내장 Tomcat 의 기본 한도(칸 50개, 글 합계 2MB)를 넘으면 RequestNormalizeFilter 가 본문을 {} 로 읽어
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
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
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
        // 글 합계가 2MB(Tomcat 기본)를 넘는 요청
        var res = post(3, 1_500_000);
        assertEquals(200, res.statusCode(), res.body());
    }
}
