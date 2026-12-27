package kr.co.prot.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;

class SafeLogTest {

    private static final String PHONE = "01012349876";

    private static DuplicateKeyException duplicate() {
        return new DuplicateKeyException("PreparedStatementCallback; SQL [insert into x] Duplicate entry '" + PHONE + "-user' for key 'contact'",
                new SQLException("Duplicate entry '" + PHONE + "-user' for key 'contact'", "23000", 1062));
    }

    @Test
    void DB_예외는_메시지_없이_종류와_스택만_남긴다() {
        Throwable safe = SafeLog.scrub(duplicate());
        assertFalse(ThrowableProxyUtil.asString(new ch.qos.logback.classic.spi.ThrowableProxy(safe)).contains(PHONE));
        assertTrue(safe.getMessage().contains("DuplicateKeyException"));
        assertEquals(duplicate().getStackTrace().length > 0, safe.getStackTrace().length > 0);
    }

    @Test
    void DB_예외가_아니면_그대로_돌려준다() {
        Exception e = new IllegalStateException("x");
        assertSame(e, SafeLog.scrub(e));
    }

    @Test
    void 처리하지_못한_DB_오류는_로그와_응답에_값이_없다() {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ResponseEntity<Map<String, Object>> res = new GlobalExceptionHandler().dataAccess(duplicate());
            assertEquals(500, res.getStatusCode().value());
            assertEquals(Map.of("message", "Server Error"), res.getBody());
            String logged = appender.list.stream()
                    .map(ev -> ev.getFormattedMessage() + (ev.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(ev.getThrowableProxy())))
                    .reduce("", String::concat);
            assertFalse(logged.isEmpty());
            assertFalse(logged.contains(PHONE), logged);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
