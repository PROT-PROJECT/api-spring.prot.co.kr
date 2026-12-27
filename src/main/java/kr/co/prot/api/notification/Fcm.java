package kr.co.prot.api.notification;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP Services\Fcm — FCM HTTP v1 기기 푸시. 서비스 계정 키 파일 경로는 FIREBASE_CREDENTIALS (절대 경로 또는 실행 폴더 기준).
 * 기기 하나에 보낸다. 보냈으면 true, FCM 이 없어진 토큰이라고 답하면 false (부르는 곳이 토큰을 지운다). 그 밖의 실패는 예외 (다시 시도한다)
 */
@Service
public class Fcm {

    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
    private static final Duration TOKEN_KEEP = Duration.ofMinutes(50);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String credentialsPath;
    private final String baseUrl;
    private final String tokenUrlOverride;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile String accessToken;
    private volatile Instant accessTokenUntil = Instant.MIN;

    public Fcm(@Value("${FIREBASE_CREDENTIALS:}") String credentialsPath,
               @Value("${prot.fcm.base-url:https://fcm.googleapis.com}") String baseUrl,
               @Value("${prot.fcm.token-url:}") String tokenUrlOverride) {
        this.credentialsPath = credentialsPath;
        this.baseUrl = baseUrl;
        this.tokenUrlOverride = tokenUrlOverride;
    }

    public boolean configured() {
        return credentialsPath != null && !credentialsPath.isBlank();
    }

    public boolean send(String token, String title, String body, String url, Long notificationId, Long centerId) throws Exception {
        Map<String, Object> credentials = credentials();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("url", url);
        if (notificationId != null) {
            data.put("notification_id", String.valueOf(notificationId));
        }
        if (centerId != null) {
            data.put("center_id", String.valueOf(centerId));
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("token", token);
        message.put("notification", Map.of("title", title, "body", body));
        message.put("data", data);
        message.put("android", Map.of("priority", "HIGH", "notification", Map.of("channel_id", "default", "icon", "ic_notification", "visibility", "PUBLIC")));
        message.put("apns", Map.of("payload", Map.of("aps", Map.of("sound", "default"))));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/projects/" + credentials.get("project_id") + "/messages:send"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + accessToken(credentials))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("message", message))))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (isTokenGone(status, response.body())) {
            return false;
        }
        if (status == 401) {
            accessTokenUntil = Instant.MIN;
        }
        if (status >= 400) {
            throw new IllegalStateException("FCM 응답 " + status);
        }
        return true;
    }

    // 앱 삭제, 토큰 만료 (404 UNREGISTERED), 잘못된 토큰 (400 INVALID_ARGUMENT)
    @SuppressWarnings("unchecked")
    private static boolean isTokenGone(int status, String body) {
        if (status != 404 && status != 400) {
            return false;
        }
        try {
            Map<String, Object> error = (Map<String, Object>) JSON.readValue(body, Map.class).get("error");
            Object details = error == null ? null : error.get("details");
            if (details instanceof Iterable<?> list) {
                for (Object d : list) {
                    Map<String, Object> m = (Map<String, Object>) d;
                    if ("type.googleapis.com/google.firebase.fcm.v1.FcmError".equals(m.get("@type"))) {
                        Object code = m.get("errorCode");
                        if ((status == 404 && "UNREGISTERED".equals(code)) || (status == 400 && "INVALID_ARGUMENT".equals(code))) {
                            return true;
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> credentials() throws Exception {
        if (!configured()) {
            throw new IllegalStateException("FIREBASE_CREDENTIALS 에 Firebase 서비스 계정 키 파일 경로가 없습니다.");
        }
        return JSON.readValue(Files.readString(Path.of(credentialsPath)), Map.class);
    }

    // 접근 토큰은 1시간 유효하다. 보낼 때마다 받지 않고 만료 전까지 둔다 (OAuth2 JWT bearer)
    private synchronized String accessToken(Map<String, Object> credentials) throws Exception {
        if (accessToken != null && Instant.now().isBefore(accessTokenUntil)) {
            return accessToken;
        }
        long now = Instant.now().getEpochSecond();
        String tokenUri = tokenUrlOverride.isBlank() ? String.valueOf(credentials.get("token_uri")) : tokenUrlOverride;
        String header = b64(JSON.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT")));
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", credentials.get("client_email"));
        claims.put("scope", SCOPE);
        claims.put("aud", tokenUri);
        claims.put("iat", now);
        claims.put("exp", now + 3600);
        String signingInput = header + "." + b64(JSON.writeValueAsBytes(claims));
        String pem = String.valueOf(credentials.get("private_key")).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(key);
        sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        String assertion = signingInput + "." + b64(sig.sign());
        HttpRequest request = HttpRequest.newBuilder(URI.create(tokenUri)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=" + assertion)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        @SuppressWarnings("unchecked")
        Map<String, Object> token = JSON.readValue(response.body(), Map.class);
        if (token.get("access_token") == null) {
            throw new IllegalStateException("FCM 접근 토큰을 받지 못했습니다.");
        }
        accessToken = String.valueOf(token.get("access_token"));
        accessTokenUntil = Instant.now().plus(TOKEN_KEEP);
        return accessToken;
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
