package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * PHP RecordAppUsage: 회원이 앱을 쓴 날을 센터 단위로 남긴다 (center_app_usages, 하루 한 번). 응답이 끝난 뒤에 남긴다.
 * 앱이 보낸 플랫폼(X-Client-Platform: IOS, ANDROID, WEB)과 지금 센터(X-Center-Id, 없으면 저장된 센터)가 있을 때만, 그 센터의 명부에 있고
 * 이용할 수 있는 센터일 때만 남긴다. 같은 날 같은 회원·센터·플랫폼은 한 번만 쓴다 (PHP 는 캐시, 여기는 메모리 + 유니크 키)
 */
@Component
public class UserRouteAccess implements HandlerInterceptor {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final List<String> PLATFORMS = List.of("IOS", "ANDROID", "WEB");

    private final JdbcClient jdbc;
    // "센터:회원:플랫폼" -> 남긴 날. 날이 바뀌면 값이 달라져 다시 남긴다
    private final Map<String, LocalDate> recorded = new ConcurrentHashMap<>();

    public UserRouteAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        CurrentAccount.get().filter(a -> a.type() == AccountType.USER).ifPresent(user -> {
            String platform = request.getHeader("X-Client-Platform");
            if (platform == null || !PLATFORMS.contains(platform)) {
                return;
            }
            Long centerId = currentCenterId(user.id(), request.getHeader("X-Center-Id"));
            if (centerId != null && centerId > 0) {
                record(user.id(), centerId, platform);
            }
        });
    }

    // HasCurrentCenter::getCurrentCenterId — 화면이 보낸 센터, 보내지 않았으면 저장된 센터. 쓸 수 있는 센터인지는 record 가 본다
    private Long currentCenterId(long userId, String header) {
        if (header != null && !header.isEmpty()) {
            String v = header.trim();
            return v.matches("[+-]?(0|[1-9]\\d{0,17})") ? Long.parseLong(v.replaceFirst("^\\+", "")) : 0L;
        }
        return jdbc.sql("select center_id from users where id = :id").param("id", userId)
                .query((rs, n) -> { long c = rs.getLong("center_id"); return rs.wasNull() ? null : c; }).optional().orElse(null);
    }

    private void record(long userId, long centerId, String platform) {
        LocalDate today = LocalDate.now(SEOUL);
        String key = centerId + ":" + userId + ":" + platform;
        if (today.equals(recorded.get(key))) {
            return;
        }
        Long centerUserId = jdbc.sql("""
                select cu.id from center_users cu where cu.center_id = :c and cu.user_id = :u and cu.deleted_at is null
                  and exists (select 1 from centers c where c.id = cu.center_id and c.deleted_at is null
                    and exists (select 1 from center_subscriptions s where s.center_id = c.id and (
                      s.is_exempt = 1 or s.status in ('ACTIVE', 'PAST_DUE')
                      or (s.status = 'CANCEL_RESERVED' and s.period_ended_on >= :today))))
                limit 1""")
                .param("c", centerId).param("u", userId).param("today", today)
                .query(Long.class).optional().orElse(null);
        if (centerUserId == null) {
            return;
        }
        var now = java.time.LocalDateTime.now(SEOUL);
        jdbc.sql("insert ignore into center_app_usages (center_id, center_user_id, platform, used_on, created_at, updated_at) values (:c, :cu, :p, :d, :now, :now)")
                .param("c", centerId).param("cu", centerUserId).param("p", platform).param("d", today).param("now", now).update();
        recorded.put(key, today);
    }
}
