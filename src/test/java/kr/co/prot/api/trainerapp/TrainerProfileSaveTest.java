package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/** PATCH /api/trainer/profile — 자격증 맞추기, 인증 풀림, 남의 자격증 id 면 아무것도 바꾸지 않음(사진 파일도), 사진 칸 맞추기 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class TrainerProfileSaveTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "tp-save-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaStorage storage;

    long trainer;
    long profile;
    long other;
    long mine1;
    long mine2;
    long foreign;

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
        trainer = insert("insert into trainers (name, trainer_code, created_at, updated_at) values ('" + TAG + "', 'T" + (int) (Math.random() * 9000 + 1000) + "', '" + t + "', '" + t + "')");
        profile = insert("insert into trainer_profiles (trainer_id, created_at, updated_at) values (" + trainer + ", '" + t + "', '" + t + "')");
        long otherTrainer = insert("insert into trainers (name, trainer_code, created_at, updated_at) values ('" + TAG + "', 'U" + (int) (Math.random() * 9000 + 1000) + "', '" + t + "', '" + t + "')");
        other = insert("insert into trainer_profiles (trainer_id, created_at, updated_at) values (" + otherTrainer + ", '" + t + "', '" + t + "')");
        mine1 = insert("insert into trainer_certificates (trainer_profile_id, name, issuer, acquired_year, verified_at, created_at, updated_at) values (" + profile + ", '자격1', '발행1', 2018, '" + t + "', '" + t + "', '" + t + "')");
        mine2 = insert("insert into trainer_certificates (trainer_profile_id, name, issuer, acquired_year, created_at, updated_at) values (" + profile + ", '자격2', '발행2', 2019, '" + t + "', '" + t + "')");
        foreign = insert("insert into trainer_certificates (trainer_profile_id, name, issuer, acquired_year, created_at, updated_at) values (" + other + ", '남의 자격', '발행', 2017, '" + t + "', '" + t + "')");
    }

    @AfterEach
    void clean() {
        List<Long> media = jdbc.sql("select id from media where (model_type = 'trainer' and model_id in (select id from trainers where name = '" + TAG + "')) or (model_type = 'trainer_profile' and model_id in (select id from trainer_profiles where trainer_id in (select id from trainers where name = '" + TAG + "')))").query(Long.class).list();
        media.forEach(i -> storage.deleteAll(i + "/"));
        if (!media.isEmpty()) {
            jdbc.sql("delete from media where id in (:ids)").param("ids", media).update();
        }
        jdbc.sql("delete from trainer_certificates where trainer_profile_id in (select id from trainer_profiles where trainer_id in (select id from trainers where name = '" + TAG + "'))").update();
        jdbc.sql("delete from trainer_profiles where trainer_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
    }

    MockMultipartHttpServletRequestBuilder patch(Map<String, String> fields, Map<String, byte[]> files) {
        var b = multipart(org.springframework.http.HttpMethod.PATCH, "/api/trainer/profile").header("Authorization", "Bearer " + jwt.issue(AccountType.TRAINER, trainer, "http://x/")).header("X-Real-IP", "10.6.6." + IP.getAndIncrement());
        fields.forEach((k, v) -> b.part(new MockPart(k, null, v.getBytes(StandardCharsets.UTF_8))));
        files.forEach((k, v) -> b.part(new MockPart(k, "f.png", v)));
        return b;
    }

    int status(MockMultipartHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse().getStatus();
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void foreignCertificateIdChangesNothingAndLeavesNoFiles() throws Exception {
        var fields = new java.util.LinkedHashMap<String, String>();
        fields.put("career_years", "3");
        fields.put("introduction", "바뀌면 안 되는 소개");
        fields.put("certificates[0][id]", String.valueOf(mine1));
        fields.put("certificates[0][name]", "자격1 바뀜");
        fields.put("certificates[0][issuer]", "발행1");
        fields.put("certificates[0][acquired_year]", "2018");
        fields.put("certificates[1][id]", String.valueOf(foreign));
        fields.put("certificates[1][name]", "x");
        fields.put("certificates[1][issuer]", "y");
        fields.put("certificates[1][acquired_year]", "2020");
        var res = mvc.perform(patch(fields, Map.of("img", png(11)))).andReturn().getResponse();
        assertEquals(403, res.getStatus());
        assertTrue(res.getContentAsString(StandardCharsets.UTF_8).contains("자격증을 찾을 수 없습니다. 프로필 편집을 다시 열어주세요."));
        assertEquals(0, count("select count(*) from trainer_profiles where id = " + profile + " and (introduction is not null or career_started_year is not null)"));
        assertEquals("자격1", jdbc.sql("select name from trainer_certificates where id = :i").param("i", mine1).query(String.class).single());
        assertEquals(1, count("select count(*) from trainer_certificates where id = " + mine1 + " and verified_at is not null"));
        assertEquals(1, count("select count(*) from trainer_certificates where id = " + foreign + " and name = '남의 자격'"));
        assertEquals(0, count("select count(*) from media where model_type = 'trainer' and model_id = " + trainer));
    }

    @Test
    void 대표_사진은_정해진_형식만_받는다() throws Exception {
        assertEquals(422, status(patch(Map.of("career_years", "2"), Map.of("img[0]", png(11)))));
        assertEquals(0, count("select count(*) from media where model_type = 'trainer' and model_id = " + trainer));
    }

    @Test
    void savesCertificatesPhotosAndClearsVerificationOnlyWhenChanged() throws Exception {
        var fields = new java.util.LinkedHashMap<String, String>();
        fields.put("career_years", "2");
        fields.put("specialties[0]", "DIET");
        // 1번: 그대로 (인증 유지), 2번은 보내지 않아 지워진다, 새 행 추가
        fields.put("certificates[0][id]", String.valueOf(mine1));
        fields.put("certificates[0][name]", "자격1");
        fields.put("certificates[0][issuer]", "발행1");
        fields.put("certificates[0][acquired_year]", "2018");
        fields.put("certificates[1][name]", "새 자격");
        fields.put("certificates[1][issuer]", "새 발행");
        fields.put("certificates[1][acquired_year]", "2024");
        assertEquals(200, status(patch(fields, Map.of("img", png(12), "photo_imgs[0]", png(13), "photo_imgs[1]", png(14)))));
        assertEquals(1, count("select count(*) from trainer_certificates where id = " + mine1 + " and verified_at is not null"), "바뀌지 않은 자격증은 인증이 그대로");
        assertEquals(0, count("select count(*) from trainer_certificates where id = " + mine2), "보내지 않은 내 자격증은 지운다");
        assertEquals(1, count("select count(*) from trainer_certificates where id = " + foreign), "남의 자격증은 건드리지 않는다");
        assertEquals(1, count("select count(*) from trainer_certificates where trainer_profile_id = " + profile + " and name = '새 자격' and verified_at is null"));
        assertEquals(1, count("select count(*) from media where model_type = 'trainer' and model_id = " + trainer + " and collection_name = 'img'"));
        assertEquals(2, count("select count(*) from media where model_type = 'trainer_profile' and model_id = " + profile + " and collection_name = 'photo_imgs'"));

        // 이름을 바꾸면 인증이 풀리고, 대표 사진을 다시 올리면 이전 사진은 지워진다
        String oldKey = jdbc.sql("select concat(id, '/', file_name) from media where model_type = 'trainer' and model_id = :t").param("t", trainer).query(String.class).single();
        assertTrue(storage.exists(oldKey));
        var again = new java.util.LinkedHashMap<String, String>();
        again.put("certificates[0][id]", String.valueOf(mine1));
        again.put("certificates[0][name]", "자격1 바뀜");
        again.put("certificates[0][issuer]", "발행1");
        again.put("certificates[0][acquired_year]", "2018");
        assertEquals(200, status(patch(again, Map.of("img", png(15)))));
        assertEquals(1, count("select count(*) from trainer_certificates where id = " + mine1 + " and verified_at is null and name = '자격1 바뀜'"));
        assertEquals(0, count("select count(*) from trainer_certificates where trainer_profile_id = " + profile + " and name = '새 자격'"), "다시 보낸 목록에 없으면 지운다");
        assertEquals(1, count("select count(*) from media where model_type = 'trainer' and model_id = " + trainer));
        assertTrue(!storage.exists(oldKey), "이전 대표 사진 파일은 커밋 뒤에 지운다");
        // 사진 칸 키가 없으면 그대로
        assertEquals(2, count("select count(*) from media where model_type = 'trainer_profile' and model_id = " + profile));
    }
}
