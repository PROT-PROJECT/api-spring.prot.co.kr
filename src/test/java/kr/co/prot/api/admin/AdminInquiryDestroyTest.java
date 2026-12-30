package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** 관리자 문의 일괄 삭제 (PHP Admin\InquiryController::destroy). 문의를 하나씩 지워 Spatie 가 첨부 사진(media 행과 파일)도 지운다. 웹이 보내는 모양대로 ids 는 쿼리로 보낸다 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media", "prot.media.disk=public"})
class AdminInquiryDestroyTest {

    static final String TAG = "inq-destroy-test";
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));
    static final DateTimeFormatter F = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaStorage storage;

    final LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
    long admin, center, centerUser;

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long inquiry() {
        return insert("insert into inquiries (center_id, center_user_id, type, title, description, created_at, updated_at) values (" + center + ", " + centerUser + ", 'ETC', '" + TAG + "', '본문', '" + F.format(now) + "', '" + F.format(now) + "')");
    }

    /** media 행과 원본, 경량본 파일 (파일 이름이 겹치지 않게 번호를 붙인다) */
    long photo(String model, long modelId) {
        String file = TAG + SEQ.getAndIncrement() + ".jpg";
        long id = insert("insert into media (model_type, model_id, uuid, collection_name, name, file_name, mime_type, disk, conversions_disk, size, manipulations, custom_properties, generated_conversions, responsive_images, created_at, updated_at)"
                + " values ('" + model + "', " + modelId + ", 'idt-" + file.substring(TAG.length()).replace(".jpg", "") + "', 'photo_imgs', 'p', '" + file + "', 'image/jpeg', 'public', 'public', 1, '[]', '[]', '{\"optimized\": true}', '[]', '" + F.format(now) + "', '" + F.format(now) + "')");
        storage.put(id + "/" + file, new byte[] {1}, "image/jpeg");
        storage.put(id + "/conversions/" + file.replace(".jpg", "") + "-optimized.webp", new byte[] {1}, "image/webp");
        return id;
    }

    String fileOf(long mediaId) {
        return jdbc.sql("select file_name from media where id = :id").param("id", mediaId).query(String.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        String t = F.format(now);
        admin = insert("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', 'SUPER', '" + t + "', '" + t + "')");
        long owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', 'D" + String.format("%04d", SEQ.getAndIncrement() % 10000) + "', '" + TAG + "', " + owner + ", '" + t + "', '" + t + "')");
        centerUser = insert("insert into center_users (center_id, contact, joined_on, name, created_at, updated_at) values (" + center + ", '01077778888', '" + t.substring(0, 10) + "', '" + TAG + "', '" + t + "', '" + t + "')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from media where uuid like 'idt-%'").update();
        jdbc.sql("delete from inquiries where title = '" + TAG + "'").update();
        jdbc.sql("delete from center_users where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
        jdbc.sql("delete from admins where name = '" + TAG + "'").update();
    }

    long count(String table, String where) {
        return jdbc.sql("select count(*) from " + table + " where " + where).query(Long.class).single();
    }

    @Test
    void deletingInquiriesAlsoDeletesTheirPhotoRowsAndFiles() throws Exception {
        long withPhotos = inquiry();
        long plain = inquiry();
        long kept = inquiry();
        long m1 = photo("inquiry", withPhotos);
        long m2 = photo("inquiry", withPhotos);
        long keptPhoto = photo("inquiry", kept);
        // 같은 번호의 다른 모델 사진은 건드리지 않는다
        long otherModel = photo("notice", withPhotos);
        String f1 = fileOf(m1);
        String f2 = fileOf(m2);
        String fKept = fileOf(keptPhoto);
        assertTrue(storage.exists(m1 + "/" + f1));

        var res = mvc.perform(delete("/api/admin/inquiries").queryParam("ids[]", String.valueOf(withPhotos), String.valueOf(plain))
                .header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")).header("X-Real-IP", "10.8.8." + SEQ.getAndIncrement() % 200)).andReturn().getResponse();
        assertEquals(200, res.getStatus(), res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));

        assertEquals(0, count("inquiries", "id in (" + withPhotos + ", " + plain + ")"));
        assertEquals(0, count("media", "id in (" + m1 + ", " + m2 + ")"));
        assertFalse(storage.exists(m1 + "/" + f1));
        assertFalse(storage.exists(m1 + "/conversions/" + f1.replace(".jpg", "") + "-optimized.webp"));
        assertFalse(storage.exists(m2 + "/" + f2));
        // 지우지 않은 문의의 사진과 다른 모델의 사진은 그대로
        assertEquals(1, count("inquiries", "id = " + kept));
        assertEquals(2, count("media", "id in (" + keptPhoto + ", " + otherModel + ")"));
        assertTrue(storage.exists(keptPhoto + "/" + fKept));
    }
}
