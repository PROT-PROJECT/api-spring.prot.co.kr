package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class ApiThrottleFilterTest {

    private static MockHttpServletResponse call(ApiThrottleFilter f, String ip) throws Exception {
        var req = new MockHttpServletRequest("GET", "/api/centers");
        req.setRequestURI("/api/centers");
        req.setRemoteAddr(ip);
        var res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void blocksAfterLimitWithLaravelShape() throws Exception {
        SecurityContextHolder.clearContext();
        var f = new ApiThrottleFilter(new FixedWindowThrottle(3));
        for (int i = 1; i <= 3; i++) {
            var ok = call(f, "10.0.0.1");
            assertEquals(200, ok.getStatus());
            assertEquals("3", ok.getHeader("X-RateLimit-Limit"));
            assertEquals(String.valueOf(3 - i), ok.getHeader("X-RateLimit-Remaining"));
        }
        var blocked = call(f, "10.0.0.1");
        assertEquals(429, blocked.getStatus());
        assertEquals("{\"message\":\"Too Many Attempts.\"}", blocked.getContentAsString());
        assertEquals("0", blocked.getHeader("X-RateLimit-Remaining"));
        assertNotNull(blocked.getHeader("Retry-After"));
        assertNotNull(blocked.getHeader("X-RateLimit-Reset"));
        assertEquals(200, call(f, "10.0.0.2").getStatus());   // 다른 IP 는 따로 센다
    }

    @Test
    void accountKeyBeatsIp() throws Exception {
        var f = new ApiThrottleFilter(new FixedWindowThrottle(1));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new Account(AccountType.USER, 7), null));
        assertEquals(200, call(f, "10.0.0.1").getStatus());
        assertEquals(429, call(f, "10.0.0.9").getStatus());    // IP 가 달라도 같은 계정이면 같이 센다
        SecurityContextHolder.clearContext();
    }

    @Test
    void oldWindowsAreSwept() {
        var t = new FixedWindowThrottle(5);
        for (int i = 0; i < 100; i++) {
            t.hit("k" + i);
        }
        assertEquals(100, t.size());
    }
}
