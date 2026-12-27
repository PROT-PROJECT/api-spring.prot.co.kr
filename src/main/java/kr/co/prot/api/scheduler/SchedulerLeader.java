package kr.co.prot.api.scheduler;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 정기 작업은 인스턴스가 여러 대 떠 있어도(롤링 교체 중) 한 대에서만 돈다. MySQL 이름 있는 잠금(GET_LOCK)을 쥔 인스턴스가 리더다.
 * 테이블이 필요 없고, 리더가 죽거나 연결이 끊기면 잠금이 저절로 풀린다. 정상 종료 때는 돌던 작업이 끝난 뒤(스케줄러가 먼저 닫힌 뒤) 잠금을 놓는다.
 * 리더가 아닌 인스턴스는 한 번 시도한 뒤 RETRY_MS 동안은 다시 묻지 않는다 (같은 시각에 도는 작업 여러 개가 기다리느라 밀리지 않게).
 */
@Component
@ConditionalOnProperty(name = "prot.scheduler.enabled", havingValue = "true")
class SchedulerLeader {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerLeader.class);
    static final String LOCK_NAME = "prot-spring-scheduler";
    private static final int WAIT_SECONDS = 3;
    private static final long RETRY_MS = 20_000;

    private final DataSource dataSource;
    private Connection held;
    private long lastFailedAt;

    SchedulerLeader(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 지금 이 인스턴스가 리더인지 (아니면 잠금을 잡아 본다). 연결이 조용히 끊겼으면 리더가 아닌 것으로 본다 */
    synchronized boolean isLeader() {
        try {
            if (held != null && stillHolds(held)) {
                return true;
            }
            if (held != null) {
                LOG.warn("스케줄러 잠금을 잃었습니다. 다시 잡아 봅니다");
                closeQuietly();
            }
            if (System.currentTimeMillis() - lastFailedAt < RETRY_MS) {
                return false;
            }
            Connection c = open();
            try (PreparedStatement st = c.prepareStatement("select get_lock(?, ?)")) {
                st.setString(1, LOCK_NAME);
                st.setInt(2, WAIT_SECONDS);
                try (ResultSet rs = st.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 1) {
                        held = c;
                        LOG.info("스케줄러 리더가 되었습니다");
                        return true;
                    }
                }
            }
            c.close();
            lastFailedAt = System.currentTimeMillis();
            return false;
        } catch (SQLException e) {
            closeQuietly();
            lastFailedAt = System.currentTimeMillis();
            LOG.warn("스케줄러 잠금을 확인하지 못했습니다: sqlState={}", e.getSQLState());
            return false;
        }
    }

    private static boolean stillHolds(Connection c) throws SQLException {
        try (PreparedStatement st = c.prepareStatement("select is_used_lock(?) = connection_id()")) {
            st.setString(1, LOCK_NAME);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    /** 풀에서 빌리지 않고 따로 연다. 풀 연결을 영영 붙들고 있지 않으려고 */
    private Connection open() throws SQLException {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        return DriverManager.getConnection(hikari.getJdbcUrl(), hikari.getUsername(), hikari.getPassword());
    }

    @PreDestroy
    synchronized void release() {
        if (held != null) {
            try (PreparedStatement st = held.prepareStatement("select release_lock(?)")) {
                st.setString(1, LOCK_NAME);
                st.executeQuery().close();
            } catch (SQLException e) {
                LOG.warn("스케줄러 잠금을 놓지 못했습니다 (연결을 닫으면 풀립니다): sqlState={}", e.getSQLState());
            }
            closeQuietly();
            LOG.info("스케줄러 리더를 내려놓았습니다");
        }
    }

    private void closeQuietly() {
        try {
            if (held != null) {
                held.close();
            }
        } catch (SQLException ignored) {
            // 이미 끊긴 연결
        }
        held = null;
    }
}
