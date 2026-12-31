package kr.co.prot.api.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.RequestPaths;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** PHP UsableCenterMiddleware: 이용요금을 결제하지 않아 이용할 수 없는 센터에서는 대표 API 를 403 으로 막는다 (요금 결제 화면이 쓰는 경로만 뺀다) */
public class UsableCenterFilter extends OncePerRequestFilter {

    // PHP routes/api.php 의 withoutMiddleware('usable-center') 묶음. 요금 결제 화면, 센터 고르기, 알림이 쓴다
    private static final Set<String> EXEMPT = Set.of("/api/owner/owners/me", "/api/owner/logout", "/api/owner/broadcasting/auth", "/api/owner/centers", "/api/owner/center",
            "/api/owner/hq-notices", "/api/owner/notifications", "/api/owner/notifications/summary", "/api/owner/notifications/read-all",
            "/api/owner/subscription", "/api/owner/subscription/card", "/api/owner/subscription/pay", "/api/owner/subscription/payments", "/api/owner/subscription/cancel",
            "/api/owner/subscription/contract", "/api/owner/subscription/contract/agreement",
            // 이용 종료 뒤 30일 자료 내려받기 (Spring 전용, 기간은 CenterExportController 가 본다)
            "/api/owner/center-export",
            // 처리위탁 동의는 이용요금이 끊긴 지점도 거둘 수 있어야 한다 (동의하기는 컨트롤러가 이용할 수 있는 지점만 받는다)
            "/api/owner/member-import-consent",
            // 대표 이관 (Spring 전용). 받는 대표의 지금 지점이 결제 전이어도 확인할 수 있어야 한다. 요청을 만들 때는 CenterTransferController 가 확인한다
            "/api/owner/center-transfers",
            // 탈퇴, 고객센터, 약관 재동의는 이용이 끝난 지점의 대표도 해야 한다
            "/api/owner/withdrawal", "/api/owner/support-channels", "/api/owner/support-inquiries",
            "/api/owner/consent-records", "/api/owner/consent-records/pending", "/api/owner/consent-records/reagree");
    private static final Pattern EXEMPT_PATCH = Pattern.compile("^/api/owner/(centers/[^/]+/select|notifications/[^/]+/read|center-transfers/[^/]+/(accept|close))$");
    // 탈퇴를 막는 남은 일(월 정산 마감, 환불)은 이용이 끝난 지점의 대표도 할 수 있어야 한다. 새 결제 등록은 열지 않는다. "메서드 경로" 로 맞춰 본다
    private static final Pattern EXEMPT_CLOSING = Pattern.compile("^(\\S+ /api/owner/(settlements(/close|/lessons/[^/]+/hold)?|settlement-setting(/trainers/[^/]+)?)"
            + "|GET /api/owner/payments(/summary|/[^/]+(/refund-records|/receipt)?)?|POST /api/owner/payments/[^/]+/refund-records|PATCH /api/owner/payments/[^/]+/refund)$");
    private static final String BODY = "{\"message\":\"이용요금을 결제한 뒤 이용하실 수 있습니다.\",\"status_code\":403}";

    private final JdbcClient jdbc;
    private final CenterService centers;

    public UsableCenterFilter(JdbcClient jdbc, CenterService centers) {
        this.jdbc = jdbc;
        this.centers = centers;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = RequestPaths.of(request);
        // 센터 정보 조회(GET)는 이용요금 화면이 쓰지만 저장(PATCH)은 이용할 수 있는 센터만 한다
        boolean exempt = (EXEMPT.contains(path) && !("/api/owner/center".equals(path) && !"GET".equals(request.getMethod())))
                || EXEMPT_CLOSING.matcher(request.getMethod() + " " + path).matches()
                || ("PATCH".equals(request.getMethod()) && EXEMPT_PATCH.matcher(path).matches());
        return !path.startsWith("/api/owner/") || exempt;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Account a && a.type() == AccountType.OWNER) {
            Long saved = jdbc.sql("select center_id from owners where id = :id").param("id", a.id())
                    .query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).optional().orElse(null);
            long requested = CenterService.requestedCenterId(request.getHeader("X-Center-Id"));
            Long id = requested >= 0 ? (Long) requested : saved;
            boolean mine = id != null && jdbc.sql("select count(*) from centers where id = :id and owner_id = :o and deleted_at is null").param("id", id).param("o", a.id()).query(Long.class).single() > 0;
            if (mine && !centers.isUsable(id)) {
                response.setStatus(403);
                response.setContentType("application/json");
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write(BODY);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
