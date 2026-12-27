package kr.co.prot.api.common;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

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
