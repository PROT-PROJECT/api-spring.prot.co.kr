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

    /** 한 번 센 결과. blocked 는 한도를 넘은 요청이다 */
    public record Hit(int limit, int hits, long resetAtMs, long nowMs) {
        public boolean blocked() {
            return hits > limit;
        }

        public int remaining() {
            return Math.max(0, limit - hits);
        }

        public long retryAfterSeconds() {
            return Math.max(1, (resetAtMs - nowMs + 999) / 1000);
        }
    }

    private long lastSweepMs;

    private final int limit;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    public FixedWindowThrottle(int limit) {
        this.limit = limit;
    }

    /** 키마다 1분 창을 센다. 지난 창은 1분에 한 번 쓸어 내서 맵이 계속 커지지 않는다 */
    public Hit hit(String key) {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - lastSweepMs >= WINDOW_MS) {
                lastSweepMs = now;
                windows.values().removeIf(w -> w.resetAtMs <= now);
            }
        }
        Window w = windows.compute(key, (k, old) -> old == null || old.resetAtMs <= now
                ? new Window(now + WINDOW_MS, 1) : new Window(old.resetAtMs, old.hits + 1));
        return new Hit(limit, w.hits, w.resetAtMs, now);
    }

    public int size() {
        return windows.size();
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        Hit w = hit(AuthThrottle.clientIp(request));
        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(w.remaining()));
        if (w.blocked()) {
            response.setHeader("Retry-After", String.valueOf(w.retryAfterSeconds()));
            response.setHeader("X-RateLimit-Reset", String.valueOf(w.resetAtMs() / 1000));
            response.setStatus(403);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(MESSAGE);
            return false;
        }
        return true;
    }
}
