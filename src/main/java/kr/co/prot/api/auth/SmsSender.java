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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP Services\Sms — 네이버 클라우드 SENS SMS v2. 운영(prot.environment=prod)에서만 보내고 그 밖에는 보내지 않는다 (호출하는 쪽이 판단).
 * 실패하면 SmsException. 테스트는 PROT_SMS_BASE_URL 로 가짜 서버를 가리킨다 (contract/fake_sens.py)
 */
@Service
public class SmsSender {

    public static final String FAILED_MESSAGE = "문자를 보내지 못했습니다. 잠시 후 다시 시도해주세요.";
    private static final Charset EUC_KR = Charset.forName("EUC-KR");
    private static final JsonMapper JSON = JsonMapper.builder().build();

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

    @Value("${prot.sms.provider:sens}")
    private String provider;
    @Value("${prot.sms.solapi.base-url:https://api.solapi.com}")
    private String solapiBaseUrl;
    @Value("${prot.sms.solapi.api-key:}")
    private String solapiApiKey;
    @Value("${prot.sms.solapi.api-secret:}")
    private String solapiApiSecret;
    @Value("${prot.sms.solapi.from:}")
    private String solapiFrom;

    public SmsSender(@Value("${prot.sms.base-url}") String baseUrl, @Value("${prot.sms.access-key}") String accessKey, @Value("${prot.sms.secret-key}") String secretKey,
                     @Value("${prot.sms.service-id}") String serviceId, @Value("${prot.sms.from}") String from) {
        this.baseUrl = baseUrl;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.serviceId = serviceId;
        this.from = from;
    }

    public void send(List<String> contacts, String message) {
        // EUC-KR 에 없는 글자는 ? 로 바꾼다 (SENS 는 EUC-KR 로 보내 이모지가 있으면 전체가 실패한다)
        String content = new String(message.getBytes(EUC_KR), EUC_KR);
        if ("solapi".equals(provider)) {
            sendBySolapi(contacts, content);
            return;
        }
        if (accessKey.isBlank() || secretKey.isBlank() || serviceId.isBlank() || from.isBlank()) {
            throw new IllegalStateException("문자 발송 설정(NCP_ACCESS_KEY, NCP_SECRET_KEY, NCP_SENS_SERVICE_ID, NCP_SENS_FROM)이 없습니다.");
        }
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
            HttpResponse<String> response = call(request);
            if (response.statusCode() / 100 != 2 || !java.util.regex.Pattern.compile("\"statusName\"\\s*:\\s*\"success\"").matcher(response.body()).find()) {
                throw new SmsException(FAILED_MESSAGE);
            }
        }
    }

    // PHP Services\Sms::sendBySolapi — POST /messages/v4/send-many/fast. 인증은 "날짜+임의 글자"를 API Secret 으로 HmacSHA256 한 16진수
    private void sendBySolapi(List<String> contacts, String content) {
        if (solapiApiKey.isBlank() || solapiApiSecret.isBlank() || solapiFrom.isBlank()) {
            throw new IllegalStateException("문자 발송 설정(SOLAPI_API_KEY, SOLAPI_API_SECRET, SOLAPI_FROM)이 없습니다.");
        }
        for (int i = 0; i < contacts.size(); i += 100) {
            StringBuilder messages = new StringBuilder();
            for (String c : contacts.subList(i, Math.min(i + 100, contacts.size()))) {
                messages.append(messages.length() == 0 ? "" : ",").append("{\"to\":\"").append(c).append("\",\"from\":\"").append(solapiFrom)
                        .append("\",\"text\":\"").append(escape(content)).append("\"}");
            }
            String date = java.time.Instant.now().toString();
            String salt = java.util.UUID.randomUUID().toString().replace("-", "");
            String signature = java.util.HexFormat.of().formatHex(hmac(solapiApiSecret, date + salt));
            HttpRequest request = HttpRequest.newBuilder(URI.create(solapiBaseUrl + "/messages/v4/send-many/fast")).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Authorization", "HMAC-SHA256 apiKey=" + solapiApiKey + ", date=" + date + ", salt=" + salt + ", signature=" + signature)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"messages\":[" + messages + "]}")).build();
            HttpResponse<String> response = call(request);
            // 일부 번호만 실패한 것은 성공으로 본다. 전부 접수하지 못하면 failedMessageList 가 있고 registeredFailed 가 total 과 같다
            JsonNode body = response.statusCode() / 100 == 2 ? JSON.readTree(response.body()) : null;
            if (body == null || (body.path("failedMessageList").size() > 0
                    && body.path("groupInfo").path("count").path("total").asInt() == body.path("groupInfo").path("count").path("registeredFailed").asInt())) {
                throw new SmsException(FAILED_MESSAGE);
            }
        }
    }

    private HttpResponse<String> call(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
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

    // "메서드 주소\n타임스탬프\n액세스 키" 를 시크릿 키로 HmacSHA256 한 뒤 Base64 (Ncloud API 시그니처)
    private String signature(String method, String path, String timestamp) {
        return Base64.getEncoder().encodeToString(hmac(secretKey, method + " " + path + "\n" + timestamp + "\n" + accessKey));
    }

    private static byte[] hmac(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
