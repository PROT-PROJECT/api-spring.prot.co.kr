package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** PHP UsersTest 의 닉네임 시험과 같은 값 */
@SpringBootTest
@AutoConfigureMockMvc
class NicknamePolicyTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JwtIssuer jwt;

    long user(String name, String nickname) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("insert into users (name, nickname, created_at, updated_at) values (:n, :k, now(), now())").param("n", name).param("k", nickname, java.sql.Types.VARCHAR).update(key);
        return key.getKey().longValue();
    }

    @Test
    void 글자_검사() {
        for (String nickname : List.of("헬린이^^", "헬_린이", "헬-린이", "헬 린이", "헬린이👨", "ㅎㄹㅇ", "ㅋㅋ", "홍길동!", "길동.")) {
            assertEquals(NicknamePolicy.CHARS, NicknamePolicy.rejectionByText(nickname), nickname);
        }
        for (String nickname : List.of("관리자", "관1리1자", "프로티팀", "Admin7", "강남점대표", "씨1발", "PROT", "pushshit")) {
            assertEquals(NicknamePolicy.BANNED, NicknamePolicy.rejectionByText(nickname), nickname);
        }
        for (String nickname : List.of("프로틴Pro7", "PushIt", "시발점")) {
            assertNull(NicknamePolicy.rejectionByText(nickname), nickname);
        }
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

    @Test
    @Transactional
    void 회원_변경과_관리자_수정_경로에서_특수문자를_거절한다() throws Exception {
        long me = user("이지훈", null);
        var key = new GeneratedKeyHolder();
        jdbc.sql("insert into admins (email, name, password, role, created_at, updated_at) values ('nick-admin@t.kr', '닉시험', 'x', 'SUPER', now(), now())").update(key);
        long admin = key.getKey().longValue();

        for (String nickname : List.of("홍길동!", "홍 길동", "길동😀", "ㅋㅋ")) {
            assertEquals(NicknamePolicy.CHARS, rejected("/api/users/me", AccountType.USER, me, nickname), nickname);
            assertEquals(NicknamePolicy.CHARS, rejected("/api/admin/users/" + me, AccountType.ADMIN, admin, nickname), nickname);
        }
        assertNull(jdbc.sql("select nickname from users where id = :id").param("id", me).query().singleRow().get("nickname"));
    }

    Object rejected(String path, AccountType type, long id, String nickname) throws Exception {
        var response = mvc.perform(patch(path).header("Authorization", "Bearer " + jwt.issue(type, id, "http://x/")).header("X-Real-IP", "10.7.7.1")
                .contentType("application/json").content(JSON.writeValueAsString(Map.of("nickname", nickname)))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(403, response.getStatus(), body);
        return JSON.readValue(body, Map.class).get("message");
    }
}
