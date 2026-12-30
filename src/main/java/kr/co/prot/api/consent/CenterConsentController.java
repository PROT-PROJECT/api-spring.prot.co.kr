package kr.co.prot.api.consent;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.auth.Account;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 지점별 개인정보 제공 동의 철회 (회원). 동의 기록에 철회 시각을 남기고 그 지점 명부 행과 회원의 연결을 끊는다.
 * 명부 행(지점이 보관하는 기록)은 지우지 않는다. 다시 연결하는 것은 기존 POST /api/center-users (동의 포함) 그대로다
 */
@RestController
class CenterConsentController {

    static final String NOT_LINKED = "연동된 헬스장이 아닙니다.";
    static final String UPCOMING = "예정된 수업이나 예약 신청이 있어 철회할 수 없어요. 먼저 취소해 주세요.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    CenterConsentController(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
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
            long upcoming = jdbc.sql("select (select count(*) from lessons where center_user_id in (:cu) and status in ('SCHEDULED', 'IN_PROGRESS')) + (select count(*) from pt_bookings where center_user_id in (:cu) and status = 'PENDING')")
                    .param("cu", rows).query(Long.class).single();
            if (upcoming > 0) {
                return UPCOMING;
            }
            jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = 'user' and account_id = :u and document = 'CENTER_THIRD_PARTY' and center_id = :c and withdrawn_at is null")
                    .param("now", now).param("u", userId).param("c", centerId).update();
            jdbc.sql("update center_users set user_id = null, linked_at = null, updated_at = :now where id in (:cu)").param("now", now).param("cu", rows).update();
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
