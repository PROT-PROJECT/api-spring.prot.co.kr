package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;

/** PHP 의 throttle:이름 — IP 마다 1분에 limit 번 (경로 묶음마다 따로 센다). 넘으면 403. AuthThrottle 과 같은 방식으로 메모리에 센다 */
public class FixedWindowThrottle implements HandlerInterceptor {

    private static final long WINDOW_MS = 60_000;
    private static final String MESSAGE = "{\"message\":\"요청이 너무 많습니다. 잠시 후 다시 시도해주세요.\",\"status_code\":403}";

    private record Window(long resetAtMs, int hits) {
    }

    private final int limit;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    public FixedWindowThrottle(int limit) {
        this.limit = limit;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        long now = System.currentTimeMillis();
        if (windows.size() > 10_000) {
            windows.values().removeIf(w -> w.resetAtMs <= now);
        }
        Window w = windows.compute(AuthThrottle.clientIp(request), (k, old) -> old == null || old.resetAtMs <= now
                ? new Window(now + WINDOW_MS, 1) : new Window(old.resetAtMs, old.hits + 1));
        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, limit - w.hits)));
        if (w.hits > limit) {
            response.setHeader("Retry-After", String.valueOf(Math.max(1, (w.resetAtMs - now + 999) / 1000)));
            response.setHeader("X-RateLimit-Reset", String.valueOf(w.resetAtMs / 1000));
            response.setStatus(403);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(MESSAGE);
            return false;
        }
        return true;
    }
}
