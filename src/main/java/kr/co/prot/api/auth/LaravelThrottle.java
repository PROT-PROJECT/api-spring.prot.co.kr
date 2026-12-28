package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * PHP 의 이름 없는 throttle:N,1 — 한도를 넘으면 429 {"message":"Too Many Attempts."}. IP 마다 한 통을 센다 (같은 IP 의 모든 throttle:N,1 경로가 한 통을 나눠 쓰고, N 은 경로마다 다르다).
 * 한도 안의 요청만 센다 (막힌 요청은 세지 않는다). 창은 첫 요청부터 1분. 성공 응답의 X-RateLimit 머리글은 바깥 묶음(throttle:auth, AuthThrottle) 것이 남으므로 여기서는 막을 때만 쓴다.
 * ponytail: 서버 메모리 (PHP 의 캐시와 합쳐지지 않고 재시작하면 비워진다)
 */
public class LaravelThrottle implements HandlerInterceptor {

    private static final long WINDOW_MS = 60_000;
    /** IP -> {창이 끝나는 시각(ms), 센 횟수, 이번 요청 허용 여부(1/0)} */
    private static final ConcurrentHashMap<String, long[]> WINDOWS = new ConcurrentHashMap<>();

    private final int limit;

    public LaravelThrottle(int limit) {
        this.limit = limit;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        long now = System.currentTimeMillis();
        if (WINDOWS.size() > 10_000) {
            WINDOWS.values().removeIf(w -> w[0] <= now);
        }
        long[] w = WINDOWS.compute(AuthThrottle.clientIp(request), (k, old) -> {
            if (old == null || old[0] <= now) {
                return new long[] {now + WINDOW_MS, 1, 1};
            }
            return old[1] >= limit ? new long[] {old[0], old[1], 0} : new long[] {old[0], old[1] + 1, 1};
        });
        if (w[2] == 1) {
            return true;
        }
        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", "0");
        response.setHeader("Retry-After", String.valueOf(Math.max(1, (w[0] - now + 999) / 1000)));
        response.setHeader("X-RateLimit-Reset", String.valueOf(w[0] / 1000));
        response.setStatus(429);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"message\":\"Too Many Attempts.\"}");
        return false;
    }
}
