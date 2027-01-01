package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** 대표의 헬스장 코드 찾기: 휴대폰 인증을 마친 번호의 주인에게만 코드를 보이고, 한 번 쓰면 인증이 사라진다 */
@SpringBootTest
@AutoConfigureMockMvc
class OwnerFindCodeTest {

    static final String TAG = "find-code-test";
    static final String PHONE = "01000008801";
    static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    long owner;
    final String now = LocalDateTime.now().withNano(0).toString().replace('T', ' ');

    long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    String uniqueCode(String prefix) {
        String code;
        do {
            code = prefix + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000));
        } while (jdbc.sql("select count(*) from centers where code = :c").param("c", code).query(Long.class).single() > 0);
        return code;
    }

    @BeforeEach
    void seed() {
        jdbc.sql("delete from contact_verifications where contact = :c").param("c", PHONE).update();
        owner = insert("insert into owners (name, contact, email, password) values ('" + TAG + "', '" + PHONE + "', '" + TAG + "@x.kr', 'x')");
    }

    @AfterEach
    void clean() {
        jdbc.sql("delete from contact_verifications where contact = :c").param("c", PHONE).update();
        jdbc.sql("delete from centers where owner_id = :o").param("o", owner).update();
        jdbc.sql("delete from owners where id = :o").param("o", owner).update();
    }

    long center(String name, String code, boolean deleted) {
        return insert("insert into centers (owner_id, name, code, business_number, address, deleted_at) values (" + owner + ", '" + name + "', '" + code + "', '9999999" + (IP.get() % 900 + 100) + "', '서울', " + (deleted ? "'" + now + "'" : "null") + ")");
    }

    void verify(String contact) {
        jdbc.sql("insert into contact_verifications (contact, account_type, code, token_hash, verified_at, created_at, updated_at) values (:c, :t, '000000', sha2('find-token', 256), :now, :now, :now) on duplicate key update verified_at = :now, token_hash = sha2('find-token', 256)")
                .param("c", contact).param("t", AccountType.OWNER.morph()).param("now", LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).update();
    }

    MockHttpServletResponse find(String contact) throws Exception {
        return mvc.perform(post("/api/owner/find-code").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", "10.9.8." + IP.getAndIncrement()).header("X-Verification-Token", "find-token")
                .content("{\"contact\":\"" + contact + "\"}")).andReturn().getResponse();
    }

    static String text(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void showsTheCodesOfTheVerifiedNumbersOwnerAndConsumesTheVerification() throws Exception {
        String first = uniqueCode("F");
        String second = uniqueCode("G");
        center("첫째 지점", first, false);
        center("둘째 지점", second, false);
        center("지운 지점", uniqueCode("H"), true);
        verify(PHONE);
        MockHttpServletResponse r = find(PHONE);
        assertEquals(200, r.getStatus(), text(r));
        String body = text(r);
        assertTrue(body.contains("\"code\":\"" + first + "\"") && body.contains("\"code\":\"" + second + "\""), body);
        assertTrue(body.contains("첫째 지점") && body.contains("둘째 지점"), body);
        assertFalse(body.contains("지운 지점"), body);
        // 한 번 쓰면 인증이 사라진다
        r = find(PHONE);
        assertEquals(403, r.getStatus(), text(r));
        assertTrue(text(r).contains("휴대폰 인증을 완료해 주세요."), text(r));
        // 확인 값이 저장되지 않은 이전 기록은 받지 않는다
        verify(PHONE);
        jdbc.sql("update contact_verifications set token_hash = null where contact = :c").param("c", PHONE).update();
        assertEquals(403, find(PHONE).getStatus());
        jdbc.sql("delete from contact_verifications where contact = :c").param("c", PHONE).update();
    }

    @Test
    void withoutVerificationNothingIsShownAndTheMessageDoesNotSayWhetherTheNumberIsRegistered() throws Exception {
        center("첫째 지점", uniqueCode("F"), false);
        MockHttpServletResponse registered = find(PHONE);
        MockHttpServletResponse unknown = find("01000008899");
        assertEquals(403, registered.getStatus());
        assertEquals(403, unknown.getStatus());
        assertEquals(text(registered), text(unknown));
        assertFalse(text(registered).contains("첫째 지점"));
    }

    @Test
    void aVerifiedNumberWithNoCenterGetsTheEmptyAnswerAndALaterCallNeedsANewVerification() throws Exception {
        verify("01000008802");
        try {
            MockHttpServletResponse r = find("01000008802");
            assertEquals(403, r.getStatus(), text(r));
            assertTrue(text(r).contains("이 번호로 등록된 헬스장이 없어요."), text(r));
            assertEquals(0, jdbc.sql("select count(*) from contact_verifications where contact = '01000008802'").query(Long.class).single());
        } finally {
            jdbc.sql("delete from contact_verifications where contact = '01000008802'").update();
        }
    }

    @Test
    void aNumberOfAnotherAccountTypeCannotBeUsed() throws Exception {
        center("첫째 지점", uniqueCode("F"), false);
        jdbc.sql("insert into contact_verifications (contact, account_type, code, verified_at, created_at, updated_at) values (:c, :t, '000000', :now, :now, :now)")
                .param("c", PHONE).param("t", AccountType.USER.morph()).param("now", LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL)).update();
        MockHttpServletResponse r = find(PHONE);
        assertEquals(403, r.getStatus(), text(r));
        assertFalse(text(r).contains("첫째 지점"));
    }

    @Test
    void badNumbersAreRejectedByTheForm() throws Exception {
        assertEquals(422, find("abc").getStatus());
        assertEquals(422, mvc.perform(post("/api/owner/find-code").contentType(MediaType.APPLICATION_JSON).header("X-Real-IP", "10.9.8." + IP.getAndIncrement()).content("{}")).andReturn().getResponse().getStatus());
    }
}
