package kr.co.prot.api.trainer;

import kr.co.prot.api.auth.Account;
import kr.co.prot.api.center.CurrentCenter;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP ApiController::getTrainerViewingCenterOrFail — 회원이 지금 센터에서 볼 수 있는 트레이너인지 확인한다 */
@Component
public class TrainerAccess {

    public static final String NOT_CENTER_TRAINER = "이 헬스장의 트레이너가 아닙니다.";

    private final CurrentCenter currentCenter;
    private final JdbcClient jdbc;

    public TrainerAccess(CurrentCenter currentCenter, JdbcClient jdbc) {
        this.currentCenter = currentCenter;
        this.jdbc = jdbc;
    }

    /** 경로의 트레이너(지운 트레이너는 404)가 지금 센터에서 보이면 그 센터 id. 아니면 403 */
    public long requireViewable(Account user, String trainerText, String centerHeader) {
        long trainerId = trainerText.matches("\\d{1,18}") ? Long.parseLong(trainerText) : -1;
        if (jdbc.sql("select count(*) from trainers where id = :id and deleted_at is null").param("id", trainerId).query(Long.class).single() == 0) {
            throw new ModelNotFoundException("App\\Models\\Trainer", trainerText);
        }
        long centerId = currentCenter.idOrFail(user, centerHeader);
        boolean viewable = isViewable(user.id(), trainerId, centerId);
        if (!viewable) {
            throw new FailedException(NOT_CENTER_TRAINER);
        }
        return centerId;
    }

    /** ApiController::isTrainerViewableIn — 정지·탈퇴하지 않았고 그 센터에서 활동 중이거나, 내 명부 행에 이어진 트레이너 */
    public boolean isViewable(long userId, long trainerId, long centerId) {
        Long centerUserId = jdbc.sql("select id from center_users where center_id = :c and user_id = :u and deleted_at is null").param("c", centerId).param("u", userId).query(Long.class).optional().orElse(null);
        // 그 센터 명부에 있는 동안만이다 (트레이너 목록, 프로필과 같다)
        if (centerUserId == null) {
            return false;
        }
        return jdbc.sql("""
                select count(*) from trainers t where t.id = :t and t.deleted_at is null and t.suspended_at is null and (
                  exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status = 'ACTIVE')
                  or (exists (select 1 from trainer_users tu where tu.trainer_id = t.id and tu.center_user_id = :cu)
                      and exists (select 1 from center_trainers ct where ct.trainer_id = t.id and ct.center_id = :c and ct.status != 'RESIGNED')))""")
                .param("t", trainerId).param("c", centerId).param("cu", centerUserId).query(Long.class).single() > 0;
    }
}
