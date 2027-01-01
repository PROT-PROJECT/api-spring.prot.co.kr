package kr.co.prot.api.scheduler;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.SafeLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * PHP Console\ReapplyErasures (accounts:reapply-erasures). DB 백업을 되살린 뒤 손으로 돌린다. 예약 작업에 넣지 않는다.
 * java -jar app.jar --prot.erasures.run=list|apply|record (웹 포트와 정기 작업은 켜지 않는다)
 * list 는 다시 지울 계정 수만 보고, apply 가 지운다. record 는 이미 지운 계정을 DB 에서 읽어 목록에 채운다 (복원 전에 돌린다)
 */
@Component
public class ErasureReapplier implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ErasureReapplier.class);
    private static final int REJOIN_BLOCKED_DAYS = 7;

    /** found: 되살아난 계정, erased: 다 지운 계정, waiting: 처리 전 신고가 있어 일부를 남긴 계정, failed: 지우지 못한 계정 */
    record Result(int found, int erased, int waiting, int failed) {
    }

    private final JdbcClient jdbc;
    private final ErasureLedger ledger;
    private final WithdrawnAccountEraser eraser;
    private final ConfigurableApplicationContext context;
    private final String mode;

    ErasureReapplier(JdbcClient jdbc, ErasureLedger ledger, WithdrawnAccountEraser eraser, ConfigurableApplicationContext context, @Value("${prot.erasures.run:}") String mode) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.eraser = eraser;
        this.context = context;
        this.mode = mode;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (mode.isBlank()) {
            return;
        }
        int code = 1;
        try {
            if (mode.equals("record")) {
                code = recordErased() == 0 ? 0 : 1;
            } else if (mode.equals("list") || mode.equals("apply")) {
                Result result = reapply(mode.equals("apply"));
                LOG.info("다시 지울 계정 {}건, 지움 {}건, 신고 처리 대기 {}건, 실패 {}건", result.found(), result.erased(), result.waiting(), result.failed());
                code = result.failed() == 0 && result.waiting() == 0 ? 0 : 1;
            } else {
                LOG.error("prot.erasures.run 은 list, apply, record 중 하나입니다");
            }
        } catch (RuntimeException e) {
            LOG.error("지운 계정 다시 지우기 실패", SafeLog.scrub(e));
        }
        int exit = code;
        System.exit(SpringApplication.exit(context, () -> exit));
    }

    /** 목록에 남기지 못한 계정 수 */
    int recordErased() {
        int failed = 0;
        for (String type : List.of("user", "trainer", "owner")) {
            for (Map<String, Object> a : jdbc.sql("select id, created_at, personal_info_erased_at from " + type + "s where deleted_at is not null and personal_info_erased_at is not null order by id").query().listOfRows()) {
                if (!ledger.record(type, ((Number) a.get("id")).longValue(), ErasureLedger.time(a.get("created_at")), ErasureLedger.time(a.get("personal_info_erased_at")))) {
                    failed++;
                }
            }
        }
        return failed;
    }

    Result reapply(boolean apply) {
        int found = 0;
        int erased = 0;
        int waiting = 0;
        int failed = 0;
        for (ErasureLedger.Entry entry : ledger.entries()) {
            String table = entry.type() + "s";
            Map<String, Object> account = find(table, entry.id());
            // 없는 계정, 번호만 같고 만든 시각이 다른 계정(복원 뒤 새로 쓰인 번호), 이미 지워진 계정은 둔다
            if (account == null || account.get("created_at") == null || ErasureLedger.epoch(ErasureLedger.time(account.get("created_at"))) != entry.createdAt() || account.get("personal_info_erased_at") != null) {
                continue;
            }
            found++;
            LOG.info("{} {}", entry.type(), entry.id());
            if (!apply) {
                continue;
            }
            try {
                // 탈퇴하기 전 백업으로 돌아갔으면 다시 탈퇴시킨다. 복구 기간이 지난 시각으로 두어 되살릴 수 없게 한다
                LocalDateTime deletedAt = entry.erasedAt().minusDays(REJOIN_BLOCKED_DAYS);
                jdbc.sql("update " + table + " set deleted_at = :d, updated_at = :now where id = :id and (deleted_at is null or deleted_at > :d)")
                        .param("d", deletedAt).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).param("id", entry.id()).update();
                if (entry.type().equals("owner")) {
                    // 직접 탈퇴 표시가 있어야 매일 삭제가 다시 고른다 (신고로 남긴 것이 있으면 처리 뒤에 지운다)
                    jdbc.sql("update owners set withdrawn_at = :d where id = :id and withdrawn_at is null").param("d", deletedAt).param("id", entry.id()).update();
                }
                eraser.eraseAgain(entry.type(), find(table, entry.id()));
                // 처리 전 신고가 있는 대화의 메시지는 남기고 지움 표시를 하지 않는다. 신고를 처리하면 매일 삭제가 마저 지운다
                if (find(table, entry.id()).get("personal_info_erased_at") == null) {
                    LOG.warn("신고 처리 대기로 일부를 남김 type={} id={}", entry.type(), entry.id());
                    waiting++;
                } else {
                    erased++;
                }
            } catch (RuntimeException e) {
                LOG.error("다시 지우지 못함 type={} id={}", entry.type(), entry.id(), SafeLog.scrub(e));
                failed++;
            }
        }
        return new Result(found, erased, waiting, failed);
    }

    private Map<String, Object> find(String table, long id) {
        return jdbc.sql("select * from " + table + " where id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
    }
}
