package kr.co.prot.api.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import kr.co.prot.api.common.RequestPaths;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * PHP 의 throttle:api (모든 /api 라우트, RouteServiceProvider) — 로그인한 계정이면 계정마다, 아니면 IP 마다 1분에 500번.
 * 넘으면 Laravel 의 429 {"message":"Too Many Attempts."} 와 Retry-After, X-RateLimit-* 헤더. 인증 전에 세는 PHP 와 같게 401 도 센다.
 * 저장은 인스턴스 메모리라 재시작하면 비고 인스턴스끼리, PHP 와도 나누지 않는다
 */
public class ApiThrottleFilter extends OncePerRequestFilter {

    public static final int PER_MINUTE = 500;
    private static final String MESSAGE = "{\"message\":\"Too Many Attempts.\"}";

    private final FixedWindowThrottle throttle;

    /** perMinute 는 운영에서 PHP 와 같은 500. 계약 시험처럼 한 계정으로 몰아 보내는 로컬 실행에서만 PROT_API_THROTTLE_PER_MINUTE 로 올린다 */
    public ApiThrottleFilter(int perMinute) {
        this(new FixedWindowThrottle(perMinute));
    }

    ApiThrottleFilter(FixedWindowThrottle throttle) {
        this.throttle = throttle;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RequestPaths.of(request).startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String key = auth != null && auth.getPrincipal() instanceof Account a ? a.type().name() + ":" + a.id() : "ip:" + AuthThrottle.clientIp(request);
        FixedWindowThrottle.Hit hit = throttle.hit(key);
        response.setHeader("X-RateLimit-Limit", String.valueOf(hit.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(hit.remaining()));
        if (hit.blocked()) {
            response.setHeader("Retry-After", String.valueOf(hit.retryAfterSeconds()));
            response.setHeader("X-RateLimit-Reset", String.valueOf(hit.resetAtMs() / 1000));
            response.setStatus(429);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(MESSAGE);
            return;
        }
        chain.doFilter(request, response);
    }
}
