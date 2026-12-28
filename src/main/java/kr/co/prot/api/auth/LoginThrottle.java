package kr.co.prot.api.auth;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * PHP App\Utils\LoginThrottle — 같은 로그인 영역, 계정, IP 로 비밀번호를 5번 틀리면 첫 실패부터 300초 동안 막는다. 틀린 시도만 센다.
 * ponytail: 서버 메모리에 센다. PHP 는 자기 캐시에 따로 세므로 두 서버가 나눠 받으면 시도 가능 횟수가 서버 수만큼 늘고, Spring 을 재시작하면 비워진다.
 * 로그인을 모두 Spring 으로 옮긴 뒤에는 DB 나 Redis 로 옮기는 것이 좋다
 */
@Component
public class LoginThrottle {

    public static final int MAX_ATTEMPTS = 5;
    public static final int DECAY_SECONDS = 300;

    private record Entry(long expiresAtMs, int hits) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    /** 키: 로그인 영역, 계정(없으면 입력값 소문자), IP (LoginThrottle::key) */
    public static String key(String guard, Long accountId, String input, String ip) {
        String subject = accountId != null ? "id:" + accountId : "input:" + input.toLowerCase(java.util.Locale.ROOT);
        return "login|" + guard + "|" + subject + "|" + ip;
    }

    /** 막혀 있으면 안내 문구, 아니면 null */
    public String lockedMessage(String key) {
        Entry e = entries.get(key);
        long now = System.currentTimeMillis();
        if (e == null || e.expiresAtMs <= now || e.hits < MAX_ATTEMPTS) {
            return null;
        }
        long minutes = (long) Math.ceil(Math.ceil((e.expiresAtMs - now) / 1000.0) / 60.0);
        return "로그인 시도 횟수를 초과했습니다. " + minutes + "분 후 다시 시도해주세요.";
    }

    public void hit(String key) {
        long now = System.currentTimeMillis();
        entries.compute(key, (k, old) -> old == null || old.expiresAtMs <= now
                ? new Entry(now + DECAY_SECONDS * 1000L, 1) : new Entry(old.expiresAtMs, old.hits + 1));
    }

    public void clear(String key) {
        entries.remove(key);
    }
}
