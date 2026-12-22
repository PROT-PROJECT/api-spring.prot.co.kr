package kr.co.prot.api.booking;

import kr.co.prot.api.auth.Account;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP ApiController::getBookingCenterUserOrFail — 예약할 수 있는 트레이너인지 확인하고 지금 센터와 명부 행을 돌려준다 */
@Component
public class Bookability {

    public static final String NOT_BOOKABLE_TRAINER = "이 헬스장에서 예약할 수 없는 트레이너입니다.";

    public record Target(long trainerId, long centerId, long centerUserId) {
    }

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;

    public Bookability(CurrentCenter currentCenter, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
    }

    /** 경로의 트레이너(지운 트레이너는 404)가 지금 센터에 활동 중으로 소속된 이용 정지되지 않은 트레이너여야 한다. 아니면 403 */
    public Target require(Account user, String trainerIdText, String centerHeader) {
        long trainerId = trainerIdText.matches("\\d{1,18}") ? Long.parseLong(trainerIdText) : -1;
        boolean exists = jdbc.sql("select count(*) from trainers where id = :id and deleted_at is null").param("id", trainerId).query(Long.class).single() > 0;
        if (!exists) {
            throw new ModelNotFoundException("App\\Models\\Trainer", trainerIdText);
        }
        long centerId = currentCenter.idOrFail(user, centerHeader);
        long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", centerId).param("u", user.id()).query(Long.class).single();
        boolean bookable = jdbc.sql("""
                select count(*) from center_trainers ct join trainers t on t.id = ct.trainer_id and t.deleted_at is null and t.suspended_at is null
                where ct.center_id = :c and ct.trainer_id = :t and ct.status = 'ACTIVE'""")
                .param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
        if (!bookable) {
            throw new FailedException(NOT_BOOKABLE_TRAINER);
        }
        return new Target(trainerId, centerId, centerUserId);
    }
}
