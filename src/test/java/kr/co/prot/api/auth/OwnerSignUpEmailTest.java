package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** 대표 가입의 이메일은 선택이다. 없으면 null 로 저장해 여러 명이 가입할 수 있다 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerSignUpEmailTest {

    @Autowired MockMvc mvc;
    @Autowired JwtIssuer jwt;
    @Autowired JdbcClient jdbc;
    @MockitoBean BusinessNumberChecker checker;
    static final AtomicInteger seq = new AtomicInteger(1);

    @AfterEach
    void clean() {
        String mine = "select id from owners where contact like '0107777%'";
        jdbc.sql("update owners set center_id = null where contact like '0107777%'").update();
        for (String t : new String[] {"center_hours", "center_subscriptions"}) {
            jdbc.sql("delete from " + t + " where center_id in (select id from centers where owner_id in (" + mine + "))").update();
        }
        jdbc.sql("delete from centers where owner_id in (" + mine + ")").update();
        jdbc.sql("delete from consent_records where account_type = 'owner' and account_id in (" + mine + ")").update();
        jdbc.sql("delete from owners where contact like '0107777%'").update();
        jdbc.sql("delete from contact_verifications where contact like '0107777%'").update();
    }

    /** email: JSON 조각 (예: "\"email\":\"a@b.kr\",") */
    MockHttpServletResponse signUp(String email) throws Exception {
        when(checker.rejectedMessage(any())).thenReturn(null);
        int n = seq.getAndIncrement();
        String contact = "0107777" + String.format("%04d", n);
        // 서버는 서울 시각으로 읽는다 (CI 의 MySQL 은 UTC)
        String now = LocalDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).toString().replace('T', ' ');
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values (:c, 'owner', '1', :n, :n, :n)").param("c", contact).param("n", now).update();
        String body = "{\"center_name\":\"시험점\",\"business_number\":\"1111111111\",\"address\":\"서울 " + n + "\",\"name\":\"대표\",\"opened_on\":\"2020-03-02\",\"contact\":\"" + contact + "\"," + email
                + "\"password\":\"Test1234!\",\"password_confirmation\":\"Test1234!\",\"agrees\":{\"terms\":1,\"privacy\":1}}";
        return mvc.perform(post("/api/owner/sign-up").contentType("application/json").content(body.getBytes(StandardCharsets.UTF_8)).header("X-Real-IP", "10.7.8." + n))
                .andReturn().getResponse();
    }

    @Test
    void emailIsOptional() throws Exception {
        for (String none : new String[] {"", "\"email\":\"\",", "\"email\":null,"}) {
            MockHttpServletResponse r = signUp(none);
            assertEquals(200, r.getStatus(), r.getContentAsString(StandardCharsets.UTF_8));
        }
        assertEquals(3, jdbc.sql("select count(*) from owners where contact like '0107777%' and email is null").query(Long.class).single());
    }

    @Test
    void duplicateEmailIsStillRejected() throws Exception {
        assertEquals(200, signUp("\"email\":\"dup@signup-test.kr\",").getStatus());
        assertEquals(403, signUp("\"email\":\"dup@signup-test.kr\",").getStatus());
    }

    @Test
    void signUpRecordsOwnerTermsAndAnOlderAgreementIsAskedAgain() throws Exception {
        assertEquals(200, signUp("").getStatus());
        long owner = jdbc.sql("select id from owners where contact like '0107777%' order by id desc limit 1").query(Long.class).single();
        String token = "Bearer " + jwt.issue(AccountType.OWNER, owner, "http://x/");
        String pending = "/api/owner/consent-records/pending";
        assertEquals("[]", data(mvc.perform(get(pending).header("Authorization", token)).andReturn().getResponse()));

        jdbc.sql("update consent_records set version = null where account_type = 'owner' and account_id = :o").param("o", owner).update();
        String asked = data(mvc.perform(get(pending).header("Authorization", token)).andReturn().getResponse());
        assertTrue(asked.contains("OWNER_TERMS"), asked);

        assertEquals("[]", data(mvc.perform(post("/api/owner/consent-records/reagree").header("Authorization", token)
                .contentType("application/json").content("{\"documents\":[\"OWNER_TERMS\"]}")).andReturn().getResponse()));
    }

    @Test
    void rejectsWhenRegistrationDoesNotMatch() throws Exception {
        when(checker.mismatchMessage(any(), any(), any())).thenReturn(BusinessNumberChecker.MISMATCH);
        MockHttpServletResponse r = signUp("");
        assertEquals(403, r.getStatus(), r.getContentAsString(StandardCharsets.UTF_8));
        assertTrue(r.getContentAsString(StandardCharsets.UTF_8).contains(BusinessNumberChecker.MISMATCH));
        assertEquals(0, jdbc.sql("select count(*) from owners where contact like '0107777%'").query(Long.class).single());
    }

    static String data(MockHttpServletResponse r) throws Exception {
        String body = r.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, r.getStatus(), body);
        return body.replaceFirst("^\\{\"success\":true,\"data\":", "").replaceFirst(",\"message\":.*$", "");
    }
}
