package kr.co.prot.api.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * PHP Services\Sms — 네이버 클라우드 SENS SMS v2. 운영(prot.environment=prod)에서만 보내고 그 밖에는 보내지 않는다 (호출하는 쪽이 판단).
 * 실패하면 SmsException. 테스트는 PROT_SMS_BASE_URL 로 가짜 서버를 가리킨다 (contract/fake_sens.py)
 */
@Service
public class SmsSender {

    public static final String FAILED_MESSAGE = "문자를 보내지 못했습니다. 잠시 후 다시 시도해주세요.";
    private static final Charset EUC_KR = Charset.forName("EUC-KR");

    public static class SmsException extends RuntimeException {
        public SmsException(String message) {
            super(message);
        }
    }

    /** 요청을 보낸 뒤 응답을 못 받은 경우. 문자가 나갔는지 알 수 없어 자동으로 다시 보내면 같은 문자가 반복될 수 있다 */
    public static class UnknownResultException extends SmsException {
        public UnknownResultException(String message) {
            super(message);
        }
    }

    private final String baseUrl;
    private final String accessKey;
    private final String secretKey;
    private final String serviceId;
    private final String from;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public SmsSender(@Value("${prot.sms.base-url}") String baseUrl, @Value("${prot.sms.access-key}") String accessKey, @Value("${prot.sms.secret-key}") String secretKey,
                     @Value("${prot.sms.service-id}") String serviceId, @Value("${prot.sms.from}") String from) {
        this.baseUrl = baseUrl;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.serviceId = serviceId;
        this.from = from;
    }

    public void send(List<String> contacts, String message) {
        if (accessKey.isBlank() || secretKey.isBlank() || serviceId.isBlank() || from.isBlank()) {
            throw new IllegalStateException("문자 발송 설정(NCP_ACCESS_KEY, NCP_SECRET_KEY, NCP_SENS_SERVICE_ID, NCP_SENS_FROM)이 없습니다.");
        }
        // EUC-KR 에 없는 글자는 ? 로 바꾼다 (SENS 는 EUC-KR 로 보내 이모지가 있으면 전체가 실패한다)
        String content = new String(message.getBytes(EUC_KR), EUC_KR);
        String type = content.getBytes(EUC_KR).length > 90 ? "LMS" : "SMS";
        String path = "/sms/v2/services/" + serviceId + "/messages";
        for (int i = 0; i < contacts.size(); i += 100) {
            List<String> chunk = contacts.subList(i, Math.min(i + 100, contacts.size()));
            String timestamp = String.valueOf(System.currentTimeMillis());
            StringBuilder to = new StringBuilder();
            for (String c : chunk) {
                to.append(to.length() == 0 ? "" : ",").append("{\"to\":\"").append(c).append("\"}");
            }
            String body = "{\"type\":\"" + type + "\",\"contentType\":\"COMM\",\"countryCode\":\"82\",\"from\":\"" + from + "\",\"content\":\"" + escape(content) + "\",\"messages\":[" + to + "]}";
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("x-ncp-apigw-timestamp", timestamp).header("x-ncp-iam-access-key", accessKey)
                    .header("x-ncp-apigw-signature-v2", signature("POST", path, timestamp))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 != 2 || !java.util.regex.Pattern.compile("\"statusName\"\\s*:\\s*\"success\"").matcher(response.body()).find()) {
                    throw new SmsException(FAILED_MESSAGE);
                }
            } catch (java.net.http.HttpConnectTimeoutException e) {
                throw new SmsException(FAILED_MESSAGE);
            } catch (java.net.http.HttpTimeoutException e) {
                throw new UnknownResultException(FAILED_MESSAGE);
            } catch (java.io.IOException e) {
                throw new SmsException(FAILED_MESSAGE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SmsException(FAILED_MESSAGE);
            }
        }
    }

    // "메서드 주소\n타임스탬프\n액세스 키" 를 시크릿 키로 HmacSHA256 한 뒤 Base64 (Ncloud API 시그니처)
    private String signature(String method, String path, String timestamp) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal((method + " " + path + "\n" + timestamp + "\n" + accessKey).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
