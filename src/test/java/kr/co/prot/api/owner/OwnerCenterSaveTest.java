package kr.co.prot.api.owner;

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

/** PATCH /api/owner/center — 편의시설 다시 만들기, 빠진 사진 칸 비우기, 바뀐 것이 없으면 updated_at 그대로, 이용 못 하는 센터는 막기 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"prot.media.storage=local", "prot.media.local-root=build/test-media"})
class OwnerCenterSaveTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final String TAG = "oc-save-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired MediaStorage storage;

    long owner;
    long center;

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
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('" + TAG + "', '0105" + (int) (Math.random() * 9000000 + 1000000) + "', '" + TAG + System.nanoTime() + "@t.kr', 'x', '" + t + "', '" + t + "')");
        center = insert("insert into centers (owner_id, name, code, business_number, address, latitude, longitude, created_at, updated_at) values (" + owner + ", '" + TAG + "', 'C" + (int) (Math.random() * 9000 + 1000) + "', '1234567890', '원래 주소', 37.5, 127.1, '2020-01-01 00:00:00', '2020-01-01 00:00:00')");
        jdbc.sql("insert into center_subscriptions (center_id, is_exempt, status, customer_key, created_at, updated_at) values (" + center + ", 1, 'PENDING', 'ck-" + center + "', '" + t + "', '" + t + "')").update();
        jdbc.sql("insert into center_facilities (center_id, name, `order`, created_at, updated_at) values (" + center + ", '옛 시설', 1, '" + t + "', '" + t + "')").update();
        jdbc.sql("update owners set center_id = " + center + " where id = " + owner).update();
    }

    @AfterEach
    void clean() {
        List<Long> media = jdbc.sql("select id from media where model_type = 'center' and model_id in (select id from centers where name = '" + TAG + "')").query(Long.class).list();
        media.forEach(i -> storage.deleteAll(i + "/"));
        if (!media.isEmpty()) {
            jdbc.sql("delete from media where id in (:ids)").param("ids", media).update();
        }
        jdbc.sql("delete from center_facilities where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_subscriptions where center_id in (select id from centers where name = '" + TAG + "')").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    MockMultipartHttpServletRequestBuilder patch(Map<String, String> fields, Map<String, byte[]> files) {
        var b = multipart(HttpMethod.PATCH, "/api/owner/center").header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/")).header("X-Real-IP", "10.7.7." + IP.getAndIncrement());
        fields.forEach((k, v) -> b.part(new MockPart(k, null, v.getBytes(StandardCharsets.UTF_8))));
        files.forEach((k, v) -> b.part(new MockPart(k, "f.png", v)));
        return b;
    }

    Map<String, String> base() {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("name", TAG);
        f.put("address", "원래 주소");
        f.put("latitude", "37.5000000");
        f.put("longitude", "127.1000000");
        return f;
    }

    long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void rebuildsFacilitiesInOrderAndSkipsWriteWhenNothingChanged() throws Exception {
        var f = base();
        f.put("facilities[0]", "PT존");
        f.put("facilities[1]", "샤워실");
        var res = mvc.perform(patch(f, Map.of())).andReturn().getResponse();
        assertEquals(200, res.getStatus(), res.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(List.of("PT존", "샤워실"), jdbc.sql("select name from center_facilities where center_id = :c order by `order`").param("c", center).query(String.class).list());
        assertEquals(List.of(1L, 2L), jdbc.sql("select `order` from center_facilities where center_id = :c order by `order`").param("c", center).query(Long.class).list());
        // 센터 값이 같으면 센터 행은 쓰지 않는다 (updated_at 그대로)
        assertEquals("2020-01-01 00:00:00", jdbc.sql("select date_format(updated_at, '%Y-%m-%d %H:%i:%s') from centers where id = :c").param("c", center).query(String.class).single());
        // 이름이 바뀌면 쓰고 updated_at 이 바뀐다
        f.put("address", "새 주소");
        assertEquals(200, mvc.perform(patch(f, Map.of())).andReturn().getResponse().getStatus());
        assertEquals("새 주소", jdbc.sql("select address from centers where id = :c").param("c", center).query(String.class).single());
        assertTrue(!"2020-01-01 00:00:00".equals(jdbc.sql("select date_format(updated_at, '%Y-%m-%d %H:%i:%s') from centers where id = :c").param("c", center).query(String.class).single()));
        // facilities 를 빼면 빈 목록으로 본다
        assertEquals(200, mvc.perform(patch(base(), Map.of())).andReturn().getResponse().getStatus());
        assertEquals(0, count("select count(*) from center_facilities where center_id = " + center));
    }

    @Test
    void missingPhotoFieldsClearTheCollections() throws Exception {
        var f = base();
        assertEquals(200, mvc.perform(patch(f, Map.of("logo_img", png(11), "photo_imgs[0]", png(12), "photo_imgs[1]", png(13)))).andReturn().getResponse().getStatus());
        assertEquals(1, count("select count(*) from media where model_type = 'center' and model_id = " + center + " and collection_name = 'logo_img'"));
        assertEquals(2, count("select count(*) from media where model_type = 'center' and model_id = " + center + " and collection_name = 'photo_imgs'"));
        String key = jdbc.sql("select concat(id, '/', file_name) from media where model_type = 'center' and model_id = :c and collection_name = 'logo_img'").param("c", center).query(String.class).single();
        assertTrue(storage.exists(key));
        // PHP 는 빠진 칸을 null 로 맞춘다: 사진을 하나도 보내지 않으면 로고와 사진이 모두 비워진다
        assertEquals(200, mvc.perform(patch(f, Map.of())).andReturn().getResponse().getStatus());
        assertEquals(0, count("select count(*) from media where model_type = 'center' and model_id = " + center));
        assertTrue(!storage.exists(key), "지운 사진의 파일도 커밋 뒤에 지운다");
    }

    @Test
    void unusableCenterCannotSaveButCanStillBeRead() throws Exception {
        jdbc.sql("update center_subscriptions set is_exempt = 0, status = 'PENDING' where center_id = :c").param("c", center).update();
        var res = mvc.perform(patch(base(), Map.of())).andReturn().getResponse();
        assertEquals(403, res.getStatus());
        assertTrue(res.getContentAsString(StandardCharsets.UTF_8).contains("이용요금을 결제한 뒤 이용하실 수 있습니다."));
        var read = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/owner/center").header("Authorization", "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/"))
                .header("X-Real-IP", "10.7.7." + IP.getAndIncrement())).andReturn().getResponse();
        assertEquals(200, read.getStatus(), "이용요금 화면이 읽는 GET 은 열려 있다");
    }
}
