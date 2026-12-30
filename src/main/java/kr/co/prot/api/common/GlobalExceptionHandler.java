package kr.co.prot.api.common;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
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

    // PHP 운영 응답: 405 는 지원하는 메서드를 알려 주고, 나머지는 {"message": ...} 만 준다 (스택 트레이스나 SQL 은 내보내지 않는다)
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Map<String, Object>> methodNotSupported(HttpRequestMethodNotSupportedException e, HttpServletRequest req) {
        var supported = e.getSupportedHttpMethods();
        String path = req.getRequestURI().replaceFirst("^/", "");
        String list = supported == null ? "" : String.join(", ", supported.stream().map(Object::toString).toList());
        var res = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED);
        if (supported != null) {
            res.header("Allow", String.join(", ", supported.stream().map(Object::toString).toList()));
        }
        return res.body(Map.of("message", "The " + req.getMethod() + " method is not supported for route " + path + ". Supported methods: " + list + "."));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> unexpected(Exception e, HttpServletRequest req) {
        if (e instanceof ErrorResponse er) { // Spring MVC 가 던지는 400, 404, 415 등
            int code = er.getStatusCode().value();
            String message = code == 404 ? "Not Found." : code == 415 ? "Unsupported Media Type." : code >= 500 ? "Server Error" : "Bad request.";
            return ResponseEntity.status(code).body(Map.of("message", message));
        }
        LOG.error("처리하지 못한 오류 {} {}", req.getMethod(), req.getRequestURI(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("message", "Server Error"));
    }

    @ExceptionHandler(ValidationFailedException.class)
    ResponseEntity<Map<String, Object>> validation(ValidationFailedException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(e.toBody());
    }

    @ExceptionHandler(ModelNotFoundException.class)
    ResponseEntity<Map<String, Object>> notFound(ModelNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "요청한 정보를 찾을 수 없습니다."));
    }

    @ExceptionHandler(NotInSpringException.class)
    ResponseEntity<Map<String, Object>> notInSpring(NotInSpringException e) {
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(FailedException.class)
    ResponseEntity<Map<String, Object>> failed(FailedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", e.getMessage(), "status_code", 403));
    }

    @ExceptionHandler(UnavailableException.class)
    ResponseEntity<Map<String, Object>> unavailable(UnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage(), "status_code", 503));
    }
}
