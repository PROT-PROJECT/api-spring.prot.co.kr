package kr.co.prot.api.common;

import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * SMTP 로 보낸다. 환경 변수는 PHP .env 와 같은 이름 (MAIL_HOST, MAIL_PORT, MAIL_USERNAME, MAIL_PASSWORD, MAIL_FROM_ADDRESS, MAIL_FROM_NAME, TEST_EMAIL).
 * PHP Utils\Mail 처럼 로컬(APP_CLIENT_URL 에 localhost, 127.0.0.1)에서는 받는 사람을 TEST_EMAIL 로 바꾸고, 운영이 아니면 제목 앞에 [로컬] 이나 [개발] 을 붙인다.
 * 설정이 비었으면 보내지 않고 실패로 알린다 (받는 사람 주소는 오류 메시지에 담지 않는다)
 */
@Component
public class SmtpMailer implements Mailer {

    private final JavaMailSenderImpl sender = new JavaMailSenderImpl();
    private final String host;
    private final String fromAddress;
    private final String fromName;
    private final String testEmail;
    private final boolean local;
    private final String subjectPrefix;

    public SmtpMailer(@Value("${prot.mail.host:}") String host, @Value("${prot.mail.port:587}") int port,
                      @Value("${prot.mail.username:}") String username, @Value("${prot.mail.password:}") String password,
                      @Value("${prot.mail.from-address:}") String fromAddress, @Value("${prot.mail.from-name:}") String fromName,
                      @Value("${prot.mail.test-email:}") String testEmail, @Value("${prot.client-url:}") String clientUrl) {
        this.host = host;
        this.fromAddress = fromAddress;
        this.fromName = fromName;
        this.testEmail = testEmail;
        this.local = clientUrl.contains("127.0.0.1") || clientUrl.contains("localhost");   // PHP Environment::isLocal
        boolean dev = clientUrl.contains("dev") || clientUrl.contains("honest") || clientUrl.contains("201413386");   // PHP Environment::isDev
        // PHP AddEnvironmentPrefixToMailSubject: 운영이 아니면 제목 앞에 환경 표시
        this.subjectPrefix = local ? "[로컬] " : dev ? "[개발] " : "";
        sender.setHost(host);
        sender.setPort(port);
        sender.setDefaultEncoding("UTF-8");
        Properties p = sender.getJavaMailProperties();
        p.put("mail.smtp.connectiontimeout", "10000");
        p.put("mail.smtp.timeout", "15000");
        p.put("mail.smtp.writetimeout", "15000");
        if (!username.isBlank()) {
            sender.setUsername(username);
            sender.setPassword(password);
            p.put("mail.smtp.auth", "true");
        }
        // PHP(Laravel 13)는 MAIL_ENCRYPTION 을 읽지 않는다: 포트 465 면 SSL, 아니면 서버가 STARTTLS 를 내놓을 때만 쓴다
        if (port == 465) {
            p.put("mail.smtp.ssl.enable", "true");
        } else {
            p.put("mail.smtp.starttls.enable", "true");
        }
    }

    /** 시험용: 만든 SMTP 설정 */
    java.util.Properties properties() {
        return sender.getJavaMailProperties();
    }

    @Override
    public void send(String to, String subject, String html) {
        String rcpt = local ? testEmail : to;
        if (host.isBlank() || fromAddress.isBlank() || rcpt == null || rcpt.isBlank()) {
            throw new MailFailedException("메일 설정(MAIL_HOST, MAIL_FROM_ADDRESS" + (local ? ", TEST_EMAIL" : "") + ")이 비어 있습니다.", null);
        }
        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper h = new MimeMessageHelper(message, false, "UTF-8");
            if (fromName.isBlank()) {
                h.setFrom(fromAddress);
            } else {
                h.setFrom(fromAddress, fromName);
            }
            h.setTo(rcpt);
            h.setSubject(subjectPrefix + subject);
            h.setText(html, true);
            sender.send(message);
        } catch (Exception e) {
            throw new MailFailedException("메일 전송 실패 (" + e.getClass().getSimpleName() + ")", e);
        }
    }
}
