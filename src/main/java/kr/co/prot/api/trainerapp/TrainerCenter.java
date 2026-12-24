package kr.co.prot.api.trainerapp;

import kr.co.prot.api.auth.Account;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 트레이너의 지금 센터 (HasCurrentCenter + Trainer::canUseCenter: 이용할 수 있는 센터이고 퇴사하지 않은 소속) */
@Component
public class TrainerCenter {

    public static final String NOT_SELECTED = "선택한 헬스장이 없습니다.";

    private final CenterService centers;
    private final JdbcClient jdbc;

    public TrainerCenter(CenterService centers, JdbcClient jdbc) {
        this.centers = centers;
        this.jdbc = jdbc;
    }

    private Long saved(long trainerId) {
        return jdbc.sql("select center_id from trainers where id = :id").param("id", trainerId)
                .query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).optional().orElse(null);
    }

    public boolean centerUsable(long centerId) {
        return centers.isUsable(centerId);
    }

    public boolean canUse(long trainerId, long centerId) {
        return centers.centerExists(centerId) && centers.isUsable(centerId)
                && jdbc.sql("select count(*) from center_trainers where center_id = :c and trainer_id = :t and status != 'RESIGNED'").param("c", centerId).param("t", trainerId).query(Long.class).single() > 0;
    }

    /** getCurrentCenterId 로 쓸 수 있는 센터. 화면이 센터를 보냈으면 그 센터만 본다 (못 쓰면 null) */
    public Long current(Account trainer, String header) {
        long requested = CenterService.requestedCenterId(header);
        Long id = requested >= 0 ? (Long) requested : saved(trainer.id());
        return id != null && canUse(trainer.id(), id) ? id : null;
    }

    public long currentOrFail(Account trainer, String header) {
        Long id = current(trainer, header);
        if (id == null) {
            throw new FailedException(NOT_SELECTED);
        }
        return id;
    }

    /** getViewingCenterId: 화면이 보낸 센터를 쓸 수 있으면 그 센터, 아니면 저장된 센터 */
    public Long viewing(Account trainer, String header) {
        long requested = CenterService.requestedCenterId(header);
        return requested >= 0 && canUse(trainer.id(), requested) ? (Long) requested : saved(trainer.id());
    }

    /** getRespondedCenterId: 이용이 끝난 센터면 null */
    public Long responded(Account trainer, String header) {
        Long viewing = viewing(trainer, header);
        if (viewing == null) {
            return null;
        }
        return centers.centerExists(viewing) && !centers.isUsable(viewing) ? null : viewing;
    }
}
