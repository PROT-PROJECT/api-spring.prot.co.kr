package kr.co.prot.api.auth;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 대표 비밀번호 재설정의 비밀번호 규칙은 PHP preg_match 처럼 바이트로 본다. 규칙을 통과하면 다음 단계(휴대폰 인증 확인)에서 403, 못 통과하면 422 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerResetPasswordBytesTest {

    static final AtomicInteger IP = new AtomicInteger();
    @Autowired MockMvc mvc;

    ResultActions reset(String json) throws Exception {
        int n = IP.incrementAndGet();
        return mvc.perform(post("/api/owner/password-reset").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", "10.78." + n / 250 + "." + (n % 250 + 1)).content(json));
    }

    static String body(String pw) {
        String q = pw.replace("\n", "\\n");
        return "{\"code\":\"KS482\",\"contact\":\"01023456789\",\"password\":\"" + q + "\",\"password_confirmation\":\"" + q + "\"}";
    }

    @Test
    void koreanMixedPasswordsPassTheRule() throws Exception {
        reset(body("안녕Ab1!")).andExpect(status().isForbidden());
        reset(body("녕녕녕녕Ab1")).andExpect(status().isForbidden());
        reset(body("가나다1Aa")).andExpect(status().isForbidden());
        reset(body("Newpass12!\n")).andExpect(status().isForbidden());
    }

    @Test
    void tooManyBytesOrAnInnerNewlineFailTheRule() throws Exception {
        reset(body("가나다라마1Aa")).andExpect(status().isUnprocessableEntity());   // 한글 5자 = 15바이트, 모두 18바이트
        reset(body("Newpass\n12!")).andExpect(status().isUnprocessableEntity());
    }
}
