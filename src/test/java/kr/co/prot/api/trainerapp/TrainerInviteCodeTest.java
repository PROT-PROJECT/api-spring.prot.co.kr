package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

/** 트레이너 초대 코드: 발급한 때부터 7일, 복사해도 늘지 않고, 새로 발급하면 이전 코드는 바로 만료. 스키마는 contract/ci/schema.sql */
@SpringBootTest
@AutoConfigureMockMvc
class TrainerInviteCodeTest {

    static final AtomicInteger IP = new AtomicInteger(1);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TAG = "iv-test";
    static final String EXPIRED = "초대 코드가 만료됐어요. 헬스장 대표에게 새 코드를 요청해 주세요.";
    static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 5000));

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    long owner;
    long center;
    String centerCode;

    static String code() {
        return "V" + String.format("%04d", SEQ.getAndIncrement() % 10000);
    }

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    long trainer() {
        return insert("insert into trainers (gender, name, trainer_code, created_at, updated_at) values ('M', '" + TAG + "', '" + code() + "', now(), now())");
    }

    @BeforeEach
    void seed() {
        clean();
        owner = insert("insert into owners (contact, email, name, password, created_at, updated_at) values ('0100000" + (int) (Math.random() * 9000 + 1000) + "', '" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', now(), now())");
        centerCode = code();
        center = insert("insert into centers (address, business_number, code, name, owner_id, created_at, updated_at) values ('주소', '1', '" + centerCode + "', '" + TAG + "', " + owner + ", now(), now())");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (" + center + ", '" + UUID.randomUUID() + "', 1, 'PENDING', now(), now())").update();
    }

    @AfterEach
    void clean() {
        String centers = " (select id from centers where name = '" + TAG + "')";
        jdbc.sql("delete from notifications where title = '" + TAG + "'").update();
        jdbc.sql("delete from consent_records where account_type = 'trainer' and account_id in (select id from trainers where name = '" + TAG + "')").update();
        jdbc.sql("delete from center_trainers where center_id in" + centers).update();
        jdbc.sql("delete from center_subscriptions where center_id in" + centers).update();
        jdbc.sql("delete from trainers where name = '" + TAG + "'").update();
        jdbc.sql("delete from centers where name = '" + TAG + "'").update();
        jdbc.sql("delete from owners where name = '" + TAG + "'").update();
    }

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, AccountType type, long id, String body) {
        b.header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.7.7." + IP.getAndIncrement()).header("X-Center-Id", center);
        return body == null ? b : b.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> call(MockHttpServletRequestBuilder b, int expected) throws Exception {
        var res = mvc.perform(b).andReturn().getResponse();
        String s = res.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(expected, res.getStatus(), s);
        return s.isEmpty() ? Map.of() : JSON.readValue(s, Map.class);
    }

    Map<String, Object> join(long trainer, String code, int expected) throws Exception {
        return call(as(post("/api/trainer/center-trainers"), AccountType.TRAINER, trainer, "{\"code\":\"" + code + "\",\"agrees\":{\"third_party\":1}}"), expected);
    }

    @SuppressWarnings("unchecked")
    String issue() throws Exception {
        return (String) ((Map<String, Object>) call(as(post("/api/owner/center/trainer-invite-code"), AccountType.OWNER, owner, null), 200).get("data")).get("code");
    }

    String expiry() {
        return jdbc.sql("select coalesce(trainer_invite_expires_at, 'none') from centers where id = :id").param("id", center).query(String.class).single();
    }

    // 코드를 확인한 뒤 저장하기 전에 새 코드가 발급되면 받지 않는다
    @Test
    void aCodeReplacedWhileJoiningIsRefused() throws Exception {
        long trainer = trainer();
        var joining = new java.util.concurrent.CompletableFuture<Map<String, Object>>();
        tx.executeWithoutResult(status -> {
            // 센터 줄을 잡은 채 코드를 바꾼다. 가입 요청은 바뀌기 전 코드를 읽고 줄 잠금에서 기다린다
            jdbc.sql("update centers set trainer_invite_code = :c, trainer_invite_expires_at = date_add(now(), interval 7 day) where id = :id").param("c", code()).param("id", center).update();
            new Thread(() -> {
                try {
                    joining.complete(join(trainer, centerCode, 403));
                } catch (Throwable e) {
                    joining.completeExceptionally(e);
                }
            }).start();
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(EXPIRED, joining.get(10, java.util.concurrent.TimeUnit.SECONDS).get("message"));
    }

    @Test
    void joiningWithOneCodeAfterAnotherIsStopped() throws Exception {
        long trainer = trainer();
        for (int i = 0; i < 20; i++) {
            join(trainer, "ZZZ" + String.format("%02d", i), 403);
        }
        assertEquals("잠시 후 다시 시도해주세요.", join(trainer, "ZZZ20", 403).get("message"));
    }

    @Test
    void reissueExpiresThePreviousCodeAndCopyingDoesNotExtend() throws Exception {
        String first = issue();
        String issuedExpiry = expiry();
        // 예전 화면의 복사 경로는 기간을 늘리지 않고, 새 코드가 발급된 뒤에는 거절한다
        call(as(post("/api/owner/center/trainer-invite"), AccountType.OWNER, owner, null), 403);
        assertEquals(issuedExpiry, expiry());

        String second = issue();
        assertNotEquals(first, second);
        // 대표 화면이 받는 센터 정보에 지금 코드와 만료 시각이 실린다
        @SuppressWarnings("unchecked")
        var shown = (Map<String, Object>) call(as(get("/api/owner/center"), AccountType.OWNER, owner, null), 200).get("data");
        assertEquals(second, shown.get("trainer_invite_code"));
        assertTrue(String.valueOf(shown.get("trainer_invite_expires_at")).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), String.valueOf(shown.get("trainer_invite_expires_at")));
        long trainer = trainer();
        assertEquals(EXPIRED, join(trainer, first, 403).get("message"));
        assertEquals(EXPIRED, join(trainer, centerCode, 403).get("message"));
        join(trainer, second, 200);

        // 만료 시각이 지나면 지금 코드도 받지 않는다
        jdbc.sql("update centers set trainer_invite_expires_at = date_sub(now(), interval 1 day) where id = " + center).update();
        assertEquals(EXPIRED, join(trainer(), second, 403).get("message"));
    }

    @Test
    void centerCodeStillWorksUntilAnInviteCodeIsIssued() throws Exception {
        join(trainer(), centerCode, 200);
        @SuppressWarnings("unchecked")
        var data = (Map<String, Object>) call(as(get("/api/owner/center"), AccountType.OWNER, owner, null), 200).get("data");
        assertEquals(List.of(true, false), List.of(data.containsKey("trainer_invite_code"), data.get("trainer_invite_code") != null));
    }
}
