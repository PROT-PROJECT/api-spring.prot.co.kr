package kr.co.prot.api.consent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;

/** 내 약관·동의 관리: 로그인한 계정의 동의 기록만, 최근 것부터 (PHP Api\ConsentRecordController) */
@SpringBootTest
@AutoConfigureMockMvc
class ConsentRecordControllerTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    long user, otherUser, trainer, owner, center;
    final String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');

    long insert(String sql, Map<String, Object> p) {
        var k = new GeneratedKeyHolder();
        var s = jdbc.sql(sql);
        for (var e : p.entrySet()) s = s.param(e.getKey(), e.getValue());
        s.update(k);
        return k.getKey().longValue();
    }

    void consent(String type, long id, String doc, String version, Long centerId, String agreed, String withdrawn) {
        jdbc.sql("insert into consent_records (account_type, account_id, document, version, center_id, agreed_at, withdrawn_at, created_at, updated_at) values (:t, :i, :d, :v, :c, :a, :w, :n, :n)")
                .param("t", type).param("i", id).param("d", doc).param("v", version).param("c", centerId, java.sql.Types.BIGINT).param("a", agreed).param("w", withdrawn, java.sql.Types.VARCHAR).param("n", now).update();
    }

    @BeforeEach
    void fixture() {
        String u = String.format("%08d", System.nanoTime() % 100000000L);
        user = insert("insert into users (name, contact, created_at, updated_at) values ('회원', :c, :n, :n)", Map.of("c", "0109" + u.substring(0, 7), "n", now));
        otherUser = insert("insert into users (name, contact, created_at, updated_at) values ('다른회원', :c, :n, :n)", Map.of("c", "0108" + u.substring(0, 7), "n", now));
        trainer = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('트레이너', 'MALE', :c, :t, :n, :n)", Map.of("c", u.substring(3), "t", "0107" + u.substring(0, 7), "n", now));
        // 회원과 트레이너 id 가 우연히 같으면 아래 "같은 id 의 트레이너 기록" 이 트레이너 본인 기록으로도 잡혀 시험이 흔들린다. 다르게 될 때까지 다시 만든다
        while (trainer == user) {
            jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
            trainer = insert("insert into trainers (name, gender, trainer_code, contact, created_at, updated_at) values ('트레이너', 'MALE', :c, :t, :n, :n)", Map.of("c", u.substring(3), "t", "0107" + u.substring(0, 7), "n", now));
        }
        owner = insert("insert into owners (name, contact, email, password, created_at, updated_at) values ('대표', :c, :e, 'x', :n, :n)", Map.of("c", "0106" + u.substring(0, 7), "e", u + "@t.kr", "n", now));
        center = insert("insert into centers (owner_id, name, code, business_number, address, created_at, updated_at) values (:o, '동의점', :c, :b, '서울', :n, :n)", Map.of("o", owner, "c", u.substring(3), "b", "cc" + u, "n", now));
        consent("user", user, "USER_TERMS", null, null, "2026-12-01 09:00:00", null);
        consent("user", user, "CENTER_THIRD_PARTY", "2027-01-06", center, "2027-01-02 09:00:00", null);
        consent("user", user, "MARKETING", "2027-01-06", null, "2027-01-03 09:00:00", "2027-01-04 09:00:00");
        consent("user", user, "PT_CANCEL_RULE", "2027-01-06", null, "2026-11-20 09:00:00", null);
        consent("user", user, "PT_HEALTH", "2027-01-06", null, "2026-11-10 09:00:00", null);
        consent("user", user, "OLD_DOC", "1", null, "2025-01-01 00:00:00", null);
        consent("user", otherUser, "USER_TERMS", "2027-01-06", null, "2027-01-05 09:00:00", null);
        consent("trainer", trainer, "TRAINER_TERMS", "2027-01-06", null, "2027-01-02 09:00:00", null);
        consent("trainer", user, "TRAINER_GENDER", "2027-01-06", null, "2027-01-09 09:00:00", null);   // 같은 id 의 트레이너 계정 기록은 회원에게 안 보인다
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from consent_records where account_id in (:a, :b, :c)").param("a", user).param("b", otherUser).param("c", trainer).update();
        jdbc.sql("delete from centers where id = :c").param("c", center).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
        jdbc.sql("delete from trainers where id = :t").param("t", trainer).update();
        jdbc.sql("delete from users where id in (:a, :b)").param("a", user).param("b", otherUser).update();
    }

    String bearer(AccountType type, long id) {
        return "Bearer " + jwt.issue(type, id, "http://x/");
    }

    @Test
    void userSeesOnlyOwnRecordsNewestFirst() throws Exception {
        mvc.perform(get("/api/consent-records").header("Authorization", bearer(AccountType.USER, user)).header("X-Real-IP", "10.9.7.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(6))
                .andExpect(jsonPath("$.data[0].document").value("MARKETING"))
                .andExpect(jsonPath("$.data[0].label").value("선택 마케팅 정보 수신"))
                .andExpect(jsonPath("$.data[0].version").value("2027-01-06"))
                .andExpect(jsonPath("$.data[0].center_name").doesNotExist())
                .andExpect(jsonPath("$.data[0].agreed_at").value("2027-01-03 09:00:00"))
                .andExpect(jsonPath("$.data[0].withdrawn_at").value("2027-01-04 09:00:00"))
                .andExpect(jsonPath("$.data[1].document").value("CENTER_THIRD_PARTY"))
                .andExpect(jsonPath("$.data[1].center_name").value("동의점"))
                .andExpect(jsonPath("$.data[1].withdrawn_at").doesNotExist())
                .andExpect(jsonPath("$.data[2].document").value("USER_TERMS"))
                .andExpect(jsonPath("$.data[2].version").doesNotExist())
                .andExpect(jsonPath("$.data[3].document").value("PT_CANCEL_RULE"))
                .andExpect(jsonPath("$.data[3].label").value("PT 이용권 취소 규정 변경"))
                .andExpect(jsonPath("$.data[4].document").value("PT_HEALTH"))
                .andExpect(jsonPath("$.data[4].label").value("PT 건강정보 수집·이용"))
                .andExpect(jsonPath("$.data[5].document").value("OLD_DOC"))
                .andExpect(jsonPath("$.data[5].label").doesNotExist());
    }

    @Test
    void trainerSeesOnlyOwnRecords() throws Exception {
        mvc.perform(get("/api/trainer/consent-records").header("Authorization", bearer(AccountType.TRAINER, trainer)).header("X-Real-IP", "10.9.7.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].document").value("TRAINER_TERMS"))
                .andExpect(jsonPath("$.data[0].label").value("트레이너 서비스 이용약관"));
    }

    @Test
    void otherAccountTypesAreRejected() throws Exception {
        mvc.perform(get("/api/consent-records").header("X-Real-IP", "10.9.7.1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/consent-records").header("Authorization", bearer(AccountType.TRAINER, trainer)).header("X-Real-IP", "10.9.7.1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/trainer/consent-records").header("Authorization", bearer(AccountType.USER, user)).header("X-Real-IP", "10.9.7.1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/trainer/consent-records").header("Authorization", bearer(AccountType.OWNER, owner)).header("X-Real-IP", "10.9.7.1")).andExpect(status().isUnauthorized());
    }
}
