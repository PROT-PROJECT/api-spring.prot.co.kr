package kr.co.prot.api.common;

/** Laravel 모델 바인딩 실패(404). 메시지 형식은 PHP 와 같다 */
public class ModelNotFoundException extends RuntimeException {
    public ModelNotFoundException(String phpModelClass, Object id) {
        super("No query results for model [" + phpModelClass + "] " + id);
    }
}
