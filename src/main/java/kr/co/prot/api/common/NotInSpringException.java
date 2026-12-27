package kr.co.prot.api.common;

/** Spring 에 아직 없는 기능(토스페이먼츠 호출 등)을 요청한 경우. HTTP 501 이고, 앞단(nginx)이 이 응답을 PHP 로 되돌린다. DB 쓰기와 알림보다 먼저 던진다 */
public class NotInSpringException extends RuntimeException {
    public NotInSpringException(String message) {
        super(message);
    }
}
