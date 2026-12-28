package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.media.MediaStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

/** PATCH /api/admin/trainer-profiles/{id} — 보낸 칸만 바꾸기(전문분야, 사진 칸은 키가 없으면 그대로), 바뀐 것이 없으면 updated_at 그대로 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class AdminTrainerProfileSaveTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final String TAG = "atp-save-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaStorage storage;

    long admin;
    long trainer;
    long profile;

    static byte[] png(int w) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, 10, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        String t = LocalDateTime.now(Dates.SEOUL).withNano(0).toString().replace('T', ' ');
        admin = insert("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', 'GENERAL', '" + t + "', '" + t + "')");
        trainer = insert("insert into trainers (name, trainer_code, created_at, updated_at) values ('" + TAG + "', 'A" + (int) (Math.random() * 9000 + 1000) + "', '" + t + "', '" + t + "')");
        profile = insert("insert into trainer_profiles (trainer_id, career_started_year, introduction, specialties, created_at, updated_at) values (" + trainer + ", 2019, '옛 소개', '[\"REHAB\"]', '2020-01-01 00:00:00', '2020-01-01 00:00:00')");
    }

    @AfterEach
    void clean() {
        List<Long> media = jdbc.sql("select id from media where model_type = 'trainer_profile' and model_id in (select id from trainer_profiles where trainer_id in (select id from trainers where name = '" + TAG + "'))").query(Long.class).list();
        media.forEach(i -> storage.deleteAll(i + "/"));
        if (!media.isEmpty()) {
            jdbc.sql("delete from media where id in (:ids)").param("ids", media).update();
        }
        jdbc.sql("delete from trainer_profiles where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    MockMultipartHttpServletRequestBuilder patch(Map<String, String> fields, Map<String, byte[]> files) {
        var b = multipart(HttpMethod.PATCH, "/api/admin/trainer-profiles/" + profile).header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.5.5." + IP.getAndIncrement());
        fields.forEach((k, v) -> b.part(new MockPart(k, null, v.getBytes(StandardCharsets.UTF_8))));
        files.forEach((k, v) -> b.part(new MockPart(k, "f.png", v)));
        return b;
    }

    String row(String column) {
        return jdbc.sql("select " + column + " from trainer_profiles where id = :i").param("i", profile).query((rs, n) -> rs.getString(1)).list().get(0);
    }

    @Test
    void savesOnlySentFieldsAndKeepsUpdatedAtWhenNothingChanged() throws Exception {
        var f = new LinkedHashMap<String, String>();
        f.put("career_started_year", "2019");
        f.put("introduction", "옛 소개");
        f.put("specialties[0]", "REHAB");
        var res = mvc.perform(patch(f, Map.of())).andReturn().getResponse();
        assertEquals(200, res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
        assertEquals("2020-01-01 00:00:00", row("date_format(updated_at, '%Y-%m-%d %H:%i:%s')"), "같은 값이면 쓰지 않는다");
        // 전문분야 키가 없으면 그대로, 소개를 빼면 비운다
        assertEquals(200, mvc.perform(patch(Map.of("career_started_year", "2020"), Map.of())).andReturn().getResponse().getStatus());
        assertEquals("2020", row("career_started_year"));
        assertEquals("[\"REHAB\"]", row("specialties"));
        assertEquals(null, row("introduction"), "보내지 않은 소개는 null 로 맞춘다 (PHP 가 validated 에서 빠진 칸을 null 로 본다)");
    }

    @Test
    void photoFieldIsOnlySyncedWhenTheKeyIsSent() throws Exception {
        assertEquals(200, mvc.perform(patch(Map.of(), Map.of("photo_imgs[0]", png(11), "photo_imgs[1]", png(12)))).andReturn().getResponse().getStatus());
        assertEquals(2, jdbc.sql("select count(*) from media where model_type = 'trainer_profile' and model_id = :p").param("p", profile).query(Long.class).single());
        assertEquals(200, mvc.perform(patch(Map.of("introduction", "x"), Map.of())).andReturn().getResponse().getStatus());
        assertEquals(2, jdbc.sql("select count(*) from media where model_type = 'trainer_profile' and model_id = :p").param("p", profile).query(Long.class).single(), "키가 없으면 사진은 그대로");
        var tooMany = new LinkedHashMap<String, byte[]>();
        for (int i = 0; i < 11; i++) {
            tooMany.put("photo_imgs[" + i + "]", png(20 + i));
        }
        var res = mvc.perform(patch(Map.of(), tooMany)).andReturn().getResponse();
        assertEquals(422, res.getStatus());
        assertTrue(res.getContentAsString(StandardCharsets.UTF_8).contains("10개를 초과할 수 없습니다"));
    }
}
