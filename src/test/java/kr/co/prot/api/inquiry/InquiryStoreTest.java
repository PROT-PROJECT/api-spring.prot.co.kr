package kr.co.prot.api.inquiry;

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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/** POST /api/inquiries — 접수하면 문의, 사진, 대표 알림이 한 번씩 생기고, 막히면 아무것도(사진 파일까지) 남지 않는다 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class InquiryStoreTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "inq-store-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaStorage storage;

    long owner;
    long center;
    long user;
    long centerUser;

    static byte[] png(int w, int h) throws Exception {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(im, "png", out);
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
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'I" + String.format("%04d", SEQ.getAndIncrement() % 10000) + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        insert("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + center + ", 0, 'ACTIVE', '" + TAG + System.nanoTime() + "', '" + t + "', '" + t + "')");
        user = insert("insert into users (name, created_at, updated_at) values ('" + TAG + "', '" + t + "', '" + t + "')");
        centerUser = insert("insert into center_users (center_id, user_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", " + user + ", '01011112222', '" + t.substring(0, 10) + "', '" + TAG + "회원', '" + t + "', '" + t + "')");
    }

    @AfterEach
    void clean() {
        List<Long> media = jdbc.sql("select m.id from media m where m.model_type = 'inquiry' and m.model_id in (select id from inquiries where center_id in (select id from centers where name = '" + TAG + "'))").query(Long.class).list();
        media.forEach(i -> storage.deleteAll(i + "/"));
        jdbc.sql("delete from media where id in (:ids)").param("ids", media.isEmpty() ? List.of(-1L) : media).update();
        jdbc.sql("delete from notifications where account_type = 'owner' and account_id in (select id from owners where name = '" + TAG + "')").update();
        jdbc.sql("delete from inquiries where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "회원'").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from users where name = '" + TAG + "'").update();
    }

    MockMultipartHttpServletRequestBuilder form(Map<String, String> fields, int photos) throws Exception {
        var b = multipart("/api/inquiries").header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/")).header("X-Real-IP", "10.9.9." + IP.getAndIncrement());
        for (var e : fields.entrySet()) {
            b.part(new MockPart(e.getKey(), null, e.getValue().getBytes(StandardCharsets.UTF_8)));
        }
        for (int i = 0; i < photos; i++) {
            b.part(new MockPart("photo_imgs[" + i + "]", "p" + i + ".png", png(10 + i, 10)));
        }
        return b;
    }

    Map<String, String> fields(String... extra) {
        var m = new java.util.LinkedHashMap<String, String>();
        m.put("center_id", String.valueOf(center));
        m.put("type", "ETC");
        m.put("title", "제목 " + TAG);
        m.put("description", "본문");
        for (int i = 0; i < extra.length; i += 2) {
            if (extra[i + 1] == null) {
                m.remove(extra[i]);
            } else {
                m.put(extra[i], extra[i + 1]);
            }
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockMultipartHttpServletRequestBuilder b, int expected) throws Exception {
        MockHttpServletResponse res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return JSON.readValue(s, Map.class);
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    @SuppressWarnings("unchecked")
    void storesInquiryPhotosAndNotifiesOwnerOnce() throws Exception {
        Map<String, Object> out = call(form(fields("is_anonymous", "1"), 2), 200);
        Map<String, Object> data = (Map<String, Object>) out.get("data");
        assertEquals(1, data.get("is_anonymous"));
        assertEquals("PENDING", data.get("status"));
        assertEquals(2, ((List<?>) data.get("photo_imgs")).size());
        assertEquals(center, ((Number) ((Map<?, ?>) data.get("center")).get("id")).longValue());
        long id = ((Number) data.get("id")).longValue();
        List<Map<String, Object>> media = jdbc.sql("select * from media where model_type = 'inquiry' and model_id = :i order by order_column").param("i", id).query().listOfRows();
        assertEquals(2, media.size());
        for (Map<String, Object> m : media) {
            assertTrue(storage.exists(m.get("id") + "/" + m.get("file_name")));
        }
        List<Map<String, Object>> notes = jdbc.sql("select * from notifications where account_type = 'owner' and account_id = :o").param("o", owner).query().listOfRows();
        assertEquals(1, notes.size(), "대표 알림은 한 번만");
        assertEquals("OWNER_INQUIRY_RECEIVED", notes.get(0).get("type"));
        assertEquals("제목 " + TAG + " 문의가 도착했습니다.", notes.get(0).get("title"));
        assertEquals("익명", notes.get(0).get("message"));
        assertEquals("center", notes.get(0).get("notifiable_type"));
        assertEquals("inquiry", notes.get(0).get("subject_type"));
        assertEquals(id, ((Number) notes.get(0).get("subject_id")).longValue());
    }

    @Test
    void namedInquiryNotifiesWithMemberName() throws Exception {
        call(form(fields(), 0), 200);
        assertEquals(TAG + "회원", jdbc.sql("select message from notifications where account_type = 'owner' and account_id = :o").param("o", owner).query(String.class).single());
    }

    @Test
    void invalidRequestLeavesNothingBehind() throws Exception {
        call(form(fields("title", null), 2), 422);
        call(form(fields(), 4), 422);
        assertEquals(0, count("select count(*) from inquiries where center_id = " + center));
        assertEquals(0, count("select count(*) from media where model_type = 'inquiry' and model_id not in (select id from inquiries)"));
        assertEquals(0, count("select count(*) from notifications where account_type = 'owner' and account_id = " + owner));
    }

    @Test
    void blockedWhenNotLinkedOrUnusable() throws Exception {
        jdbc.sql("update center_subscriptions set status = 'PENDING' where center_id = :c").param("c", center).update();
        assertEquals("지금 이용할 수 없는 헬스장입니다.", call(form(fields(), 1), 403).get("message"));
        jdbc.sql("update center_subscriptions set status = 'ACTIVE' where center_id = :c").param("c", center).update();
        jdbc.sql("update center_users set deleted_at = now() where id = :i").param("i", centerUser).update();
        assertEquals("선택한 헬스장이 없습니다.", call(form(fields(), 1), 403).get("message"));
        assertEquals(0, count("select count(*) from inquiries where center_id = " + center));
        assertEquals(0, count("select count(*) from notifications where account_type = 'owner' and account_id = " + owner));
        assertEquals(0, count("select count(*) from media where model_type = 'inquiry' and model_id not in (select id from inquiries)"));
    }
}
