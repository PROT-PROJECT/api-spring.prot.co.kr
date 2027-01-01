package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import kr.co.prot.api.common.LaravelCrypt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 관리자 2단계 인증 로그인 (등록은 PHP 에만 있다) */
@SpringBootTest(properties = "APP_KEY=0123456789abcdef0123456789abcdef")
@AutoConfigureMockMvc
class AdminTwoFactorTest {

    static final String SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    static final String PASSWORD = "Admin!2345";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired LaravelCrypt crypt;

    final String email = "totp" + System.nanoTime() + "@example.com";

    @AfterEach
    void clean() {
        jdbc.sql("delete from admins where email = :e").param("e", email).update();
    }

    @Test
    void standardVectors() {
        assertEquals("287082", Totp.code(SECRET, 59 / 30));
        assertEquals("081804", Totp.code(SECRET, 1111111109L / 30));
        assertEquals("005924", Totp.code(SECRET, 1234567890L / 30));
    }

    @Test
    void enrolledAdminNeedsAFreshCodeAndLocksAfterTenWrongOnes() throws Exception {
        jdbc.sql("insert into admins (email, password, name, role, totp_secret, totp_confirmed_at, created_at, updated_at) values (:e, :p, '코드', 'GENERAL', :s, now(), now(), now())")
                .param("e", email).param("p", new BCryptPasswordEncoder(4).encode(PASSWORD)).param("s", crypt.encryptString(SECRET)).update();

        login(null).andExpect(status().isOk()).andExpect(jsonPath("$.data.two_factor_required").value(true)).andExpect(jsonPath("$.data.token").doesNotExist());
        String code = Totp.code(SECRET, System.currentTimeMillis() / 30_000);
        login(code).andExpect(status().isOk()).andExpect(jsonPath("$.data.token").exists());
        login(code).andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.errors.code").exists());
        // 위의 재사용 1번 + 9번이면 계정의 10번을 다 쓴다. IP 를 바꾸고 비밀번호만 다시 보내도 이어진다
        for (int i = 0; i < 9; i++) {
            login(null).andExpect(status().isOk());
            login("abcdef").andExpect(status().isUnprocessableContent());
        }
        login(Totp.code(SECRET, System.currentTimeMillis() / 30_000 + 1)).andExpect(status().isForbidden());
    }

    int ip;

    private ResultActions login(String code) throws Exception {
        String body = "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"" + (code == null ? "" : ",\"code\":\"" + code + "\"") + "}";
        String remote = "10.9." + (ip / 200) + "." + (ip++ % 200 + 1);
        return mvc.perform(post("/api/admin/login").with(r -> {
            r.setRemoteAddr(remote);
            return r;
        }).contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
