package kr.co.prot.api.scheduler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import kr.co.prot.api.common.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * PHP Console\Kernel 의 오래된 기록 정리 (Prunable 모델, JwtBlacklistStorage::prune, queue:prune-failed). 시각도 Kernel 그대로.
 * 기준 시각은 PHP 처럼 앱(서울) 시계로 만들어 문자열로 비교한다 (timestamp 칸도 PHP 와 같은 값으로 읽힌다). 행을 하나씩 모델로 지우지 않고 한 번에 지운다 (MassPrunable 과 같다).
 * prot.scheduler.enabled=true 일 때만 돈다 (PHP 크론이 계속 도는 동안은 켜지 않는다)
 */
@Component
public class PruneCommands {

    private static final Logger LOG = LoggerFactory.getLogger(PruneCommands.class);
    private static final String ZONE = "Asia/Seoul";
    private static final int CHUNK = 1000;

    private final JdbcClient jdbc;

    public PruneCommands(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    private static LocalDateTime today() {
        return LocalDate.now(Dates.SEOUL).atStartOfDay();
    }

    /** 조건에 맞는 행이 없어질 때까지 1000개씩 지운다 (PHP 의 MassPrunable, prune-failed 와 같은 방식). 지운 수를 돌려준다 */
    private long deleteWhere(String table, String where, Object cutoff) {
        long total = 0;
        int deleted;
        do {
            deleted = jdbc.sql("delete from " + table + " where " + where + " limit " + CHUNK).param("c", cutoff).update();
            total += deleted;
        } while (deleted == CHUNK);
        LOG.info("{} 정리: {}건", table, total);
        return total;
    }

    /** model:prune --model=Notification (매일 04:00) — 30일이 지난 알림 */
    @Scheduled(cron = "0 0 4 * * *", zone = ZONE)
    public void pruneNotifications() {
        deleteWhere("notifications", "created_at < :c", now().minusDays(30));
    }

    /** model:prune --model=LocationUsage, ContactVerification, ClientError, CenterAppUsage, AppInstallClick, AppInstall (매일 04:10) */
    @Scheduled(cron = "0 10 4 * * *", zone = ZONE)
    public void pruneLogs() {
        LocalDateTime now = now();
        deleteWhere("location_usages", "created_at < :c", now.minusMonths(6));     // subMonthsNoOverflow 처럼 달 끝으로 맞춘다
        deleteWhere("contact_verifications", "updated_at < :c", now.minusDays(1));
        deleteWhere("client_errors", "created_at < :c", now.minusMonths(3));
        deleteWhere("center_app_usages", "used_on < :c", today().minusDays(30).toLocalDate());
        deleteWhere("app_install_clicks", "created_at < :c", today().minusDays(30));
        deleteWhere("app_installs", "created_at < :c", today().minusDays(30));
    }

    /** jwt-blacklist-prune (매일 04:20) — 만료된 로그아웃 토큰 기록 */
    @Scheduled(cron = "0 20 4 * * *", zone = ZONE)
    public void pruneJwtBlacklist() {
        deleteWhere("jwt_blacklists", "expires_at < :c", now());
    }

    /** queue:prune-failed --hours=720 (daily, 00:00) — 30일이 지난 실패한 작업 */
    @Scheduled(cron = "0 0 0 * * *", zone = ZONE)
    public void pruneFailedJobs() {
        deleteWhere("failed_jobs", "failed_at < :c", now().minusHours(30 * 24));
    }
}
