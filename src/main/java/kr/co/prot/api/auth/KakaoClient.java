package kr.co.prot.api.auth;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.FailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 카카오 인가 코드 로그인: redirect_uri 가 허용 목록(KAKAO_REDIRECT_URIS)에 있는지 보고, 서버가 코드를 {KAKAO_AUTH_BASE}/oauth/token 으로 교환해 access_token 을 받고,
 * (KAKAO_APP_ID 가 있으면) access_token_info 로 앱 ID 를 확인한 뒤 /v2/user/me 로 사람과 인증 번호, 확인된 이메일(동의항목이 켜진 경우)을 읽는다.
 * 코드 만료·재사용·redirect 불일치, 다른 앱의 토큰은 403, 카카오가 느리거나 죽었거나 필수 설정(REST API 키, redirect 목록)이 비어 있으면 503.
 * 코드, 토큰, 시크릿은 로그에 남기지 않는다 (이 클래스는 로그를 쓰지 않고 예외 메시지에도 값을 넣지 않는다)
 */
@Component
public class KakaoClient {

    static final String INVALID = "카카오 인증에 실패했습니다.";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private final String base;
    private final String authBase;
    private final String appId;
    private final String restKey;
    private final String clientSecret;
    private final List<String> redirects;
    private final String adminKey;

    public KakaoClient(@Value("${prot.kakao.api-base}") String base, @Value("${prot.kakao.auth-base}") String authBase, @Value("${prot.kakao.app-id}") String appId,
                       @Value("${prot.kakao.rest-api-key}") String restKey, @Value("${prot.kakao.client-secret}") String clientSecret,
                       @Value("${prot.kakao.redirect-uris}") String redirects, @Value("${prot.kakao.admin-key:}") String adminKey) {
        this.adminKey = adminKey == null ? "" : adminKey.trim();
        this.base = base.replaceAll("/+$", "");
        this.authBase = authBase.replaceAll("/+$", "");
        this.appId = appId == null ? "" : appId.trim();
        this.restKey = restKey == null ? "" : restKey.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        this.redirects = SocialRedirects.parse(redirects);
    }

    public SocialIdentity identify(String code, String redirectUri) {
        if (restKey.isEmpty() || redirects.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!redirects.contains(redirectUri)) {
            throw new FailedException(INVALID);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", restKey);
        form.put("redirect_uri", redirectUri);
        form.put("code", code);
        if (!clientSecret.isEmpty()) {
            form.put("client_secret", clientSecret);
        }
        StringBuilder body = new StringBuilder();
        form.forEach((k, v) -> body.append(body.length() == 0 ? "" : "&").append(k).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        Map<?, ?> tokens = send(HttpRequest.newBuilder(URI.create(authBase + "/oauth/token")).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded;charset=utf-8").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
        if (!(tokens.get("access_token") instanceof String token) || token.isEmpty()) {
            throw new FailedException(INVALID);
        }
        Number id = null;
        if (!appId.isEmpty()) {
            Map<?, ?> info = get("/v1/user/access_token_info", token);
            Object app = info.get("app_id") != null ? info.get("app_id") : info.get("appId");
            if (!(info.get("id") instanceof Number n) || !appId.equals(String.valueOf(app))) {
                throw new FailedException(INVALID);
            }
            id = n;
        }
        Map<?, ?> me = get("/v2/user/me", token);
        if (!(me.get("id") instanceof Number meId) || id != null && meId.longValue() != id.longValue()) {
            throw new FailedException(INVALID);
        }
        String phone = null;
        String name = null;
        String email = null;
        if (me.get("kakao_account") instanceof Map<?, ?> acc) {
            // 둘 다 참일 때만 쓴다. is_email_valid 가 거짓이면 그 주소를 다른 카카오계정이 쓰게 된 것이다
            if (Boolean.TRUE.equals(acc.get("is_email_valid")) && Boolean.TRUE.equals(acc.get("is_email_verified")) && acc.get("email") instanceof String e) {
                email = e;
            }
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
        return new SocialIdentity("KAKAO", String.valueOf(meId.longValue()), phone, name, null, email);
    }

    /**
     * 카카오 연결 끊기 (회원 탈퇴, 연결 해제 때). 최선 노력: 어드민 키가 없거나 실패해도 false 만 돌려주고 예외, 로그에 키와 id 를 남기지 않는다 (5초 제한)
     */
    public boolean unlink(String providerUserId) {
        if (adminKey.isEmpty() || providerUserId == null || providerUserId.isEmpty()) {
            return false;
        }
        try {
            String body = "target_id_type=user_id&target_id=" + URLEncoder.encode(providerUserId, StandardCharsets.UTF_8);
            HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/user/unlink")).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "KakaoAK " + adminKey).header("Content-Type", "application/x-www-form-urlencoded;charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
            return r.statusCode() == 200;
        } catch (IOException | RuntimeException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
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
        return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token).GET().build());
    }

    private Map<?, ?> send(HttpRequest req) {
        try {
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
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
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
