package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Properties;
import org.junit.jupiter.api.Test;

/** PHP preg_match 와 같게: 글자가 아니라 UTF-8 바이트로 세고(8~16), 0x85 바이트(예: '녕')도 `.` 이 받는다 */
class PasswordRuleTest {

    @Test
    void koreanMixedPasswordsPassLikePhp() {
        assertTrue(PasswordRule.matches("안녕Ab1!"));            // 10바이트
        assertTrue(PasswordRule.matches("녕녕녕녕Ab1"));         // 0x85 바이트가 섞여도
        assertFalse(PasswordRule.matches("가나다라마바1A"));     // 18 + 2 = 20 바이트 > 16
    }

    @Test
    void limitsAreInBytesNotCharacters() {
        assertFalse(PasswordRule.matches("가나다라마1Aa"), "한글 5자 = 15바이트 + 3 = 18 > 16");
        assertTrue(PasswordRule.matches("가나다1Aa"));          // 9 + 3 = 12 바이트
        assertFalse(PasswordRule.matches("Ab1!"));
        assertFalse(PasswordRule.matches("Abcdefgh12345678!"));
        assertFalse(PasswordRule.matches("abcdefgh"));
    }

    @Test
    void trailingNewlineIsAcceptedButAnInnerOneIsNot() {
        assertTrue(PasswordRule.matches("Newpass12!\n"));       // PHP `$` 는 끝 줄바꿈 앞에서도 맞는다
        assertFalse(PasswordRule.matches("Newpass\n12!"));      // `.` 은 줄바꿈을 받지 않는다
    }

    @Test
    void smtpUsesSslOnly_onPort465_otherwiseStarttls() {
        Properties ssl = new SmtpMailer("h", 465, "", "", "a@b.c", "n", "", "https://x").properties();
        assertEquals("true", ssl.getProperty("mail.smtp.ssl.enable"));
        assertEquals(null, ssl.getProperty("mail.smtp.starttls.enable"));
        for (int port : new int[] {587, 25, 2525}) {
            Properties p = new SmtpMailer("h", port, "", "", "a@b.c", "n", "", "https://x").properties();
            assertEquals("true", p.getProperty("mail.smtp.starttls.enable"), "포트 " + port);
            assertEquals(null, p.getProperty("mail.smtp.ssl.enable"), "포트 " + port);
        }
    }
}
