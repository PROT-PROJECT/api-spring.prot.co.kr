package kr.co.prot.api.common;

/** PHP ApiController::failed — 403 {message, status_code:403} */
public class FailedException extends RuntimeException {
    public FailedException(String message) {
        super(message);
    }
}
