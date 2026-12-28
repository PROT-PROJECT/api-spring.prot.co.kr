package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** 로그인 전 경로(로그인, 비밀번호 찾기)에는 역할 검사가 없다. 정산 관리자 토큰이 남은 브라우저에서도 다시 로그인할 수 있어야 한다 */
class AdminRoleFilterSkipTest {

    @Test
    void roleCheckSkipsTheLoginAndResetPathsOnly() {
        AdminRoleFilter f = new AdminRoleFilter(null);
        for (String path : new String[] {"/api/admin/login", "/api/admin/password-reset", "/api/admin/password-reset/code", "/api/owner/login"}) {
            assertTrue(f.shouldNotFilter(new MockHttpServletRequest("POST", path)), path);
        }
        for (String path : new String[] {"/api/admin/users", "/api/admin/payments", "/api/admin/admins/me", "/api/admin/password-reset/other"}) {
            assertFalse(f.shouldNotFilter(new MockHttpServletRequest("GET", path)), path);
        }
    }
}
