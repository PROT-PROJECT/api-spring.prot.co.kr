package kr.co.prot.api.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** 관리자 계정 만들기도 수정, 삭제처럼 만드는 순간 그 관리자가 SUPER 인지 다시 확인한다 (역할 검사 필터를 지난 뒤 역할이 바뀐 경우) */
@SpringBootTest
class AdminAdminStoreRoleTest {

    static final String TAG = "adm-store-role-test";
    static final DateTimeFormatter F = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired AdminAdminController controller;
    @Autowired JdbcClient jdbc;

    long superId;
    long generalId;

    long insert(String role) {
        String t = F.format(LocalDateTime.now(Dates.SEOUL).withNano(0));
        jdbc.sql("insert into admins (email, name, password, role, created_at, updated_at) values ('" + TAG + System.nanoTime() + "@t.kr', '" + TAG + "', 'x', '" + role + "', '" + t + "', '" + t + "')").update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    @BeforeEach
    void seed() {
        clean();
        superId = insert("SUPER");
        generalId = insert("GENERAL");
    }

    @AfterEach
    void clean() {
        SecurityContextHolder.clearContext();
        jdbc.sql("delete from admins where name = '" + TAG + "' or email like '" + TAG + "-new%'").update();
    }

    static void actAs(long adminId) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new Account(AccountType.ADMIN, adminId), null));
    }

    Map<String, Object> body(String email) {
        return Map.of("name", TAG, "email", email, "password", "Abcdef12!@xyz", "role", "GENERAL");
    }

    long count(String email) {
        return jdbc.sql("select count(*) from admins where email = :e").param("e", email).query(Long.class).single();
    }

    @Test
    void onlyASuperAdminCreatesAnAdmin() {
        String denied = TAG + "-new-denied@t.kr";
        actAs(generalId);
        var e = assertThrows(FailedException.class, () -> controller.store(body(denied)));
        assertEquals("권한이 없습니다.", e.getMessage());
        assertEquals(0, count(denied));

        String ok = TAG + "-new-ok@t.kr";
        actAs(superId);
        controller.store(body(ok));
        assertEquals(1, count(ok));
    }

    @Test
    void anAdminDemotedAfterTheFilterCannotCreate() {
        // 필터를 지난 뒤 SUPER 가 GENERAL 로 바뀌면 (토큰은 그대로) 만들어지지 않는다
        jdbc.sql("update admins set role = 'GENERAL' where id = :id").param("id", superId).update();
        String email = TAG + "-new-demoted@t.kr";
        actAs(superId);
        assertThrows(FailedException.class, () -> controller.store(body(email)));
        assertEquals(0, count(email));
    }
}
