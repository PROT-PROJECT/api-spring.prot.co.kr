package kr.co.prot.api.auth;

/** 옮긴 대표 웹 API (대표 토큰만) */
public final class OwnerRoutes {

    private OwnerRoutes() {
    }

    public static final String[] PATTERNS = {
            "/api/owner/owners/me",
            "/api/owner/centers",
            "/api/owner/center",
            "/api/owner/center/booking-cancel-policy",
            "/api/owner/center/point",
            "/api/owner/center/beacon",
            "/api/owner/subscription/payments",
            "/api/owner/dashboard",
            "/api/owner/conversations/*/messages",
            "/api/owner/lessons/*",
            "/api/owner/center/app-stats",
            "/api/owner/inquiries",
            "/api/owner/inquiries/summary",
            "/api/owner/inquiries/*",
            "/api/owner/notices",
            "/api/owner/notices/summary",
            "/api/owner/notices/*",
            "/api/owner/payments",
            "/api/owner/payments/summary",
            "/api/owner/payments/*",
            "/api/owner/center-trainers/*/users",
            "/api/owner/center-trainers/*/users/*",
            "/api/owner/center-trainers/*/users/*/lessons",
            "/api/owner/center-trainers/*/users/*/routines",
            "/api/owner/center-trainers",
            "/api/owner/center-trainers/summary",
            "/api/owner/center-users",
            "/api/owner/center-users/summary",
            "/api/owner/consultations",
            "/api/owner/consultations/counts",
            "/api/owner/consultations/calendar",
            "/api/owner/coupons",
            "/api/owner/coupons/*",
            "/api/owner/coupons/*/visibility",
            "/api/owner/points",
            "/api/owner/points/summary",
            "/api/owner/points/center-users/*/histories",
            "/api/owner/user-coupons",
            "/api/owner/user-coupons/summary",
            "/api/owner/center-hours",
            "/api/owner/membership-products",
            "/api/owner/membership-products/*",
            "/api/owner/membership-products/*/visibility",
            "/api/owner/pt-products",
            "/api/owner/pt-products/*",
            "/api/owner/exercises",
            "/api/owner/dashboard/trainer-timetable",
            "/api/owner/dashboard/lesson-journals",
    };
}
