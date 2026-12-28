package kr.co.prot.api.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import kr.co.prot.api.center.CenterService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** PHP UsableCenterMiddleware: 이용요금을 결제하지 않아 이용할 수 없는 센터에서는 대표 API 를 403 으로 막는다 (요금 결제 화면이 쓰는 경로만 뺀다) */
public class UsableCenterFilter extends OncePerRequestFilter {

    private static final Set<String> EXEMPT = Set.of("/api/owner/owners/me", "/api/owner/logout", "/api/owner/centers", "/api/owner/center",
            "/api/owner/subscription", "/api/owner/subscription/payments", "/api/owner/subscription/cancel");
    private static final String BODY = "{\"message\":\"이용요금을 결제한 뒤 이용하실 수 있습니다.\",\"status_code\":403}";

    private final JdbcClient jdbc;
    private final CenterService centers;

    public UsableCenterFilter(JdbcClient jdbc, CenterService centers) {
        this.jdbc = jdbc;
        this.centers = centers;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // 센터 정보 조회(GET)는 이용요금 화면이 쓰지만 저장(PATCH)은 이용할 수 있는 센터만 한다
        boolean exempt = EXEMPT.contains(path) && !("/api/owner/center".equals(path) && !"GET".equals(request.getMethod()));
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
