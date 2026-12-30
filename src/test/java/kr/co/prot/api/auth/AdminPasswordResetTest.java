package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.co.prot.api.common.Mailer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 관리자 비밀번호 찾기 (PHP AdminPasswordResetTest 와 같은 흐름 + 한도, 만료, 계정이 있는지 새지 않음). 메일은 가짜 Mailer 가 받는다 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AdminPasswordResetTest.FakeMail.class)
class AdminPasswordResetTest {

    static final LinkedBlockingQueue<String[]> SENT = new LinkedBlockingQueue<>();

    /** 느린 SMTP 흉내: holdFor 로 간 첫 메일은 풀어 줄 때까지 붙들린다 */
    static volatile String holdFor;
    static final java.util.concurrent.CountDownLatch RELEASE = new java.util.concurrent.CountDownLatch(1);
    static final java.util.concurrent.atomic.AtomicBoolean HELD = new java.util.concurrent.atomic.AtomicBoolean();

    @TestConfiguration
    static class FakeMail {
        @Bean
        @Primary
        Mailer fakeMailer() {
            return (to, subject, html) -> {
                if (to.equals(holdFor) && HELD.compareAndSet(false, true)) {
                    try {
                        RELEASE.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                SENT.add(new String[] {to, subject, html});
            };
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    String tag;
    String email;
    long adminId;
    /** JVM 안에서 겹치지 않는 IP 번호 (IP 한도의 횟수는 시험끼리 이어진다) */
    static final java.util.concurrent.atomic.AtomicInteger IP_SEQ = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach
    void fixture() {
        SENT.clear();
        holdFor = null;
        HELD.set(false);
        tag = String.format("%08d", System.nanoTime() % 100000000L);
        email = "reset" + tag + "@t.kr";
        jdbc.sql("insert into admins (email, password, name, role, created_at, updated_at) values (:e, :p, '리셋', 'GENERAL', now(), now())")
                .param("e", email).param("p", "$2y$" + new BCryptPasswordEncoder(4).encode("Oldpass12!").substring(4)).update();
        adminId = jdbc.sql("select id from admins where email = :e").param("e", email).query(Long.class).single();
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from admins where id = :id").param("id", adminId).update();
    }

    /** 요청마다 다른 IP (IP 한도에 걸리지 않게). 한도를 시험할 때만 같은 IP 를 쓴다 */
    String freshIp() {
        int n = IP_SEQ.incrementAndGet();
        return "10.77." + (n / 250) + "." + (n % 250 + 1);
    }

    ResultActions code(String mail, String ip) throws Exception {
        return mvc.perform(post("/api/admin/password-reset/code").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", ip).content("{\"email\":\"" + mail + "\"}"));
    }

    ResultActions reset(String mail, String code, String ip) throws Exception {
        return mvc.perform(post("/api/admin/password-reset").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", ip)
                .content("{\"email\":\"" + mail + "\",\"code\":\"" + code + "\",\"password\":\"Newpass12!\",\"password_confirmation\":\"Newpass12!\"}"));
    }

    /** 이 시험의 관리자에게 간 다음 메일 (앞선 시험이 남긴 메일은 건너뛴다) */
    String[] mail() throws Exception {
        for (long end = System.currentTimeMillis() + 5000; System.currentTimeMillis() < end; ) {
            String[] m = SENT.poll(200, TimeUnit.MILLISECONDS);
            if (m != null && m[0].equals(email)) {
                return m;
            }
        }
        throw new AssertionError("메일이 오지 않았다");
    }

    static String codeOf(String[] mail) {
        Matcher m = Pattern.compile("^인증번호: (\\d{6})$").matcher(mail[2]);
        assertTrue(m.matches(), "본문 모양: " + mail[2].replaceAll("\\d", "#"));
        return m.group(1);
    }

    String wrongOf(String code) {
        return "000000".equals(code) ? "111111" : "000000";
    }

    @Test
    void codeByMailChangesPasswordAndCodeWorksOnce() throws Exception {
        code(email, freshIp()).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.data").doesNotExist());
        String[] m = mail();
        assertEquals(email, m[0]);
        assertTrue(m[1].endsWith("인증번호 안내"), m[1]);
        String code = codeOf(m);
        reset(email, wrongOf(code), freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("인증번호가 맞지 않거나 만료됐습니다."));
        reset(email.toUpperCase(), code, freshIp()).andExpect(status().isOk());   // 이메일은 소문자로 본다
        String stored = jdbc.sql("select password from admins where id = :id").param("id", adminId).query(String.class).single();
        assertTrue(stored.startsWith("$2y$") && new BCryptPasswordEncoder().matches("Newpass12!", stored));
        assertNotNull(jdbc.sql("select password_changed_at from admins where id = :id").param("id", adminId).query(java.time.LocalDateTime.class).single());
        reset(email, code, freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("인증번호가 맞지 않거나 만료됐습니다."));   // 한 번만
    }

    @Test
    void unknownOrDeletedEmailGetsTheSameAnswerAndNoMail() throws Exception {
        String ghost = "ghost" + tag + "@t.kr";
        code(ghost, freshIp()).andExpect(status().isOk()).andExpect(jsonPath("$.message").value("성공적으로 처리되었습니다."));
        jdbc.sql("update admins set deleted_at = now() where id = :id").param("id", adminId).update();
        code(email, freshIp()).andExpect(status().isOk()).andExpect(jsonPath("$.message").value("성공적으로 처리되었습니다."));
        Thread.sleep(700);
        assertTrue(SENT.stream().noneMatch(m -> m[0].equals(email) || m[0].equals(ghost)), "없는 이메일, 지운 관리자에게는 메일이 가지 않는다");
        reset(ghost, "123456", freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("인증번호가 맞지 않거나 만료됐습니다."));
    }

    @Test
    void newCodeReplacesTheOldOne() throws Exception {
        code(email, freshIp()).andExpect(status().isOk());
        String first = codeOf(mail());
        code(email, freshIp()).andExpect(status().isOk());
        String second = codeOf(mail());
        if (!first.equals(second)) {
            reset(email, first, freshIp()).andExpect(status().isForbidden());
        }
        reset(email, second, freshIp()).andExpect(status().isOk());
    }

    @Test
    void aSlowMailDoesNotDelayTheNextCodeOrKeepTheOldOneAlive() throws Exception {
        holdFor = email;
        try {
            long t0 = System.currentTimeMillis();
            code(email, freshIp()).andExpect(status().isOk());   // 이 메일은 붙들린다. 응답은 메일 발송을 기다리지 않는다
            assertTrue(System.currentTimeMillis() - t0 < 5000, "응답이 메일 발송에 묶임");
            code(email, freshIp()).andExpect(status().isOk());   // 두 번째 번호는 응답 전에 이미 첫 번호를 바꿨고, 두 번째 메일은 첫 메일을 기다리지 않고 나간다
            String second = codeOf(mail());
            RELEASE.countDown();
            String first = codeOf(mail());
            if (!first.equals(second)) {
                reset(email, first, freshIp()).andExpect(status().isForbidden());
            }
            reset(email, second, freshIp()).andExpect(status().isOk());
        } finally {
            RELEASE.countDown();
        }
    }

    @Test
    void fiveWrongTriesLockEvenTheRightCodeAndTheCountSurvivesANewCode() throws Exception {
        code(email, freshIp()).andExpect(status().isOk());
        String code = codeOf(mail());
        for (int i = 0; i < 4; i++) {
            reset(email, wrongOf(code), freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("인증번호가 맞지 않거나 만료됐습니다."));
        }
        code(email, freshIp()).andExpect(status().isOk());   // 새 번호를 받아도 틀린 횟수는 이어진다
        String fresh = codeOf(mail());
        reset(email, wrongOf(fresh), freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("인증번호가 맞지 않거나 만료됐습니다."));   // 5번째
        reset(email, fresh, freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("요청이 많습니다. 1시간 뒤 다시 시도해주세요."));
    }

    @Test
    void sixthCodeRequestForOneEmailInAnHourIsRefused() throws Exception {
        for (int i = 0; i < 5; i++) {
            code(email, freshIp()).andExpect(status().isOk());
        }
        code(email, freshIp()).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("요청이 많습니다. 1시간 뒤 다시 시도해주세요."));
    }

    @Test
    void ipLimitsAreCountedSeparatelyAndShowAMessage() throws Exception {
        String ip = freshIp();
        String blocked = "요청이 너무 많습니다. 잠시 후 다시 시도해주세요.";
        for (int i = 0; i < 5; i++) {
            code("n" + i + tag + "@t.kr", ip).andExpect(status().isOk());
        }
        code("n6" + tag + "@t.kr", ip).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(blocked)).andExpect(jsonPath("$.status_code").value(403));
        for (int i = 0; i < 5; i++) {
            reset("n" + tag + "@t.kr", "123456", ip).andExpect(status().isForbidden());
        }
        // 발급 요청은 재설정 한도를 쓰지 않는다 (10번까지). 틀린 횟수 한도(5번)와 문구로 구별한다
        for (int i = 0; i < 5; i++) {
            reset("m" + tag + "@t.kr", "123456", ip).andExpect(jsonPath("$.message").value(AdminPasswordResetController.WRONG_CODE));
        }
        reset("m" + tag + "@t.kr", "123456", ip).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(blocked));
    }

    @Test
    void validationMessages() throws Exception {
        String ip = freshIp();
        mvc.perform(post("/api/admin/password-reset/code").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", ip).content("{}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.errors.email[0]").value("이메일을 입력해주세요."));
        mvc.perform(post("/api/admin/password-reset").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", ip)
                        .content("{\"email\":\"" + email + "\",\"code\":\"12345\",\"password\":\"abc\",\"password_confirmation\":\"x\"}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.errors.code[0]").exists()).andExpect(jsonPath("$.errors.password.length()").value(2));
    }
}
