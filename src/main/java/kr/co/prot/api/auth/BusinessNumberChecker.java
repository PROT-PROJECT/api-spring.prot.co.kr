package kr.co.prot.api.auth;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * PHP Services\BusinessNumberChecker — 국세청 사업자등록 상태조회(공공데이터포털). 계속사업자만 통과하고, 응답이 없거나 오류면 성공으로 넘기지 않는다.
 * 서비스 키는 NTS_SERVICE_KEY, 주소는 시험용으로 NTS_BASE_URL 로 바꿀 수 있다
 */
@Component
public class BusinessNumberChecker {

    static final String CHECK_FAILED = "사업자 확인에 실패했습니다. 잠시 후 다시 시도해 주세요.";
    private static final Logger log = LoggerFactory.getLogger(BusinessNumberChecker.class);

    private final String url;
    private final String serviceKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json = JsonMapper.builder().build();

    public BusinessNumberChecker(@Value("${NTS_BASE_URL:https://api.odcloud.kr/api/nts-businessman/v1/status}") String url,
                                 @Value("${NTS_SERVICE_KEY:}") String serviceKey) {
        this.url = url;
        this.serviceKey = serviceKey;
    }

    /** 가입할 수 없는 사업자 등록번호면 그 이유, 계속사업자면 null */
    public String rejectedMessage(String businessNumber) {
        HttpResponse<String> response;
        try {
            String query = "serviceKey=" + URLEncoder.encode(serviceKey, StandardCharsets.UTF_8);
            String body = json.writeValueAsString(Map.of("b_no", List.of(businessNumber)));
            response = http.send(HttpRequest.newBuilder(URI.create(url + (url.contains("?") ? "&" : "?") + query))
                    .timeout(Duration.ofSeconds(5)).header("Accept", "application/json").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            log.warn("국세청 사업자 상태조회 연결 실패: {}", e.getClass().getSimpleName());
            return CHECK_FAILED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CHECK_FAILED;
        }
        Object status = null;
        try {
            if (json.readValue(response.body(), Object.class) instanceof Map<?, ?> m && m.get("data") instanceof List<?> d && !d.isEmpty() && d.get(0) instanceof Map<?, ?> first) {
                status = first.get("b_stt_cd");
            }
        } catch (RuntimeException e) {
            status = null;
        }
        if (response.statusCode() >= 400 || status == null) {
            log.warn("국세청 사업자 상태조회 실패 status={}", response.statusCode());
            return CHECK_FAILED;
        }
        return switch (status instanceof String s ? s : "?") {
            case "01" -> null;
            case "02" -> "휴업 중인 사업자 등록번호입니다.";
            case "03" -> "폐업한 사업자 등록번호입니다.";
            case "" -> "국세청에 등록되지 않은 사업자 등록번호입니다.";
            default -> CHECK_FAILED;
        };
    }
}
