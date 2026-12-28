package kr.co.prot.api.notification;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 실시간 알림. PHP 의 broadcast(MessageSent)와 같다: Reverb(Pusher 호환) HTTP API 로 private 채널에 이벤트를 보낸다.
 * REVERB_APP_ID, REVERB_APP_KEY, REVERB_APP_SECRET, REVERB_HOST, REVERB_PORT, REVERB_SCHEME 환경 변수를 PHP 와 같은 값으로 둔다.
 * 설정이 없거나 보내지 못해도 저장 응답을 실패로 만들지 않는다 (PHP ShouldRescue). 트랜잭션 안이면 커밋 뒤에 보낸다
 */
@Service
public class Reverb {

    private static final Logger LOG = LoggerFactory.getLogger(Reverb.class);

    private final String appId;
    private final String key;
    private final String secret;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public Reverb(@Value("${REVERB_APP_ID:}") String appId, @Value("${REVERB_APP_KEY:}") String key, @Value("${REVERB_APP_SECRET:}") String secret,
                  @Value("${REVERB_HOST:}") String host, @Value("${REVERB_PORT:443}") String port, @Value("${REVERB_SCHEME:https}") String scheme) {
        this.appId = appId;
        this.key = key;
        this.secret = secret;
        this.baseUrl = host.isBlank() ? "" : scheme + "://" + host + ":" + port;
    }

    /** 계정 채널(users.1, trainers.2, owners.3)에 이벤트를 보낸다. dataJson 은 이미 만든 JSON 글자 */
    public void publish(List<String> accountChannels, String event, String dataJson) {
        if (accountChannels.isEmpty()) {
            return;
        }
        Runnable job = () -> {
            try {
                send(accountChannels, event, dataJson);
            } catch (Exception e) {
                LOG.warn("실시간 알림을 보내지 못했습니다: event={}", event, kr.co.prot.api.common.SafeLog.scrub(e));
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    job.run();
                }
            });
        } else {
            job.run();
        }
    }

    private void send(List<String> accountChannels, String event, String dataJson) throws Exception {
        if (appId.isBlank() || key.isBlank() || secret.isBlank() || baseUrl.isBlank()) {
            return;
        }
        StringBuilder channels = new StringBuilder();
        for (String c : accountChannels) {
            channels.append(channels.length() == 0 ? "" : ",").append("\"private-").append(c).append('"');
        }
        String body = "{\"name\":\"" + event + "\",\"data\":" + quote(dataJson) + ",\"channels\":[" + channels + "]}";
        String path = "/apps/" + appId + "/events";
        String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(body.getBytes(StandardCharsets.UTF_8)));
        String timestamp = String.valueOf(System.currentTimeMillis() / 1000);
        String query = "auth_key=" + key + "&auth_timestamp=" + timestamp + "&auth_version=1.0&body_md5=" + md5;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal(("POST\n" + path + "\n" + query).getBytes(StandardCharsets.UTF_8)));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path + "?" + query + "&auth_signature=" + signature))
                .timeout(Duration.ofSeconds(3)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            LOG.warn("실시간 서버가 거절했습니다: status={}", response.statusCode());
        }
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
