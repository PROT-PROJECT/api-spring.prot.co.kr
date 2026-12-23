package kr.co.prot.api.auth;

/** Spring 이 처리하는 /api/admin 경로 (읽기). 나머지 관리자 경로는 PHP */
public final class AdminRoutes {

    private AdminRoutes() {
    }

    public static final String[] PATTERNS = {
            "/api/admin/admins/me",
            "/api/admin/centers",
            "/api/admin/centers/*",
            "/api/admin/users",
            "/api/admin/users/*",
            "/api/admin/trainers",
            "/api/admin/trainers/*",
            "/api/admin/owners",
            "/api/admin/owners/*",
            "/api/admin/center-trainers",
            "/api/admin/center-trainers/*",
            "/api/admin/center-users",
            "/api/admin/center-users/*",
            "/api/admin/memberships",
            "/api/admin/memberships/*",
            "/api/admin/pt-tickets",
            "/api/admin/pt-tickets/*",
            "/api/admin/check-ins",
            "/api/admin/check-ins/*",
            "/api/admin/membership-products",
            "/api/admin/membership-products/*",
            "/api/admin/pt-products",
            "/api/admin/pt-products/*",
            "/api/admin/exercises",
            "/api/admin/exercises/*",
            "/api/admin/routines",
            "/api/admin/routines/*",
            "/api/admin/pt-bookings",
            "/api/admin/pt-bookings/*",
            "/api/admin/consultations",
            "/api/admin/consultations/*",
            "/api/admin/trainer-profiles",
            "/api/admin/trainer-profiles/*",
            "/api/admin/trainer-certificates",
            "/api/admin/trainer-certificates/*",
            "/api/admin/reviews",
            "/api/admin/reviews/*",
            "/api/admin/notices",
            "/api/admin/notices/*",
            "/api/admin/inquiries",
            "/api/admin/inquiries/*",
            "/api/admin/conversations",
            "/api/admin/conversations/*",
            "/api/admin/lessons",
            "/api/admin/lessons/*",
            "/api/admin/center-app-stats",
            "/api/admin/center-app-stats/summary",
    };
}
