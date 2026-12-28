package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** 트레이너 가입의 성별: 선택이고, 수집·이용(gender_collect)과 공개(gender_public)에 모두 동의해야 저장한다 (PHP Trainer\AuthController::signUp 과 같게) */
@SpringBootTest
@AutoConfigureMockMvc
class TrainerSignUpGenderTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    static final AtomicInteger seq = new AtomicInteger(1);
    static final AtomicInteger ip = new AtomicInteger(1);

    @AfterEach
    void clean() {
        jdbc.sql("delete from consent_records where account_type = 'trainer' and account_id in (select id from trainers where contact like '0108888%')").update();
        jdbc.sql("delete from trainer_profiles where trainer_id in (select id from trainers where contact like '0108888%')").update();
        jdbc.sql("delete from trainers where contact like '0108888%'").update();
        jdbc.sql("delete from contact_verifications where contact like '0108888%'").update();
    }

    /** gender: JSON 조각 (예: "\"gender\":\"MALE\","), agrees: agrees 안의 JSON 조각 */
    String signUp(String gender, String extraAgrees, int expected) throws Exception {
        String contact = "0108888" + String.format("%04d", seq.getAndIncrement());
        String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values (:c, 'trainer', '1', :n, :n, :n)").param("c", contact).param("n", now).update();
        String body = "{\"name\":\"김트레\"," + gender + "\"contact\":\"" + contact + "\",\"agrees\":{\"terms\":1,\"privacy\":1,\"profile\":1" + extraAgrees + "}}";
        mvc.perform(post("/api/trainer/sign-up").contentType("application/json").content(body.getBytes(StandardCharsets.UTF_8)).header("X-Real-IP", "10.7.7." + ip.getAndIncrement()))
                .andExpect(status().is(expected));
        return contact;
    }

    String stored(String contact) {
        return jdbc.sql("select ifnull(gender, 'null') from trainers where contact = :c").param("c", contact).query(String.class).list().stream().findFirst().orElse("(가입 안 됨)");
    }

    long genderConsents(String contact) {
        return jdbc.sql("select count(*) from consent_records where account_type = 'trainer' and document = 'TRAINER_GENDER' and account_id = (select id from trainers where contact = :c)").param("c", contact).query(Long.class).single();
    }

    static final String BOTH = ",\"gender_collect\":1,\"gender_public\":1";

    @Test
    void storesOnlyWithBothConsents() throws Exception {
        String ok = signUp("\"gender\":\"MALE\",", BOTH, 200);
        assertEquals("MALE", stored(ok));
        assertEquals(1, genderConsents(ok));
        for (String partial : new String[] {",\"gender_collect\":1", ",\"gender_public\":1", ",\"gender_collect\":1,\"gender_public\":0", ",\"gender_collect\":0,\"gender_public\":1", "", ",\"gender_collect\":1,\"gender_public\":\"no\""}) {
            String c = signUp("\"gender\":\"FEMALE\",", partial, 200);
            assertEquals("null", String.valueOf(stored(c)), partial);
            assertEquals(0, genderConsents(c), partial);
        }
    }

    @Test
    void genderIsOptional() throws Exception {
        for (String none : new String[] {"", "\"gender\":null,", "\"gender\":\"\","}) {
            String c = signUp(none, BOTH, 200);
            assertEquals("null", String.valueOf(stored(c)), none);
            assertEquals(0, genderConsents(c), none);   // 값이 없으면 동의 기록도 남기지 않는다
        }
    }

    @Test
    void invalidGenderIsRejectedEvenWithoutConsent() throws Exception {
        signUp("\"gender\":\"X\",", BOTH, 422);
        signUp("\"gender\":\"X\",", "", 422);
        signUp("\"gender\":[\"MALE\"],", BOTH, 422);
    }

    /** PHP 의 $request->boolean (FILTER_VALIDATE_BOOLEAN) 은 대소문자를 가리지 않고 1, true, on, yes 를 참으로 본다 */
    @Test
    void consentFlagsAreReadLikeLaravelBoolean() throws Exception {
        for (String yes : new String[] {"true", "\"true\"", "\"TRUE\"", "\"On\"", "\"YES\"", "\"1\"", "1", "1.0"}) {
            String c = signUp("\"gender\":\"MALE\",", ",\"gender_collect\":" + yes + ",\"gender_public\":" + yes, 200);
            assertEquals("MALE", stored(c), yes);
        }
        for (String no : new String[] {"false", "\"false\"", "\"off\"", "\"no\"", "0", "\"\"", "\"abc\"", "2", "[1]"}) {
            String c = signUp("\"gender\":\"MALE\",", ",\"gender_collect\":" + no + ",\"gender_public\":" + no, 200);
            assertEquals("null", String.valueOf(stored(c)), no);
        }
    }
}
