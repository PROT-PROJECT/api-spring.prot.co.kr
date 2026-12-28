package kr.co.prot.api.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 오래된 기록 정리의 기준 시각 (PHP Prunable 모델, JwtBlacklistStorage::prune, queue:prune-failed 와 같은 경계). 표를 비우고 시험한다 */
@SpringBootTest
@org.springframework.transaction.annotation.Transactional   // 각 시험이 끝나면 되돌려 DB 에 남은 기록(개발 DB 의 오래된 알림 등)이 지워지지 않게 한다
class PruneCommandsTest {

    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String[] TABLES = {"notifications", "location_usages", "contact_verifications", "client_errors", "center_app_usages", "app_install_clicks", "app_installs", "jwt_blacklists", "failed_jobs"};

    @Autowired JdbcClient jdbc;
    @Autowired PruneCommands prune;

    @BeforeEach
    void clear() {
        for (String t : TABLES) {
            jdbc.sql("delete from " + t).update();
        }
    }

    long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }

    LocalDateTime now() {
        return LocalDateTime.now(SEOUL).withNano(0);
    }

    @Test
    void notificationsKeepThirtyDays() {
        LocalDateTime n = now();
        for (LocalDateTime t : List.of(n.minusDays(30).minusMinutes(1), n.minusDays(40), n.minusDays(30).plusMinutes(1), n.minusDays(29), n)) {
            jdbc.sql("insert into notifications (account_type, account_id, type, title, message, created_at, updated_at) values ('user', 1, 'T', 't', 'm', :t, :t)").param("t", t).update();
        }
        prune.pruneNotifications();
        assertEquals(3, count("notifications"));
    }

    @Test
    void notificationsBeyondOneChunkAreAllDeleted() {
        jdbc.sql("insert into notifications (account_type, account_id, type, title, message, created_at, updated_at) values ('user', 1, 'T', 't', 'm', :t, :t)").param("t", now().minusDays(45)).update();
        for (int i = 0; i < 11; i++) {   // 두 배씩 불려 2048건 (1000개씩 지우는 판을 세 번 돈다)
            jdbc.sql("insert into notifications (account_type, account_id, type, title, message, created_at, updated_at) select account_type, account_id, type, title, message, created_at, updated_at from notifications").update();
        }
        assertEquals(2048, count("notifications"));
        prune.pruneNotifications();
        assertEquals(0, count("notifications"));
    }

    @Test
    void logsUseTheirOwnCutoffs() {
        LocalDateTime n = now();
        LocalDate today = LocalDate.now(SEOUL);
        // 6개월, 3개월은 달 끝으로 맞춘다(subMonthsNoOverflow). 한계 앞뒤 1분
        for (LocalDateTime t : List.of(n.minusMonths(6).minusMinutes(1), n.minusMonths(6).plusMinutes(1))) {
            jdbc.sql("insert into location_usages (account_type, account_id, type, created_at, updated_at) values ('user', 1, 'A', :t, :t)").param("t", t).update();
        }
        for (LocalDateTime t : List.of(n.minusMonths(3).minusMinutes(1), n.minusMonths(3).plusMinutes(1))) {
            jdbc.sql("insert into client_errors (created_at, updated_at) values (:t, :t)").param("t", t).update();
        }
        // 인증번호는 만든 시각이 아니라 updated_at 이 하루 지난 것
        jdbc.sql("insert into contact_verifications (account_type, contact, code, created_at, updated_at) values ('user', '01000000001', '1', :c, :u), ('user', '01000000002', '1', :c, :n)")
                .param("c", n.minusDays(3)).param("u", n.minusDays(1).minusMinutes(1)).param("n", n).update();
        // 날짜 기준은 오늘 0시에서 30일 전: 그보다 이른 것만 지운다 (딱 0시는 남긴다)
        jdbc.sql("set foreign_key_checks = 0").update();   // 센터와 회원 행을 따로 만들지 않고 번호만 넣는다 (이 시험의 연결만)
        for (int d : new int[] {31, 30, 29}) {
            jdbc.sql("insert into center_app_usages (center_id, center_user_id, platform, used_on, created_at, updated_at) values (1, :u, 'IOS', :d, now(), now())").param("u", d).param("d", today.minusDays(d)).update();
        }
        jdbc.sql("set foreign_key_checks = 1").update();
        LocalDateTime midnight = today.atStartOfDay().minusDays(30);
        for (LocalDateTime t : List.of(midnight.minusSeconds(1), midnight, midnight.plusSeconds(1))) {
            jdbc.sql("insert into app_install_clicks (device_os, created_at, updated_at) values ('IOS', :t, :t)").param("t", t).update();
            jdbc.sql("insert into app_installs (platform, created_at, updated_at) values ('IOS', :t, :t)").param("t", t).update();
        }
        prune.pruneLogs();
        assertEquals(1, count("location_usages"));
        assertEquals(1, count("client_errors"));
        assertEquals(1, count("contact_verifications"));
        assertEquals(2, count("center_app_usages"));
        assertEquals(2, count("app_install_clicks"));
        assertEquals(2, count("app_installs"));
    }

    @Test
    void expiredBlacklistAndOldFailedJobsGo() {
        LocalDateTime n = now();
        jdbc.sql("insert into jwt_blacklists (jti, valid_until, expires_at) values ('a', 1, :p), ('b', 1, :f), ('c', null, null)").param("p", n.minusMinutes(1)).param("f", n.plusMinutes(1)).update();
        prune.pruneJwtBlacklist();
        assertEquals(List.of("b", "c"), jdbc.sql("select jti from jwt_blacklists order by jti").query(String.class).list());
        for (LocalDateTime t : List.of(n.minusDays(30).minusMinutes(1), n.minusDays(30).plusMinutes(1), n.minusDays(1))) {
            jdbc.sql("insert into failed_jobs (uuid, connection, queue, payload, exception, failed_at) values (uuid(), 'db', 'q', '{}', 'x', :t)").param("t", t).update();
        }
        prune.pruneFailedJobs();
        assertEquals(2, count("failed_jobs"));
    }

    @Test
    void monthSubtractionClampsToMonthEndLikeCarbonNoOverflow() {
        assertEquals(LocalDate.of(2027, 2, 28), LocalDate.of(2027, 8, 31).minusMonths(6));
        assertEquals(LocalDate.of(2027, 2, 28), LocalDate.of(2027, 5, 31).minusMonths(3));
    }
}
