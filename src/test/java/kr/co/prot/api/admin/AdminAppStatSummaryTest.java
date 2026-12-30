package kr.co.prot.api.admin;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import kr.co.prot.api.auth.AccountType;
import kr.co.prot.api.auth.JwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** 유입 통계 합계의 회원가입, 헬스장 연동, 오늘 첫 실행 */
@SpringBootTest
@AutoConfigureMockMvc
class AdminAppStatSummaryTest {

    static final String TAG = "stat-test";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JwtIssuer jwt;

    @AfterEach
    void clean() {
        jdbc.sql("delete from admins where name = :n").param("n", TAG).update();
    }

    @Test
    void 합계에_회원가입과_연동과_오늘_첫_실행이_있다() throws Exception {
        jdbc.sql("insert into admins (email, name, password, role) values (:e, :n, 'x', 'GENERAL')").param("e", TAG + System.nanoTime() + "@t.kr").param("n", TAG).update();
        long admin = jdbc.sql("select last_insert_id()").query(Long.class).single();

        mvc.perform(get("/api/admin/center-app-stats/summary").param("period", "7").header("Authorization", "Bearer " + jwt.issue(AccountType.ADMIN, admin, "http://x/")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.app_install.today_count").isNumber())
                .andExpect(jsonPath("$.data.sign_up.total_count").isNumber())
                .andExpect(jsonPath("$.data.center_link.total_count").isNumber())
                .andExpect(jsonPath("$.data.center_link.by_center").isArray());
    }
}
