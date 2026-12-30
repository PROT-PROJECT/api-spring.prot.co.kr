package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.annotation.Transactional;

/** PHP UsersTest 의 닉네임 시험과 같은 값 */
@SpringBootTest
class NicknamePolicyTest {

    @Autowired JdbcClient jdbc;

    long user(String name, String nickname) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("insert into users (name, nickname, created_at, updated_at) values (:n, :k, now(), now())").param("n", name).param("k", nickname, java.sql.Types.VARCHAR).update(key);
        return key.getKey().longValue();
    }

    @Test
    void 글자_검사() {
        for (String nickname : List.of("헬린이^^", "헬_린이", "헬-린이", "헬 린이", "헬린이👨", "ㅎㄹㅇ")) {
            assertEquals(NicknamePolicy.CHARS, NicknamePolicy.rejectionByText(nickname), nickname);
        }
        for (String nickname : List.of("관리자", "관1리1자", "프로티팀", "Admin7", "강남점대표", "씨1발", "PROT")) {
            assertEquals(NicknamePolicy.BANNED, NicknamePolicy.rejectionByText(nickname), nickname);
        }
        assertNull(NicknamePolicy.rejectionByText("프로틴Pro7"));
    }

    @Test
    @Transactional
    void 다른_회원이_쓰는_닉네임과_대표_이름은_받지_않고_본인_성함은_받는다() {
        user("첫째", "Benchking");
        long me = user("이지훈", null);
        jdbc.sql("insert into owners (name, contact, email, password, created_at, updated_at) values ('박대장', '01000000999', 'nick-test@t.kr', 'x', now(), now())").update();

        assertEquals(NicknamePolicy.TAKEN, assertThrows(FailedException.class, () -> NicknamePolicy.check(jdbc, me, "benchKING")).getMessage());
        assertEquals(NicknamePolicy.BANNED, assertThrows(FailedException.class, () -> NicknamePolicy.check(jdbc, me, "박대장")).getMessage());
        assertDoesNotThrow(() -> NicknamePolicy.check(jdbc, me, "이지훈"));
    }
}
