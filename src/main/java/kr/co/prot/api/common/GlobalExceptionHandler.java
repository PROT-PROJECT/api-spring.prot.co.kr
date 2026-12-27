package kr.co.prot.api.common;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 처리하지 못한 DB 오류. 메시지에 전화번호, 이메일, 결제 키가 든 값이 있을 수 있어 로그에는 종류와 스택만 남기고 응답에는 본문을 싣지 않는다 (Laravel 의 Server Error 와 같은 모양) */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, Object>> dataAccess(DataAccessException e) {
        LOG.error("처리하지 못한 DB 오류", SafeLog.scrub(e));
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("message", "Server Error"));
    }

    @ExceptionHandler(ValidationFailedException.class)
    ResponseEntity<Map<String, Object>> validation(ValidationFailedException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(e.toBody());
    }

    @ExceptionHandler(ModelNotFoundException.class)
    ResponseEntity<Map<String, Object>> notFound(ModelNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(NotInSpringException.class)
    ResponseEntity<Map<String, Object>> notInSpring(NotInSpringException e) {
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(FailedException.class)
    ResponseEntity<Map<String, Object>> failed(FailedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", e.getMessage(), "status_code", 403));
    }
}
