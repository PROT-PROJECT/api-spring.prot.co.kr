package kr.co.prot.api.scheduler;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.SafeLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHP Models\CheckInRetention + check-ins:purge-retained. 탈퇴한 회원의 개인정보를 지울 때 지점마다 이름과 입장 시각(퇴장 시각이 있으면 그것까지)만
 * check_in_retentions 로 옮기고 원본 출석은 지운다. 이 표에는 회원, 명부로 이어지는 칸이 없다. 명부(center_users)에는 마지막 방문일(last_visited_on) 한 값만 남긴다.
 * 보관 일수는 환경 변수 CHECK_IN_RETENTION_DAYS (PHP config retention.check_in_days 와 같은 값을 준다) 하나고, 지나면 매일 지운다
 */
@Component
public class CheckInRetention {

    private static final Logger LOG = LoggerFactory.getLogger(CheckInRetention.class);
    private static final int CHUNK = 500;
    private static final int DELETE_CHUNK = 1000;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final String daysSetting;

    public CheckInRetention(JdbcClient jdbc, TransactionTemplate tx, @Value("${CHECK_IN_RETENTION_DAYS:}") String daysSetting) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.daysSetting = daysSetting;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    /**
     * 이 명부 행들의 출석을 옮기고 원본을 지운다. 묶음마다 트랜잭션 안에서 원본을 잠그고 다시 읽어, 동시에 도는 다른 실행이나 관리자 수정과 겹쳐도
     * 남아 있는 행만 옮긴다. 옮긴 수와 지운 수가 다르면 되돌린다
     */
    void separate(List<Long> centerUserIds) {
        if (centerUserIds.isEmpty()) {
            return;
        }
        LocalDateTime archivedAt = now();
        long last = 0;
        while (true) {
            List<Long> ids = jdbc.sql("select id from check_ins where center_user_id in (:u) and id > :last order by id limit " + CHUNK)
                    .param("u", centerUserIds).param("last", last).query(Long.class).list();
            if (ids.isEmpty()) {
                return;
            }
            last = ids.get(ids.size() - 1);
            tx.executeWithoutResult(status -> move(ids, archivedAt));
        }
    }

    private void move(List<Long> ids, LocalDateTime archivedAt) {
        // 첫 문장이 원본 행 잠금이다
        List<Map<String, Object>> rows = jdbc.sql("select id, center_user_id, date_format(checked_in_at, '%Y-%m-%d') as visited_on from check_ins where id in (:ids) order by id for update")
                .param("ids", ids).query().listOfRows();
        if (rows.isEmpty()) {
            return;
        }
        List<Object> locked = rows.stream().map(r -> r.get("id")).toList();
        // 자동으로 닫은 퇴장 시각은 실제 퇴장이 아니라 남기지 않는다
        // 한 줄씩 넣는다. 여러 줄 insert ... select 는 MySQL 이 번호를 건너뛰어 PHP 와 id 가 달라진다
        int kept = 0;
        for (Object id : locked) {
            kept += jdbc.sql("insert into check_in_retentions (center_id, name, checked_in_at, checked_out_at, archived_at)"
                            + " select c.center_id, cu.name, c.checked_in_at, if(c.is_auto_checked_out = 1, null, c.checked_out_at), :at from check_ins c join center_users cu on cu.id = c.center_user_id"
                            + " where c.id = :id")
                    .param("at", archivedAt).param("id", id).update();
        }
        int deleted = jdbc.sql("delete from check_ins where id in (:ids)").param("ids", locked).update();
        if (kept != rows.size() || deleted != rows.size()) {
            throw new IllegalStateException("분리 보관한 출석 수와 지운 원본 수가 다릅니다.");
        }
        // 마지막 방문일은 앞으로만 옮긴다 (rows 는 id 순이라 명부마다 가장 늦은 날이 남는다)
        for (Map<String, Object> r : rows) {
            jdbc.sql("update center_users set last_visited_on = :d where id = :id and (last_visited_on is null or last_visited_on < :d)")
                    .param("d", r.get("visited_on")).param("id", r.get("center_user_id")).update();
        }
    }

    /** check-ins:purge-retained (매일 05:30) */
    @Scheduled(cron = "0 30 5 * * *", zone = "Asia/Seoul")
    public void purgeScheduled() {
        try {
            purge();
        } catch (RuntimeException e) {
            LOG.error("check-ins:purge-retained 실패", SafeLog.scrub(e));
        }
    }

    /** 보관 기간이 지난 행을 지우고, 명부의 마지막 방문일도 지운다. 보관 일수가 잘못됐으면 아무것도 지우지 않고 예외를 낸다 */
    void purge() {
        LocalDateTime cutoff = now().minusDays(days());
        int deleted;
        do {
            deleted = jdbc.sql("delete from check_in_retentions where archived_at < :c limit " + DELETE_CHUNK).param("c", cutoff).update();
        } while (deleted == DELETE_CHUNK);
        // 방문일 기준으로 세므로 보관분보다 며칠 먼저 사라질 수 있다
        jdbc.sql("update center_users set last_visited_on = null where last_visited_on is not null and last_visited_on < :d").param("d", cutoff.toLocalDate()).update();
    }

    // 값이 없거나 비어 있으면 365일이고, 있는데 양의 정수가 아니면 막는다 (잘못된 설정으로 곧바로 지우지 않게)
    private long days() {
        String v = daysSetting.strip();
        if (v.isEmpty()) {
            return 365;
        }
        if (!v.matches("\\+?[1-9]\\d{0,8}")) {
            throw new IllegalStateException("보관 일수(CHECK_IN_RETENTION_DAYS)는 1 이상의 정수여야 합니다.");
        }
        return Long.parseLong(v.replaceFirst("^\\+", ""));
    }
}
