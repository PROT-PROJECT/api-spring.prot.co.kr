package kr.co.prot.api.admin;

import java.time.LocalDateTime;
import kr.co.prot.api.common.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** PHP Models\AdminActivityLog — 관리자 로그인과 계정·권한 변경 기록. 지우지 않는다 */
@Component
public class AdminActivityLog {

    private static final Logger LOG = LoggerFactory.getLogger(AdminActivityLog.class);

    private final JdbcClient jdbc;

    public AdminActivityLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void record(String action, long adminId, Long targetAdminId, String oldRole, String newRole, String ip) {
        jdbc.sql("insert into admin_activity_logs (admin_id, action, target_admin_id, old_role, new_role, ip, created_at) values (:a, :action, :t, :o, :n, :ip, :now)")
                .param("a", adminId).param("action", action).param("t", targetAdminId, java.sql.Types.BIGINT).param("o", oldRole, java.sql.Types.VARCHAR)
                .param("n", newRole, java.sql.Types.VARCHAR).param("ip", ip, java.sql.Types.VARCHAR).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
    }

    /** 로그인은 기록을 남기지 못해도 막지 않는다 */
    public void recordSignIn(long adminId, String ip) {
        try {
            record("SIGN_IN", adminId, null, null, null, ip);
        } catch (RuntimeException e) {
            LOG.error("관리자 로그인 기록을 남기지 못했습니다: admin_id={}", adminId, kr.co.prot.api.common.SafeLog.scrub(e));
        }
    }

    /** 메일 인증으로 본인이 비밀번호를 다시 정한 기록 */
    public void recordPasswordReset(long adminId, String ip) {
        record("PASSWORD_CHANGED", adminId, adminId, null, null, ip);
    }
}
