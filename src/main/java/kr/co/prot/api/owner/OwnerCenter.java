package kr.co.prot.api.owner;

import kr.co.prot.api.auth.Account;
import kr.co.prot.api.center.CenterService;
import kr.co.prot.api.common.FailedException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 대표의 지금 센터 (HasCurrentCenter + Owner::canUseCenter: 지워지지 않은 내 센터). 이용요금 결제 여부는 보지 않는다 */
@Component
public class OwnerCenter {

    public static final String NOT_SELECTED = "선택한 헬스장이 없습니다.";

    private final JdbcClient jdbc;

    public OwnerCenter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Long saved(long ownerId) {
        return jdbc.sql("select center_id from owners where id = :id").param("id", ownerId)
                .query((rs, n) -> { long v = rs.getLong(1); return rs.wasNull() ? null : v; }).optional().orElse(null);
    }

    public boolean canUse(long ownerId, long centerId) {
        return jdbc.sql("select count(*) from centers where id = :id and owner_id = :o and deleted_at is null").param("id", centerId).param("o", ownerId).query(Long.class).single() > 0;
    }

    /** getCurrentCenter: 화면이 보낸 센터, 보내지 않았으면 저장된 센터. 내 센터가 아니면 null */
    public Long current(Account owner, String header) {
        long requested = CenterService.requestedCenterId(header);
        Long id = requested >= 0 ? (Long) requested : saved(owner.id());
        return id != null && canUse(owner.id(), id) ? id : null;
    }

    /** 잠금을 잡은 뒤 다시 본다. 그사이 지점 이관이 끝났거나 지점이 지워졌으면 false */
    public boolean isStillOwned(long centerId, long ownerId) {
        return !jdbc.sql("select id from centers where id = :c and owner_id = :o and deleted_at is null lock in share mode").param("c", centerId).param("o", ownerId).query().listOfRows().isEmpty();
    }

    public long currentOrFail(Account owner, String header) {
        Long id = current(owner, header);
        if (id == null) {
            throw new FailedException(NOT_SELECTED);
        }
        return id;
    }

    /** getViewingCenterId (getRespondedCenterId): 보낸 센터를 쓸 수 있으면 그 센터, 아니면 저장된 센터 */
    public Long responded(Account owner, String header) {
        long requested = CenterService.requestedCenterId(header);
        if (requested >= 0 && canUse(owner.id(), requested)) {
            return requested;
        }
        // 저장된 지점도 지금 내 지점일 때만 쓴다 (지점 이관과 겹친 지점 선택이 이전 대표에게 남긴 값을 믿지 않는다)
        Long saved = saved(owner.id());
        return saved != null && canUse(owner.id(), saved) ? saved : null;
    }
}
