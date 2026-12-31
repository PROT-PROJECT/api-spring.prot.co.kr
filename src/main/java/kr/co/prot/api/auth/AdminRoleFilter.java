package kr.co.prot.api.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import kr.co.prot.api.common.RequestPaths;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * PHP AdminRoleMiddleware (admin-role:...). 경로 묶음마다 허용 역할이 다르다. 역할이 맞지 않으면 403 이다.
 * 결제(payments, subscription-payments): SUPER, SETTLEMENT / 관리자 계정, 접근 기록: SUPER / admins/me, centers 목록: 모두 / 나머지: SUPER, GENERAL
 */
public class AdminRoleFilter extends OncePerRequestFilter {

    private final JdbcClient jdbc;

    public AdminRoleFilter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    static List<String> rolesFor(String path, String method) {
        if (path.equals("/api/admin/admins/me") || (path.equals("/api/admin/centers") && "GET".equals(method))) {
            return null;
        }
        if (path.startsWith("/api/admin/payments") || path.startsWith("/api/admin/subscription-payments")) {
            return List.of("SUPER", "SETTLEMENT");
        }
        if (path.startsWith("/api/admin/admins") || path.equals("/api/admin/access-logs") || path.endsWith("/assignee")) {
            return List.of("SUPER");
        }
        return List.of("SUPER", "GENERAL");
    }

    // 모델 바인딩은 역할 검사보다 먼저라 없는 id 는 403 이 아니라 404 가 된다 (컨트롤러가 404 를 낸다)
    private static final java.util.Map<String, String> BOUND = java.util.Map.ofEntries(
            java.util.Map.entry("centers", "centers where deleted_at is null"),
            java.util.Map.entry("users", "users"),
            java.util.Map.entry("trainers", "trainers"),
            java.util.Map.entry("owners", "owners where deleted_at is null"),
            java.util.Map.entry("center-trainers", "center_trainers"),
            java.util.Map.entry("center-users", "center_users"),
            java.util.Map.entry("memberships", "memberships where deleted_at is null"),
            java.util.Map.entry("pt-tickets", "pt_tickets where deleted_at is null"),
            java.util.Map.entry("check-ins", "check_ins"),
            java.util.Map.entry("membership-products", "membership_products where deleted_at is null"),
            java.util.Map.entry("pt-products", "pt_products where deleted_at is null"),
            java.util.Map.entry("exercises", "exercises where deleted_at is null"),
            java.util.Map.entry("routines", "routines where deleted_at is null"), java.util.Map.entry("pt-bookings", "pt_bookings"), java.util.Map.entry("consultations", "consultations"),
            java.util.Map.entry("trainer-profiles", "trainer_profiles"), java.util.Map.entry("trainer-certificates", "trainer_certificates"), java.util.Map.entry("reviews", "reviews"),
            java.util.Map.entry("notices", "notices where deleted_at is null"), java.util.Map.entry("inquiries", "inquiries"), java.util.Map.entry("conversations", "conversations"), java.util.Map.entry("lessons", "lessons"), java.util.Map.entry("payments", "payments"), java.util.Map.entry("subscription-payments", "subscription_payments"), java.util.Map.entry("admins", "admins where deleted_at is null"));

    private boolean bindingMissing(String path) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^/api/admin/([a-z-]+)/([^/]+)(?:/suspension|/assignee|/subscription/cancel|/contract|/refund)?$").matcher(path);
        if (!m.matches() || !BOUND.containsKey(m.group(1))) {
            return false;
        }
        if (!m.group(2).matches("\\d{1,18}")) {
            return true;
        }
        String from = BOUND.get(m.group(1));
        String sql = "select count(*) from " + from + (from.contains(" where ") ? " and" : " where") + " id = :id";
        return jdbc.sql(sql).param("id", Long.parseLong(m.group(2))).query(Long.class).single() == 0;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = RequestPaths.of(request);
        // 로그인 전 경로(로그인, 비밀번호 찾기)에는 PHP 도 역할 검사가 없다 (정산 관리자 토큰이 남은 브라우저에서도 로그인할 수 있게)
        return !path.startsWith("/api/admin/") || path.equals("/api/admin/login") || path.equals("/api/admin/password-reset") || path.equals("/api/admin/password-reset/code");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        String path = RequestPaths.of(request);
        List<String> roles = rolesFor(path, request.getMethod());
        if (roles != null && !bindingMissing(path) && auth != null && auth.getPrincipal() instanceof Account a && a.type() == AccountType.ADMIN) {
            String role = jdbc.sql("select role from admins where id = :id").param("id", a.id()).query(String.class).optional().orElse(null);
            if (role == null || !roles.contains(role)) {
                response.setStatus(403);
                response.setContentType("application/json");
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write("{\"message\":\"권한이 없습니다.\",\"status_code\":403}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
