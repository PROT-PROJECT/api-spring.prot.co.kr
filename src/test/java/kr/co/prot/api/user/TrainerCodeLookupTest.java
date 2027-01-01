package kr.co.prot.api.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** 회원이 코드를 등록하기 전에 코드 주인을 확인한다: 트레이너 개인 코드, 헬스장 코드, 없는 코드 */
@SpringBootTest
@AutoConfigureMockMvc
class TrainerCodeLookupTest {

    static final String TAG = "code-lookup-test";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, otherCenter, user, centerUser, trainer, awayTrainer;
    String centerCode, otherCenterCode, trainerCode, awayCode;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    String unique(String table, String column, String prefix) {
        String code;
        do {
            code = prefix + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from " + table + " where " + column + " = :c").param("c", code).query(Long.class).single() > 0);
        return code;
    }

    @BeforeEach
    void seed() {
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '01000008811', '" + TAG + "@x.kr', 'x')");
        centerCode = unique("centers", "code", "V");
        center = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '조회 센터', '" + centerCode + "', '9999999881', '서울')");
        otherCenterCode = unique("centers", "code", "W");
        otherCenter = insert("insert into centers (owner_id, name, code, business_number, address) values (" + owner + ", '다른 센터', '" + otherCenterCode + "', '9999999882', '서울')");
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status) values (:c, :k, 1, 'PENDING')").param("c", center).param("k", TAG + System.nanoTime()).update();
        user = insert("insert into users (name, contact, center_id, created_at, updated_at) values ('" + TAG + "', '01099880991', " + center + ", '" + now + "', '" + now + "')");
        centerUser = insert("insert into center_users (center_id, user_id, name, contact, joined_on, linked_at) values (" + center + ", " + user + ", '회원', '01099880991', '2026-01-01', '" + now + "')");
        trainerCode = unique("trainers", "trainer_code", "T");
        trainer = insert("insert into trainers (name, contact, trainer_code) values ('조회 트레이너', '01000008812', '" + trainerCode + "')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", center).param("t", trainer).update();
        awayCode = unique("trainers", "trainer_code", "Y");
        awayTrainer = insert("insert into trainers (name, contact, trainer_code) values ('다른 센터 트레이너', '01000008813', '" + awayCode + "')");
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on) values (:c, :t, 'ACTIVE', '2026-01-01')").param("c", otherCenter).param("t", awayTrainer).update();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from trainer_users where center_user_id = :cu").param("cu", centerUser).update();
        jdbc.sql("delete from center_trainers where trainer_id in (:t)").param("t", List.of(trainer, awayTrainer)).update();
        jdbc.sql("delete from trainers where id in (:t)").param("t", List.of(trainer, awayTrainer)).update();
        jdbc.sql("delete from center_users where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from users where id = :u").param("u", user).update();
        jdbc.sql("delete from centers where owner_id = :o").param("o", owner).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MockHttpServletResponse lookup(String code) throws Exception {
        return mvc.perform(get("/api/trainer-users/lookup" + (code == null ? "" : "?trainer_code=" + code)).header("X-Center-Id", center).header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/"))
                .header("X-Real-IP", "10.9.4." + IP.getAndIncrement())).andReturn().getResponse();
    }

    MockHttpServletResponse register(String code) throws Exception {
        return mvc.perform(post("/api/trainer-users").contentType("application/json").content("{\"trainer_code\":\"" + code + "\"}").header("X-Center-Id", center)
                .header("Authorization", "Bearer " + jwt.issue(AccountType.USER, user, "http://x/")).header("X-Real-IP", "10.9.4." + IP.getAndIncrement())).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void aTrainerCodeShowsTheTrainerAndWhetherTheMemberIsAlreadyRegistered() throws Exception {
        MockHttpServletResponse r = lookup(trainerCode.toLowerCase());
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"kind\":\"TRAINER\"") && text(r).contains("조회 트레이너") && text(r).contains("\"registered\":false"), text(r));
        jdbc.sql("insert into trainer_users (trainer_id, center_user_id, source, created_at, updated_at) values (:t, :cu, 'CODE', :n, :n)").param("t", trainer).param("cu", centerUser).param("n", now).update();
        r = lookup(trainerCode);
        assertTrue(text(r).contains("\"registered\":true"), text(r));
        // 확인만 하고 등록하지는 않는다
        jdbc.sql("delete from trainer_users where center_user_id = :cu").param("cu", centerUser).update();
        lookup(trainerCode);
        assertEquals(0, jdbc.sql("select count(*) from trainer_users where center_user_id = :cu").param("cu", centerUser).query(Long.class).single());
    }

    @Test
    void aCenterCodeIsToldApartFromAPersonalCode() throws Exception {
        MockHttpServletResponse r = lookup(centerCode);
        assertEquals(200, r.getStatus(), text(r));
        assertTrue(text(r).contains("\"kind\":\"CENTER\"") && text(r).contains("조회 센터"), text(r));
        assertFalse(text(r).contains("\"trainer\""), text(r));
    }

    @Test
    void anotherCentersCodeIsRefusedLikeAnUnknownCode() throws Exception {
        MockHttpServletResponse other = lookup(otherCenterCode);
        MockHttpServletResponse unknown = lookup("ZZZZ9");
        assertEquals(403, other.getStatus(), text(other));
        assertEquals(text(unknown), text(other));
        assertFalse(text(other).contains("다른 센터"), text(other));
    }

    @Test
    void unknownCodesAndTrainersOfOtherCentersAreRefused() throws Exception {
        MockHttpServletResponse r = lookup("ZZZZ9");
        assertEquals(403, r.getStatus(), text(r));
        assertTrue(text(r).contains("트레이너 코드를 다시 확인해주세요."), text(r));
        // 다른 헬스장 트레이너 코드도 없는 코드와 같은 응답이다
        MockHttpServletResponse away = lookup(awayCode);
        assertEquals(403, away.getStatus(), text(away));
        assertEquals(text(r), text(away));
        assertFalse(text(away).contains("다른 센터 트레이너"), text(away));
    }

    @Test
    void tryingCodesOneAfterAnotherIsStopped() throws Exception {
        int refused = 0;
        for (int i = 0; i < 25; i++) {
            MockHttpServletResponse r = lookup("ZZZ" + String.format("%02d", i));
            if (text(r).contains("잠시 후 다시 시도해주세요.")) {
                refused++;
            }
        }
        assertTrue(refused >= 4, "1분에 20번을 넘으면 막힌다: " + refused);
    }

    @Test
    void registeringAnswersLikeTheLookupAndSharesItsLimit() throws Exception {
        MockHttpServletResponse unknown = register("ZZZZ9");
        MockHttpServletResponse away = register(awayCode);
        assertEquals(403, away.getStatus(), text(away));
        assertEquals(text(unknown), text(away));
        // 우리 헬스장 트레이너가 활동 중이 아닌 것은 알려 준다
        jdbc.sql("update center_trainers set status = 'ON_LEAVE' where center_id = :c and trainer_id = :t").param("c", center).param("t", trainer).update();
        MockHttpServletResponse onLeave = register(trainerCode);
        assertTrue(text(onLeave).contains("이 헬스장에서 활동 중인 트레이너가 아닙니다."), text(onLeave));
        // 확인과 등록은 1분 20번을 나눠 쓴다
        for (int i = 0; i < 17; i++) {
            lookup("ZZZ" + String.format("%02d", i));
        }
        MockHttpServletResponse stopped = register("ZZZZ9");
        assertTrue(text(stopped).contains("잠시 후 다시 시도해주세요."), text(stopped));
    }

    @Test
    void theCodeMustBeFiveCharacters() throws Exception {
        assertEquals(422, lookup(null).getStatus());
        assertEquals(422, lookup("ABC").getStatus());
        assertEquals(422, lookup("ABCDEFG").getStatus());
    }
}
