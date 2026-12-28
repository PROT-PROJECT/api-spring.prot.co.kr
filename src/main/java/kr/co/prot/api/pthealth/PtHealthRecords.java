package kr.co.prot.api.pthealth;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.LaravelCrypt;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PHP PtHealthRecord — PT 건강정보. 값(pain_parts, avoid_moves, intensity_notes)은 Laravel 암호화(APP_KEY)로 저장하므로 PHP 와 Spring 이 서로의 값을 읽고 쓴다.
 * 값은 로그, 응답 밖, 예외 메시지에 남기지 않는다 (접근 기록에는 누가 언제 무엇을 했는지만 남긴다).
 */
@Component
public class PtHealthRecords {

    public static final List<String> FIELDS = List.of("pain_parts", "avoid_moves", "intensity_notes");

    /**
     * PtTicket::scopeInContract (별칭 t): 환불하지 않았고 만료 전이며, 남은 횟수가 있거나 아직 끝나지 않은 수업이 있다. :today 를 묶어 쓴다.
     * 횟수를 쓴 수업은 취소가 아니거나 늦은 취소 수업이다 (Lesson::scopeUsesTicket)
     */
    public static String inContract(String t) {
        return " " + t + ".refunded_at is null and " + t + ".expired_on >= :today and ("
                + "(select count(*) from lessons ul where ul.pt_ticket_id = " + t + ".id and (ul.status != 'CANCELED' or ul.is_late_canceled = 1)) < " + t + ".lesson_count"
                + " or " + t + ".id in (select ol.pt_ticket_id from lessons ol where ol.status in ('SCHEDULED', 'IN_PROGRESS') and ol.pt_ticket_id is not null)) ";
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final LaravelCrypt crypt;

    public PtHealthRecords(JdbcClient jdbc, TransactionTemplate tx, LaravelCrypt crypt) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.crypt = crypt;
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(Dates.SEOUL).withNano(0);
    }

    /** 키가 없으면 NotInSpringException (501 이라 앞단이 PHP 로 되돌린다). 값을 읽거나 쓰기 전에 부른다 */
    public void requireKey() {
        crypt.encryptString("");
    }

    /** 행의 암호화된 세 칸을 풀어 넣은 사본 (없는 칸은 null) */
    public Map<String, String> values(Map<String, Object> record) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String f : FIELDS) {
            Object v = record.get(f);
            out.put(f, v == null ? null : crypt.decryptString(v.toString()));
        }
        return out;
    }

    public String encrypt(String plain) {
        return plain == null ? null : crypt.encryptString(plain);
    }

    /** PtHealthRecord::logAccess — 값은 남기지 않는다 */
    public void logAccess(long ptTicketId, String accountType, long accountId, String action) {
        jdbc.sql("insert into pt_health_access_logs (pt_ticket_id, account_type, account_id, action, created_at) values (:t, :ct, :ci, :a, :now)")
                .param("t", ptTicketId).param("ct", accountType).param("ci", accountId).param("a", action).param("now", now()).update();
    }

    /** PtHealthRecord::deleteAndWithdraw — 지우고, 같은 지점의 다른 이용권에 남은 기록이 없으면 동의 내역도 철회로 남긴다 (호출하는 쪽의 트랜잭션 안) */
    public void deleteAndWithdraw(Map<String, Object> record) {
        long id = ((Number) record.get("id")).longValue();
        long userId = ((Number) record.get("user_id")).longValue();
        long centerId = ((Number) record.get("center_id")).longValue();
        // 같은 회원, 지점의 기록을 먼저 id 순으로 잠근다. 마지막 두 기록이 동시에 지워져도 서로 상대 행을 보고 철회를 빠뜨리지 않는다 (호출하는 쪽이 이용권을 먼저 잠그므로 이용권 → 기록 순서)
        jdbc.sql("select id from pt_health_records where user_id = :u and center_id = :c order by id for update").param("u", userId).param("c", centerId).query().listOfRows();
        jdbc.sql("delete from pt_health_records where id = :id").param("id", id).update();
        long left = jdbc.sql("select count(*) from pt_health_records where user_id = :u and center_id = :c").param("u", userId).param("c", centerId).query(Long.class).single();
        if (left == 0) {
            LocalDateTime now = now();
            jdbc.sql("update consent_records set withdrawn_at = :now, updated_at = :now where account_type = 'user' and account_id = :u and document = 'PT_HEALTH' and center_id = :c and withdrawn_at is null"
                    + " and exists (select 1 from users where id = :u)")
                    .param("now", now).param("u", userId).param("c", centerId).update();
        }
    }

    /** pt-health:purge — 계약이 끝난(또는 지워진) 이용권의 건강정보를 지운다. 지운 개수를 돌려준다 */
    public int purge() {
        String expiredWhere = " not exists (select 1 from pt_tickets t where t.id = r.pt_ticket_id and t.deleted_at is null and" + inContract("t") + ")";
        List<Map<String, Object>> expired = jdbc.sql("select r.id, r.pt_ticket_id from pt_health_records r where" + expiredWhere)
                .param("today", now().toLocalDate()).query().listOfRows();
        int n = 0;
        for (Map<String, Object> r : expired) {
            // lock-order-ok: 이용권 행을 먼저 잠근 뒤에 읽는 재확인이다. 기록 행은 이용권을 잠근 쪽만 지우므로 그 사이에 바뀌지 않고, 이어서 deleteAndWithdraw 가 기록 행을 id 순으로 잠근다
            Integer done = tx.execute(status -> {
                // 첫 문장이 이용권 행 잠금이다 (동의 API 와 같은 이용권 → 기록 순서). 잠근 뒤 계약이 되살아났거나 다른 쪽이 먼저 지웠는지 다시 본다
                jdbc.sql("select id from pt_tickets where id = :t for update").param("t", r.get("pt_ticket_id")).query().listOfRows();
                List<Map<String, Object>> still = jdbc.sql("select r.* from pt_health_records r where r.id = :id and" + expiredWhere)
                        .param("id", r.get("id")).param("today", now().toLocalDate()).query().listOfRows();
                if (still.isEmpty()) {
                    return 0;
                }
                deleteAndWithdraw(still.get(0));
                return 1;
            });
            n += done == null ? 0 : done;
        }
        return n;
    }
}
