package kr.co.prot.api.trainerapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;

/** 트레이너 소속 등록은 그 지점에 개인정보를 제공하는 데 동의해야 하고(agrees.third_party), 동의를 기록한다 (PHP Trainer\CenterTrainerController::store) */
@SpringBootTest
@AutoConfigureMockMvc
class TrainerJoinCenterConsentTest {

    static final String MSG = "헬스장에 개인정보를 제공하는 데 동의해주세요.";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long owner, center, trainer;
    String code, token;
    final String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (var e : p.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey().longValue();
    }

    @BeforeEach
    void fixture() {
        String u = "jc" + String.format("%08d", System.nanoTime() % 100000000L);
        code = ("Z" + u.substring(6)).toUpperCase();   // 5자
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('대표', :c, :e, 'x', :n, :n)", Map.of("c", "0108" + u.substring(2, 9), "e", u + "@t.kr", "n", now));
        center = insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (:o, '합류점', :c, :b, '서울', :n, :n)", Map.of("o", owner, "c", code, "b", u, "n", now));
        jdbc.sql("insert into center_subscriptions (center_id, customer_key, is_exempt, status, created_at, updated_at) values (:c, :k, 1, 'ACTIVE', :n, :n)").param("c", center).param("k", "ck" + u).param("n", now).update();
        trainer = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('트레이너', 'MALE', :c, :t, :n, :n)", Map.of("c", u.substring(5), "t", "0107" + u.substring(2, 9), "n", now));
        token = jwt.issue(AccountType.TRAINER, trainer, "http://x/");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from consent_records where account_type = 'trainer' and account_id = :t").param("t", trainer).update();
        jdbc.sql("delete from center_trainers where center_id = :c").param("c", center).update();
        jdbc.sql("delete from center_subscriptions where center_id = :c").param("c", center).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    MvcResult join(String agrees) throws Exception {
        String body = "{\"code\":\"" + code + "\"" + (agrees == null ? "" : ",\"agrees\":" + agrees) + "}";
        return mvc.perform(post("/api/trainer/center-trainers").contentType("application/json").content(body)
                .header("Authorization", "Bearer " + token).header("X-Real-IP", "10.9.8.1").header("X-Client-Platform", "IOS")).andReturn();
    }

    long members() {
        return jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t").param("c", center).param("t", trainer).query(Long.class).single();
    }

    long consents() {
        return jdbc.sql("select count(*) from consent_records where account_type = 'trainer' and account_id = :t and document = 'CENTER_THIRD_PARTY'").param("t", trainer).query(Long.class).single();
    }

    @Test
    void refusesWithoutAgreementAndLeavesNothing() throws Exception {
        for (String no : new String[] {null, "{}", "[]", "\"x\"", "{\"third_party\":false}", "{\"third_party\":0}", "{\"third_party\":\"no\"}", "{\"third_party\":\"\"}", "{\"third_party\":[1]}", "{\"terms\":true}"}) {
            MvcResult r = join(no);
            assertEquals(403, r.getResponse().getStatus(), String.valueOf(no));
            assertEquals(true, r.getResponse().getContentAsString().contains(MSG), String.valueOf(no));
            assertEquals(0, members(), String.valueOf(no));
            assertEquals(0, consents(), String.valueOf(no));
        }
    }

    @Test
    void agreementIsReadLikeLaravelBoolean() throws Exception {
        for (String yes : new String[] {"true", "\"true\"", "\"TRUE\"", "\"On\"", "\"YES\"", "\"1\"", "1"}) {
            clean();
            fixture();
            assertEquals(200, join("{\"third_party\":" + yes + "}").getResponse().getStatus(), yes);
            assertEquals(1, members(), yes);
            assertEquals(1, consents(), yes);
        }
    }

    @Test
    void recordsCenterVersionAndPlatform() throws Exception {
        join("{\"third_party\":true}");
        Map<String, Object> row = jdbc.sql("select * from consent_records where account_type = 'trainer' and account_id = :t").param("t", trainer).query().singleRow();
        assertEquals(center, ((Number) row.get("center_id")).longValue());
        assertEquals("2027-01-06", row.get("version"));
        assertEquals("IOS", row.get("platform"));
    }

    @Test
    void alreadyWorkingOrResignedIsAnsweredBeforeAgreement() throws Exception {
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (:c, :t, 'ACTIVE', curdate(), :n, :n)").param("c", center).param("t", trainer).param("n", now).update();
        assertEquals(true, join(null).getResponse().getContentAsString().contains("이미 근무 중인 헬스장입니다."));
        jdbc.sql("update center_trainers set status = 'RESIGNED' where center_id = :c and trainer_id = :t").param("c", center).param("t", trainer).update();
        assertEquals(true, join(null).getResponse().getContentAsString().contains("퇴사 처리된 헬스장입니다."));
        assertEquals(0, consents());
    }

    int withdraw(long centerId) throws Exception {
        return mvc.perform(post("/api/trainer/centers/" + centerId + "/withdraw-consent").header("Authorization", "Bearer " + token).header("X-Real-IP", "10.9.8.2"))
                .andReturn().getResponse().getStatus();
    }

    /** 지점 개인정보 제공 동의 철회는 그 지점 퇴사로 처리한다 (PHP Trainer\CenterTrainerController::withdrawConsent) */
    @Test
    void withdrawingResignsFromTheCenter() throws Exception {
        join("{\"third_party\":true}");
        assertEquals(403, withdraw(center + 100000));
        assertEquals(200, withdraw(center));
        assertEquals("RESIGNED", jdbc.sql("select status from center_trainers where center_id = :c and trainer_id = :t").param("c", center).param("t", trainer).query(String.class).single());
        assertEquals(1L, jdbc.sql("select count(*) from consent_records where account_type = 'trainer' and account_id = :t and center_id = :c and withdrawn_at is not null").param("t", trainer).param("c", center).query(Long.class).single());
        assertEquals(true, join("{\"third_party\":true}").getResponse().getContentAsString().contains("퇴사 처리된 헬스장입니다."));
    }

    @Test
    void withdrawalStaysOnTheMembershipWithoutAnyConsentRecord() throws Exception {
        jdbc.sql("insert into center_trainers (center_id, trainer_id, status, joined_on, created_at, updated_at) values (:c, :t, 'ACTIVE', curdate(), :n, :n)").param("c", center).param("t", trainer).param("n", now).update();
        assertEquals(200, withdraw(center));
        assertEquals(1L, jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status = 'RESIGNED' and consent_withdrawn_at is not null").param("c", center).param("t", trainer).query(Long.class).single());
    }
}
