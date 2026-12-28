package kr.co.prot.api.common;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Laravel 의 422 와 같은 응답({message, errors})을 만드는 예외 */
public class ValidationFailedException extends RuntimeException {

    private final Map<String, List<String>> errors;

    public ValidationFailedException(Map<String, List<String>> errors) {
        super("validation failed");
        this.errors = errors;
    }

    /** Laravel ValidationException::summarize — 첫 메시지에 나머지 개수를 '(외 N건)' 으로 붙인다 */
    public Map<String, Object> toBody() {
        List<String> all = errors.values().stream().flatMap(List::stream).toList();
        String message = all.get(0) + (all.size() > 1 ? " (외 " + (all.size() - 1) + "건)" : "");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("errors", errors);
        return body;
    }
}
