package kr.co.prot.api.consent;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.pthealth.PtHealthRecords;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 지점별 개인정보 제공 동의 철회 (회원). 동의 기록에 철회 시각을 남기고 그 지점 명부 행과 회원의 연결을 끊는다.
 * 그 지점의 PT 건강정보는 지우고 PT_HEALTH 동의도 철회한다. 명부 행(지점이 보관하는 기록)은 지우지 않고 원래 계정을 withdrawn_user_id 에 남긴다. 다시 연결하는 것은 기존 POST /api/center-users (동의 포함) 그대로이며, 원래 계정만 이 행을 이어받는다
 */
@RestController
class CenterConsentController {

    static final String NOT_LINKED = "연동된 헬스장이 아닙니다.";
    static final String UPCOMING = "예정된 수업이나 예약 신청이 있어 철회할 수 없어요. 먼저 취소해 주세요.";
    static final String UNCONFIRMED = "확인하지 않은 수업이 있어 철회할 수 없어요. 수업을 확인하거나 이의를 제기한 뒤에 철회해 주세요.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final PtHealthRecords health;

    CenterConsentController(JdbcClient jdbc, TransactionTemplate tx, PtHealthRecords health) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.health = health;
    }

    @PostMapping("/api/center-users/{centerId}/withdraw-consent")
    Map<String, Object> withdraw(@PathVariable("centerId") String idText) {
        Account account = CurrentAccount.get().orElseThrow();
        if (!idText.matches("\\d{1,18}")) {
            throw new FailedException(NOT_LINKED);
        }
        long centerId = Long.parseLong(idText);
        long userId = account.id();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
        String rejected = tx.execute(st -> {
            // 회원 행, 명부 행 순서로 잠근다 (앱에서 센터를 고르는 요청과 같은 순서)
            jdbc.sql("select id from users where id = :u for update").param("u", userId).query(Long.class).list();
            List<Long> rows = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null order by id for update").param("c", centerId).param("u", userId).query(Long.class).list();
            if (rows.isEmpty()) {
                return NOT_LINKED;
            }
            // 건강정보는 이용권 → 기록 순서로 잠근다 (동의 API 와 같은 순서). 잠금 읽기는 아래 일반 SELECT 보다 먼저 한다
            jdbc.sql("select t.id from pt_tickets t join center_users cu on cu.id = t.center_user_id where t.center_id = :c and cu.user_id = :u order by t.id for update").param("c", centerId).param("u", userId).query(Long.class).list();
            List<Map<String, Object>> records = jdbc.sql("select * from pt_health_records where user_id = :u and center_id = :c order by id for update").param("u", userId).param("c", centerId).query().listOfRows();
            long upcoming = jdbc.sql("select (select count(*) from lessons where center_user_id in (:cu) and status in ('SCHEDULED', 'IN_PROGRESS')) + (select count(*) from pt_bookings where center_user_id in (:cu) and status = 'PENDING')")
                    .param("cu", rows).query(Long.class).single();
            if (upcoming > 0) {
                return UPCOMING;
            }
            // 끝난 수업을 회원이 아직 확인하지 않았으면 철회 뒤에는 확인도 이의 제기도 못 하므로 먼저 처리하게 한다
            if (jdbc.sql("select count(*) from lessons where center_user_id in (:cu) and status = 'COMPLETED' and member_confirm_status = 'PENDING'").param("cu", rows).query(Long.class).single() > 0) {
                return UNCONFIRMED;
            }
            jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = 'user' and account_id = :u and document = 'CENTER_THIRD_PARTY' and center_id = :c and withdrawn_at is null")
                    .param("now", now).param("u", userId).param("c", centerId).update();
            for (Map<String, Object> record : records) {
                health.deleteAndWithdraw(record);
                health.logAccess(((Number) record.get("pt_ticket_id")).longValue(), "user", userId, "DELETE");
            }
            // 연결을 끊되 원래 계정을 남긴다. 그 계정이 다시 동의할 때만 이 행(이전 기록)을 이어 쓰고, 다른 계정은 새 명부를 받는다
            jdbc.sql("update center_users set withdrawn_user_id = user_id, user_id = null, linked_at = null, updated_at = :now where id in (:cu)").param("now", now).param("cu", rows).update();
            // 내 현재 지점이 이 지점이었으면 연결이 남은 다른 지점으로, 없으면 비운다
            Long other = jdbc.sql("select center_id from center_users where user_id = :u and deleted_at is null and center_id <> :c order by linked_at desc, id desc limit 1").param("u", userId).param("c", centerId).query(Long.class).optional().orElse(null);
            jdbc.sql("update users set updated_at = :now, center_id = :o where id = :u and center_id = :c").param("now", now).param("o", other, java.sql.Types.BIGINT).param("u", userId).param("c", centerId).update();
            return null;
        });
        if (rejected != null) {
            throw new FailedException(rejected);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("center_id", centerId);
        data.put("withdrawn_at", Dates.plain(now));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("data", data);
        out.put("message", "성공적으로 처리되었습니다.");
        return out;
    }
}
