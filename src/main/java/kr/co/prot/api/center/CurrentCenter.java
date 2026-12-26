package kr.co.prot.api.center;

import kr.co.prot.api.auth.Account;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP ApiController::getCurrentCenterUserOrFail — 회원의 지금 센터와 그 센터의 명부 행. 없으면 403 '선택한 헬스장이 없습니다.' */
@Component
public class CurrentCenter {

    public static final String NOT_SELECTED = "선택한 헬스장이 없습니다.";

    private final CenterService centers;
    private final JdbcClient jdbc;

    public CurrentCenter(CenterService centers, JdbcClient jdbc) {
        this.centers = centers;
        this.jdbc = jdbc;
    }

    /**
     * 지금 센터 id (User::getCurrentCenter). 화면이 X-Center-Id 를 보냈으면 그 센터만 본다 (못 쓰면 저장된 센터로 돌아가지 않는다).
     * 보내지 않았으면 저장된 센터. 쓸 수 있는 센터가 아니거나 명부에 없으면 403
     */
    public long idOrFail(Account user, String centerHeader) {
        long id = centerIdOrFail(user, centerHeader);
        if (jdbc.sql("select count(*) from center_users where center_id = :c and user_id = :u and deleted_at is null")
                .param("c", id).param("u", user.id()).query(Long.class).single() == 0) {
            throw new FailedException(NOT_SELECTED);
        }
        return id;
    }

    /** centerIdOrFail 과 같은 규칙인데 못 쓰면 던지지 않고 null (센터가 없어도 주는 화면용) */
    public Long idOrNull(Account user, String centerHeader) {
        try {
            return centerIdOrFail(user, centerHeader);
        } catch (FailedException e) {
            return null;
        }
    }

    /** ApiController::getCurrentCenterOrFail — 쓸 수 있는 지금 센터 (명부 행은 보지 않는다). 없으면 403 */
    public long centerIdOrFail(Account user, String centerHeader) {
        Long saved = jdbc.sql("select center_id from users where id = :id").param("id", user.id())
                .query((rs, n) -> { long v = rs.getLong("center_id"); return rs.wasNull() ? null : v; }).optional().orElse(null);
        long requested = CenterService.requestedCenterId(centerHeader);
        Long id = requested >= 0 ? (Long) requested : saved;
        if (id == null || !centers.canUseCenter(user.id(), saved, id)) {
            throw new FailedException(NOT_SELECTED);
        }
        return id;
    }
}
