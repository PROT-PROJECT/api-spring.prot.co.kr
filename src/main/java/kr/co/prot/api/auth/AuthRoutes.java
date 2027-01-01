package kr.co.prot.api.auth;

/** 토큰 없이 부르는 POST 경로. PATTERNS 는 로그인, 가입 묶음(PHP throttle:auth, AuthThrottle 이 IP 당 1분 20번). SecurityConfig 가 모두 연다 */
public final class AuthRoutes {

    public static final String[] PATTERNS = {
            "/api/sign-in",
            "/api/sign-in/restore",
            "/api/trainer/sign-in",
            "/api/trainer/sign-in/restore",
            "/api/sign-up",
            "/api/trainer/sign-up",
            "/api/admin/login", "/api/admin/password-reset/code", "/api/admin/password-reset",
            "/api/owner/sign-in",
            "/api/owner/password-reset", "/api/owner/find-code",
            "/api/owner/business-numbers/verify", "/api/owner/sign-up",
            "/api/social/kakao", "/api/social/apple", "/api/social/restore",
            "/api/trainer/social/kakao", "/api/trainer/social/apple",
    };

    /** 인증번호 발송 (한도는 컨트롤러가 센다) */
    public static final String[] CONTACT_SEND = {
            "/api/contact-verifications", "/api/trainer/contact-verifications", "/api/owner/contact-verifications",
    };

    /** 인증번호 확인 (PHP throttle:verify, VerifyThrottle) */
    public static final String[] CONTACT_VERIFY = {
            "/api/contact-verifications/verify", "/api/trainer/contact-verifications/verify", "/api/owner/contact-verifications/verify",
    };

    private AuthRoutes() {
    }
}
