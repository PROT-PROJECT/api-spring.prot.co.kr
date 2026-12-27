package kr.co.prot.api.common;

import java.sql.SQLException;
import org.springframework.dao.DataAccessException;

/** DB 예외의 메시지에는 "Duplicate entry '값'" 처럼 전화번호, 이메일, 결제 키가 들어갈 수 있다. 로그에는 종류와 위치(스택)만 남긴다 */
public final class SafeLog {

    private SafeLog() {
    }

    /** DB 예외면 메시지를 뺀 사본(예외 종류, SQL 상태, 스택)을, 아니면 그대로 돌려준다. log.error("...", SafeLog.scrub(e)) 로 쓴다 */
    public static Throwable scrub(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof DataAccessException || t instanceof SQLException) {
                String state = t instanceof SQLException s ? " sqlState=" + s.getSQLState() + " code=" + s.getErrorCode() : "";
                Throwable safe = new RuntimeException(e.getClass().getName() + " (DB 오류, 메시지는 값이 들어 있을 수 있어 뺌" + state + ")");
                safe.setStackTrace(e.getStackTrace());
                return safe;
            }
        }
        return e;
    }
}
