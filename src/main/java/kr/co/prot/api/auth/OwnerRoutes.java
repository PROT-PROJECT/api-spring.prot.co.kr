package kr.co.prot.api.auth;

/** 옮긴 대표 웹 API (대표 토큰만) */
public final class OwnerRoutes {

    private OwnerRoutes() {
    }

    public static final String[] PATTERNS = {
            "/api/owner/owners/me",
            "/api/owner/centers",
            "/api/owner/center",
            "/api/owner/subscription/payments",
            "/api/owner/dashboard",
            "/api/owner/center-hours",
            "/api/owner/membership-products",
            "/api/owner/pt-products",
            "/api/owner/exercises",
            "/api/owner/dashboard/trainer-timetable",
            "/api/owner/dashboard/lesson-journals",
    };
}
