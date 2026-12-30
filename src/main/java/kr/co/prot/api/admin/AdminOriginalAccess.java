package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import kr.co.prot.api.auth.CurrentAccount;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import kr.co.prot.api.common.UnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 원문을 여는 한 번의 흐름: 대상 잠금 → 담당자, 열린 건 확인 → 승인 확인 → 열람 기록 → 원문 읽기를 한 트랜잭션에서 한다.
 * 열람 기록을 남기지 못하면 원문을 열지 않는다 (닫힘, 503, 롤백). 잠금은 언제나 대상 행 → 신청 행 순서다.
 */
@Component
public class AdminOriginalAccess {

    private static final Logger LOG = LoggerFactory.getLogger(AdminOriginalAccess.class);
    public static final String APPROVAL_NEEDED = "원문 열람 승인이 필요합니다.";
    public static final String UNAVAILABLE = "원문을 열 수 없습니다. 잠시 후 다시 시도해 주세요.";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public AdminOriginalAccess(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /**
     * type: INQUIRY | CONVERSATION. needApproval 이면 승인이 없을 때 403, 아니면 유효한 승인들과 그 범위(없으면 빈 목록)를 reader 에 넘겨 읽는 범위를 고르게 한다.
     * reader 는 같은 트랜잭션 안에서 불리므로, 여기서 읽는 내용은 승인 판정과 같은 시점의 것이다
     */
    public Map<String, Object> open(String type, long caseId, boolean needApproval, String purpose, String reason, Function<List<AdminAccessRequestController.Grant>, Map<String, Object>> reader) {
        long me = CurrentAccount.get().orElseThrow().id();
        return tx.execute(st -> {
            List<Map<String, Object>> target = jdbc.sql("select t.assigned_admin_id, (" + AdminAccessRequestController.openCondition(type) + ") as is_open from "
                    + AdminAccessRequestController.table(type) + " t where t.id = :id for share").param("id", caseId).query().listOfRows();
            if (target.isEmpty()) {
                throw new ModelNotFoundException("App\\Models\\" + ("INQUIRY".equals(type) ? "Inquiry" : "Conversation"), String.valueOf(caseId));
            }
            Object assigned = target.get(0).get("assigned_admin_id");
            if (assigned == null || ((Number) assigned).longValue() != me) {
                throw new FailedException("배정된 담당자만 원문을 열람할 수 있습니다.");
            }
            if (((Number) target.get(0).get("is_open")).longValue() == 0) {
                throw new FailedException("처리가 끝난 건은 원문을 열람할 수 없습니다.");
            }
            LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
            List<AdminAccessRequestController.Grant> grants = AdminAccessRequestController.grantsForShare(jdbc, me, type, caseId, now);
            if (needApproval && grants.isEmpty()) {
                throw new FailedException(APPROVAL_NEEDED);
            }
            try {
                jdbc.sql("insert into admin_access_logs (admin_id, target_type, target_id, purpose, reason, created_at, updated_at) values (:a, :t, :i, :p, :r, :n, :n)")
                        .param("a", me).param("t", type).param("i", caseId).param("p", purpose).param("r", reason).param("n", now).update();
            } catch (DataAccessException e) {
                // 값(사유, 대상)은 남기지 않는다
                LOG.error("원문 열람 기록 실패 type={}", type);
                throw new UnavailableException(UNAVAILABLE);
            }
            return reader.apply(grants);
        });
    }
}
