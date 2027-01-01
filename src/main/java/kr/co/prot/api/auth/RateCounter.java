package kr.co.prot.api.auth;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Laravel RateLimiter(hit, tooManyAttempts) 와 같은 고정 창 횟수 세기. 첫 hit 부터 decay 초 동안 센다.
 * ponytail: 서버 메모리. PHP 의 캐시와 합쳐지지 않고 재시작하면 비워진다 (여러 대로 늘리면 DB 나 Redis 로)
 */
@Component
public class RateCounter {

    private record Entry(long expiresAtMs, int hits) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    public boolean tooMany(String key, int max) {
        Entry e = entries.get(key);
        return e != null && e.expiresAtMs > System.currentTimeMillis() && e.hits >= max;
    }

    /** 가입 코드 확인·등록: 계정마다 1분 20번, 접속 주소마다 60번. 넘으면 false (PHP throttle:join-code) */
    public synchronized boolean tryCode(String account, String ip) {
        String accountKey = "join-code:" + account;
        String ipKey = "join-code:ip:" + ip;
        if (tooMany(accountKey, 20) || tooMany(ipKey, 60)) {
            return false;
        }
        hit(accountKey, 60);
        hit(ipKey, 60);
        return true;
    }

    /** 먼저 세고 본다. decay 초 안에 max 번을 넘으면 false */
    public synchronized boolean tryHit(String key, int max, int decaySeconds) {
        if (tooMany(key, max)) {
            return false;
        }
        hit(key, decaySeconds);
        return true;
    }

    /** RateLimiter::clear */
    public void clear(String key) {
        entries.remove(key);
    }

    public void hit(String key, int decaySeconds) {
        long now = System.currentTimeMillis();
        entries.compute(key, (k, old) -> old == null || old.expiresAtMs <= now
                ? new Entry(now + decaySeconds * 1000L, 1) : new Entry(old.expiresAtMs, old.hits + 1));
        if (entries.size() > 100_000) {
            entries.values().removeIf(v -> v.expiresAtMs <= now);
        }
    }
}
