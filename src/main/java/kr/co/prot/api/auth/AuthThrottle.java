package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * PHP 의 throttle:auth (RouteServiceProvider::AUTH_REQUESTS_PER_MINUTE = 20) — 로그인, 가입 묶음이 한 통을 나눠 쓰고, IP 마다 1분에 20번.
 * 넘으면 403 {message, status_code:403}. Spring 에서는 메모리에 센다 (재시작하면 비고, PHP 가 따로 세는 경로와 합치지 않는다).
 * IP 는 nginx 가 넣는 X-Real-IP (클라이언트가 못 바꾼다), 없으면 접속 주소. nginx 뒤에서 접속 주소만 쓰면 모두 127.0.0.1 이라 한 통을 나눠 쓰게 된다.
 * ponytail: 한 서버 메모리 고정 창. 서버를 여러 대로 늘리면 공유 저장소(Redis)로 옮긴다
 */
@Component
@org.springframework.context.annotation.Primary
public class AuthThrottle implements HandlerInterceptor {

    public static final int LIMIT = 20;

    /** 1분에 허용하는 횟수. 다른 한도는 하위 클래스가 바꾼다 */
    protected int limit() {
        return LIMIT;
    }
    private static final long WINDOW_MS = 60_000;
    private static final String MESSAGE = "{\"message\":\"요청이 너무 많습니다. 잠시 후 다시 시도해주세요.\",\"status_code\":403}";

    private record Window(long resetAtMs, int hits) {
    }

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        long now = System.currentTimeMillis();
        if (windows.size() > 10_000) {
            windows.values().removeIf(w -> w.resetAtMs <= now);
        }
        Window w = windows.compute(clientIp(request), (k, old) -> old == null || old.resetAtMs <= now
                ? new Window(now + WINDOW_MS, 1) : new Window(old.resetAtMs, old.hits + 1));
        int remaining = Math.max(0, limit() - w.hits);
        response.setHeader("X-RateLimit-Limit", String.valueOf(limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
        if (w.hits > limit()) {
            long retryAfter = Math.max(1, (w.resetAtMs - now + 999) / 1000);
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            response.setHeader("X-RateLimit-Reset", String.valueOf(w.resetAtMs / 1000));
            response.setStatus(403);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(MESSAGE);
            return false;
        }
        return true;
    }

    public static String clientIp(HttpServletRequest request) {
        String real = request.getHeader("X-Real-IP");
        return real != null && !real.isBlank() ? real.trim() : request.getRemoteAddr();
    }
}
