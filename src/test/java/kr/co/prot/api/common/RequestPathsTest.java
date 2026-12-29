package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RequestPathsTest {

    private static String of(String uri) {
        return RequestPaths.of(new MockHttpServletRequest("GET", uri));
    }

    @Test
    void decodesEachSegmentLikeMvc() {
        assertEquals("/api/admin/admins", of("/api/admin/admins"));
        assertEquals("/api/admin/admins", of("/api/admin/%61dmins"));
        assertEquals("/api/admin/admins", of("/%61pi/%61dmin/%61dmins"));
        assertEquals("/api/owner/center", of("/api/%6Fwner/center"));
        assertEquals("/api/admin/users/한글", of("/api/admin/users/%ED%95%9C%EA%B8%80"));
    }

    @Test
    void dropsPathParametersLikeMvc() {
        assertEquals("/api/admin/admins", of("/api/admin;x=1/admins;y=2"));
    }

    @Test
    void keepsSlashesAndTrailingSlash() {
        assertEquals("/api/admin/admins/", of("/api/admin/admins/"));
        assertEquals("/", of("/"));
    }
}
