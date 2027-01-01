package kr.co.prot.api.trainer;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP CenterTrainer 모델의 소속 규칙 — 지금 센터 다시 정하기, 퇴사나 삭제를 막는 이유. 트레이너 행을 잡은 트랜잭션 안에서 부른다 */
@Component
public class CenterTrainerService {

    private final JdbcClient jdbc;
    private final CenterService centers;

    public CenterTrainerService(JdbcClient jdbc, CenterService centers) {
        this.jdbc = jdbc;
        this.centers = centers;
    }

    /** CenterTrainer::reassignCurrentCenter — 지금 센터가 아직 쓸 수 있으면 두고, 아니면 쓸 수 있는 활동중 센터, 그다음 지금 센터, 그다음 활동중 아무 센터 */
    public void reassignCurrentCenter(long trainerId) {
        Long current = jdbc.sql("select center_id from trainers where id = :id").param("id", trainerId)
                .query((rs, n) -> { long v = rs.getLong("center_id"); return rs.wasNull() ? null : v; }).optional().orElse(null);
        Long currentWorking = current == null ? null : jdbc.sql("""
                select ct.center_id from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null
                where ct.center_id = :c and ct.trainer_id = :t and ct.status != 'RESIGNED' limit 1""")
                .param("c", current).param("t", trainerId).query(Long.class).optional().orElse(null);
        if (currentWorking != null && centers.isUsable(currentWorking)) {
            return;
        }
        List<Long> actives = jdbc.sql("""
                select ct.center_id from center_trainers ct join centers c on c.id = ct.center_id and c.deleted_at is null
                where ct.trainer_id = :t and ct.status = 'ACTIVE' order by ct.created_at desc, ct.id desc""")
                .param("t", trainerId).query(Long.class).list();
        Long next = actives.stream().filter(centers::isUsable).findFirst().orElse(currentWorking != null ? currentWorking : actives.isEmpty() ? null : actives.get(0));
        jdbc.sql("update trainers set updated_at = if(center_id <=> :c, updated_at, :now), center_id = :c where id = :id")
                .param("c", next, java.sql.Types.BIGINT).param("now", LocalDateTime.now(Dates.SEOUL)).param("id", trainerId).update();
    }

    public boolean hasUnfinishedLesson(long centerId, long trainerId) {
        return jdbc.sql("select count(*) from lessons where center_id = :c and trainer_id = :t and status in ('SCHEDULED', 'IN_PROGRESS')")
                .param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
    }

    public boolean hasAwaitingBooking(long centerId, long trainerId) {
        return jdbc.sql("select count(*) from pt_bookings where center_id = :c and trainer_id = :t and status = 'PENDING' and scheduled_started_at > :now")
                .param("c", centerId).param("t", trainerId).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).query(Long.class).single() > 0;
    }

    public boolean hasUnfinishedTicket(long centerId, long trainerId) {
        LocalDate yesterday = LocalDate.now(Dates.SEOUL).minusDays(1);
        return jdbc.sql("""
                select count(*) from pt_tickets t where t.center_id = :c and t.trainer_id = :tr and t.deleted_at is null
                  and t.refunded_at is null and t.expired_on > :d
                  and (select count(*) from lessons l where l.pt_ticket_id = t.id and (l.status != 'CANCELED' or l.is_late_canceled = 1)) < t.lesson_count
                  and exists (select 1 from center_users cu where cu.id = t.center_user_id and cu.deleted_at is null)""")
                .param("c", centerId).param("tr", trainerId).param("d", yesterday).query(Long.class).single() > 0;
    }

    /** CenterTrainer::getResignRejectedMessage */
    public String resignRejectedMessage(long centerId, long trainerId) {
        if (hasUnfinishedLesson(centerId, trainerId)) {
            return "예정된 수업이 있어 퇴사로 바꿀 수 없습니다.";
        }
        if (hasAwaitingBooking(centerId, trainerId)) {
            return "대기 중인 예약 신청이 있어 퇴사로 바꿀 수 없습니다.";
        }
        return null;
    }

    public static final String CONSENT_WITHDRAWN = "트레이너가 개인정보 제공 동의를 철회한 소속이라 되돌릴 수 없습니다. 지점 대표가 트레이너 목록에서 삭제한 뒤 트레이너가 헬스장 코드로 다시 등록해야 합니다.";

    /** CenterTrainer::hasWithdrawnConsent — 이 지점 제공 동의의 가장 최근 기록이 철회됐는지 */
    public boolean hasWithdrawnConsent(long centerId, long trainerId) {
        return jdbc.sql("select withdrawn_at is not null from consent_records where account_type = 'trainer' and account_id = :t and document = 'CENTER_THIRD_PARTY' and center_id = :c order by id desc limit 1")
                .param("t", trainerId).param("c", centerId).query(Boolean.class).optional().orElse(false);
    }

    public Map<String, Object> row(long centerTrainerId) {
        return jdbc.sql("select * from center_trainers where id = :id").param("id", centerTrainerId).query().listOfRows().stream().findFirst().orElse(null);
    }
}
