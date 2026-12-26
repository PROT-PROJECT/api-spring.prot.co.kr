package kr.co.prot.api.auth;

/**
 * 회원 토큰으로만 열리는 경로 (PHP 의 UserMiddleware + RecordAppUsage 묶음). 경로를 옮길 때마다 여기에 더한다.
 * 이 경로에는 SecurityConfig 가 접근 제어를, UserRouteAccess 가 센터 앱 사용 기록을 건다.
 */
public final class UserRoutes {

    public static final String[] PATTERNS = {
            "/api/notification-settings",
            "/api/notifications/read-all",
            "/api/reviews/*",
            "/api/reviews/*/reports",
            "/api/blocks/*",
            "/api/users/me/location-agreement",
            "/api/notices/*/view",
            "/api/notifications/*/read",
            "/api/push-tokens",
            "/api/users/me",
            "/api/mypage",
            "/api/memberships/current",
            "/api/pt-tickets/current",
            "/api/trainers",
            "/api/trainers/*",
            "/api/trainers/*/reviews",
            "/api/trainers/*/availabilities",
            "/api/trainers/*/availabilities/slots",
            "/api/trainers/*/booking-options",
            "/api/inquiries",
            "/api/inquiries/summary",
            "/api/inquiries/centers",
            "/api/lessons",
            "/api/lessons/*",
            "/api/lessons/*/satisfaction",
            "/api/growth",
            "/api/growth/representative-title",
            "/api/check-ins",
            "/api/check-ins/reward",
            "/api/pt-bookings",
            "/api/pt-bookings/*",
            "/api/pt-bookings/*/slots",
            "/api/routines",
            "/api/workouts",
            "/api/workouts/today",
            "/api/workouts/*/pause",
            "/api/workouts/*/resume",
            "/api/workouts/*/end",
            "/api/workouts/*/record",
            "/api/workouts/*/sets",
            "/api/workouts/*",
            "/api/notifications",
            "/api/notifications/summary",
            "/api/conversations",
            "/api/conversations/unread-count",
            "/api/conversations/*",
            "/api/conversations/*/messages",
            "/api/consultations",
            "/api/consultations/*",
            "/api/consultations/available-times",
            "/api/blocks",
            "/api/coupons",
            "/api/coupons/*/exchange",
            "/api/user-coupons",
            "/api/user-coupons/for-payment",
            "/api/notices",
            "/api/notices/*",
            "/api/points",
            "/api/points/histories",
    };

    private UserRoutes() {
    }
}
