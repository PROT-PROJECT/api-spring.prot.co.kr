package kr.co.prot.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/** 전체 컨텍스트가 뜨는지(중복 매핑, 빠진 설정 값)와 토큰 없는 요청이 막히는지 본다. 스키마는 contract/ci/schema.sql 을 넣은 MySQL (SPRING_DATASOURCE_URL) */
@SpringBootTest
@AutoConfigureMockMvc
class BootSmokeTest {

    @Autowired
    MockMvc mvc;

    @Test
    void publicRouteWorks() throws Exception {
        mvc.perform(get("/api/centers")).andExpect(status().isOk());
    }

    @Test
    void protectedRoutesRejectWithoutToken() throws Exception {
        for (String path : new String[] {"/api/users/me", "/api/trainer/home", "/api/owner/dashboard", "/api/admin/members"}) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/check-ins")).andExpect(status().isUnauthorized());
    }
}
