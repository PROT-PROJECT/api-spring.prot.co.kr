package kr.co.prot.api.auth;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import kr.co.prot.api.common.FailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 카카오 액세스 토큰 확인: GET /v1/user/access_token_info 로 앱 ID 가 우리 앱(KAKAO_APP_ID)인지, GET /v2/user/me 로 사람과 인증 번호를 읽는다.
 * 다른 앱의 토큰, 만료·오류 토큰은 403, 카카오가 느리거나 죽었으면 503. 앱 ID 설정이 없으면 모두 거절한다 (닫힘)
 */
@Component
public class KakaoClient {

    static final String INVALID = "카카오 인증에 실패했습니다.";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private final String base;
    private final String appId;

    public KakaoClient(@Value("${prot.kakao.api-base}") String base, @Value("${prot.kakao.app-id}") String appId) {
        this.base = base.replaceAll("/+$", "");
        this.appId = appId == null ? "" : appId.trim();
    }

    public SocialIdentity identify(String token) {
        if (appId.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        Map<?, ?> info = get("/v1/user/access_token_info", token);
        if (!(info.get("id") instanceof Number id) || !appId.equals(String.valueOf(info.get("app_id") != null ? info.get("app_id") : info.get("appId")))) {
            throw new FailedException(INVALID);
        }
        Map<?, ?> me = get("/v2/user/me", token);
        if (!(me.get("id") instanceof Number meId) || meId.longValue() != id.longValue()) {
            throw new FailedException(INVALID);
        }
        String phone = null;
        String name = null;
        if (me.get("kakao_account") instanceof Map<?, ?> acc) {
            if (Boolean.TRUE.equals(acc.get("has_phone_number")) && !Boolean.TRUE.equals(acc.get("phone_number_needs_agreement")) && acc.get("phone_number") instanceof String p) {
                phone = domestic(p);
            }
            if (acc.get("profile") instanceof Map<?, ?> pr && pr.get("nickname") instanceof String n) {
                name = n;
            }
        }
        if (name == null && me.get("properties") instanceof Map<?, ?> pr && pr.get("nickname") instanceof String n) {
            name = n;
        }
        return new SocialIdentity("KAKAO", String.valueOf(id.longValue()), phone, name);
    }

    /** "+82 10-1234-5678" 같은 국제 표기를 01012345678 로. 한국 휴대폰 모양이 아니면 null (저장하지 않는다) */
    static String domestic(String raw) {
        String d = raw.replaceAll("[^0-9+]", "");
        if (d.startsWith("+82")) {
            d = "0" + d.substring(3).replaceFirst("^0", "");
        }
        d = d.replace("+", "");
        return d.matches("01\\d{8,9}") ? d : null;
    }

    private Map<?, ?> get(String path, String token) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 400 || r.statusCode() == 401 || r.statusCode() == 403) {
                throw new FailedException(INVALID);
            }
            if (r.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            if (json.readValue(r.body(), Object.class) instanceof Map<?, ?> m) {
                return m;
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (tools.jackson.core.JacksonException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
