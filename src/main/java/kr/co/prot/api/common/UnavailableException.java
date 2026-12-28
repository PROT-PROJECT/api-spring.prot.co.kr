package kr.co.prot.api.common;

/** 지금은 처리할 수 없는 일 (503 {message, status_code:503}). 트랜잭션 안에서 던지면 롤백된다 */
public class UnavailableException extends RuntimeException {
    public UnavailableException(String message) {
        super(message);
    }
}
