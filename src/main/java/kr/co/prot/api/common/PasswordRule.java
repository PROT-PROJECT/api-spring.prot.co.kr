package kr.co.prot.api.common;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * PHP Regex::PASSWORD_RULE (영문 대소문자, 숫자, 기호 중 세 가지를 섞은 8~16자). PHP 의 preg_match 는 u 표시가 없어 글자가 아니라 UTF-8 바이트로 본다.
 * 그래서 바이트를 한 글자씩 읽고(ISO-8859-1), `.` 이 \n 만 빼고 다 받게 UNIX_LINES 로 하며(Java 는 \u0085 같은 바이트도 줄 끝으로 본다),
 * `$` 는 끝 줄바꿈 앞에도 맞으니 matches() 대신 find() 를 쓴다.
 */
public final class PasswordRule {

    private static final Pattern PASSWORD = Pattern.compile(
            "^(?:(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)|(?=.*[a-z])(?=.*[A-Z])(?=.*[\\W_])|(?=.*[a-z])(?=.*\\d)(?=.*[\\W_])|(?=.*[A-Z])(?=.*\\d)(?=.*[\\W_])).{8,16}$", Pattern.UNIX_LINES);

    private PasswordRule() {
    }

    public static boolean matches(String password) {
        return PASSWORD.matcher(new String(password.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)).find();
    }
}
