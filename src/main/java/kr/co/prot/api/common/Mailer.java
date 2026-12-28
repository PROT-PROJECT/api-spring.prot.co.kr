package kr.co.prot.api.common;

/** 메일 한 통 보내기 (PHP App\Utils\Mail). 운영은 SmtpMailer, 시험은 가짜 구현으로 바꾼다. 실패하면 MailFailedException */
public interface Mailer {

    void send(String to, String subject, String html);

    class MailFailedException extends RuntimeException {
        public MailFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
