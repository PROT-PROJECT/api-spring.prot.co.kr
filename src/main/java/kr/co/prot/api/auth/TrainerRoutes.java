package kr.co.prot.api.auth;

/**
 * 트레이너 토큰만 여는 경로 (PHP 의 trainer 미들웨어 묶음, /api/trainer 아래).
 * 새로 옮긴 트레이너 경로는 여기에 더한다. 회원, 대표, 관리자 토큰과 정지된 트레이너는 401 이다
 */
public final class TrainerRoutes {

    public static final String[] PATTERNS = {
            "/api/trainer/trainers/me",
            "/api/trainer/notification-settings",
            "/api/trainer/notifications/read-all",
            "/api/trainer/reviews/*/reply",
            "/api/trainer/reviews/*/private",
            "/api/trainer/reviews/*/reports",
            "/api/trainer/satisfaction/check",
            "/api/trainer/blocks",
            "/api/trainer/blocks/*",
            "/api/trainer/trainers/me/location-agreement",
            "/api/trainer/notices/*/view",
            "/api/trainer/notifications/*/read",
            "/api/trainer/push-tokens",
            "/api/trainer/home",
            "/api/trainer/profile",
            "/api/trainer/booking-policy",
            "/api/trainer/conversations",
            "/api/trainer/conversations/*",
            "/api/trainer/conversations/*/messages",
            "/api/trainer/pt-bookings",
            "/api/trainer/pt-bookings/*",
            "/api/trainer/lessons",
            "/api/trainer/lessons/*",
            "/api/trainer/lessons/*/pause",
            "/api/trainer/lessons/*/resume",
            "/api/trainer/lessons/*/memo",
            "/api/trainer/lessons/*/sets",
            "/api/trainer/lessons/*/journal/exercises",
            "/api/trainer/lessons/*/start", "/api/trainer/lesson-confirmations", "/api/trainer/lessons/*/end", "/api/trainer/lessons/*/journal", "/api/trainer/lessons/*/journal/send", "/api/trainer/lesson-records/*/confirm", "/api/trainer/routines", "/api/trainer/routines/*", "/api/trainer/lessons/*/no-show", "/api/trainer/lessons/*/restore",
            "/api/trainer/availabilities",
            "/api/trainer/availabilities/*",
            "/api/trainer/lesson-records",
            "/api/trainer/lessons/*/journal-drafts",
            "/api/trainer/routines",
            "/api/trainer/routines/*",
            "/api/trainer/exercises",
            "/api/trainer/library-exercises",
            "/api/trainer/users",
            "/api/trainer/users/*",
            "/api/trainer/users/*/coaching-memo",
            "/api/trainer/payments",
            "/api/trainer/settlement",
            "/api/trainer/reviews",
            "/api/trainer/reviews/summary",
            "/api/trainer/satisfaction",
            "/api/trainer/notifications",
            "/api/trainer/notifications/summary",
            "/api/trainer/notices",
            "/api/trainer/notices/*",
            "/api/trainer/pt-products",
            "/api/trainer/centers/*/select",
            "/api/trainer/center-exercises",
            "/api/trainer/pt-products/*",
            "/api/trainer/pt-products/*/visibility",
            "/api/trainer/center-trainers",
            "/api/trainer/center-trainers/*",
            "/api/trainer/pt-bookings/*/accept",
            "/api/trainer/users/*/direct-lesson",
            "/api/trainer/lessons/*/direct",
            "/api/trainer/logout", "/api/trainer/renew-token", "/api/trainer/trainers",
    };

    private TrainerRoutes() {
    }
}
