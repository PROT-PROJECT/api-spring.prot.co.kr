package kr.co.prot.api.auth;

/** 토큰 없이 부르는 POST 경로 (로그인, 계정 복구). SecurityConfig 가 열고, AuthThrottle 이 IP 당 1분 20번으로 막는다 */
public final class AuthRoutes {

    public static final String[] PATTERNS = {
            "/api/sign-in",
            "/api/sign-in/restore",
            "/api/trainer/sign-in",
            "/api/trainer/sign-in/restore",
            "/api/sign-up",
            "/api/trainer/sign-up",
            "/api/admin/login",
            "/api/owner/sign-in",
    };

    private AuthRoutes() {
    }
}
