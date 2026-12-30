package kr.co.prot.api.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;
import java.util.HexFormat;
import kr.co.prot.api.common.FailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Apple id_token(identity_token) 확인: Apple 공개 키(JWKS)로 RS256 서명, iss, aud(APPLE_CLIENT_ID), exp, 선택 nonce 를 본다.
 * 사람은 sub 로만 구분한다. 이메일은 email_verified 가 참일 때만 넘기고, 이메일 숨기기(중계 주소)는 다른 공급자의 주소와 같아질 수 없어 받지 않는다. 키 목록은 1시간 캐시, 모르는 kid 면 다시 받되 1분에 한 번만. 키를 못 받으면 닫힘(503)
 */
@Component
public class AppleVerifier {

    static final String INVALID = "Apple 인증에 실패했습니다.";
    private static final String ISSUER = "https://appleid.apple.com";
    private static final long TTL_MS = 3_600_000;
    private static final long REFETCH_MS = 60_000;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private final String keysUrl;
    private final String authBase;
    private final String clientId;
    private final String teamId;
    private final String keyId;
    private final String privateKey;
    private final List<String> redirects;
    private volatile JWKSet keys;
    private volatile long fetchedAt;

    public AppleVerifier(@Value("${prot.apple.keys-url}") String keysUrl, @Value("${prot.apple.auth-base}") String authBase, @Value("${prot.apple.client-id}") String clientId,
                         @Value("${prot.apple.team-id}") String teamId, @Value("${prot.apple.key-id}") String keyId, @Value("${prot.apple.private-key}") String privateKey,
                         @Value("${prot.apple.redirect-uris}") String redirects) {
        this.keysUrl = keysUrl;
        this.authBase = authBase.replaceAll("/+$", "");
        this.clientId = clientId == null ? "" : clientId.trim();
        this.teamId = teamId == null ? "" : teamId.trim();
        this.keyId = keyId == null ? "" : keyId.trim();
        this.privateKey = privateKey == null ? "" : privateKey.trim();
        this.redirects = SocialRedirects.parse(redirects);
    }

    /** 인가 코드를 Apple 에 보내 id_token 을 받고 검증한다. name 은 최초 1회만 앱이 받아 보내 주는 값이라 믿지 않고 새 계정 이름 칸에만 쓴다 */
    public SocialIdentity identify(String code, String redirectUri, String nonce, String name) {
        if (clientId.isEmpty() || teamId.isEmpty() || keyId.isEmpty() || privateKey.isEmpty() || redirects.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!redirects.contains(redirectUri)) {
            throw new FailedException(INVALID);
        }
        String[] t = exchange(code, redirectUri);
        SocialIdentity who = verify(t[0], nonce);
        return new SocialIdentity(who.provider(), who.id(), null, name, t[1], who.email());
    }

    private String clientSecret() throws Exception {
        String pem = privateKey.replace("\\n", "\n").replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
        java.security.PrivateKey key = java.security.KeyFactory.getInstance("EC").generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(pem)));
        long now = System.currentTimeMillis();
        JWTClaimsSet c = new JWTClaimsSet.Builder().issuer(teamId).subject(clientId).audience(ISSUER).issueTime(new Date(now)).expirationTime(new Date(now + 300_000)).build();
        SignedJWT j = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId).build(), c);
        j.sign(new com.nimbusds.jose.crypto.ECDSASigner((java.security.interfaces.ECPrivateKey) key));
        return j.serialize();
    }

    private String[] exchange(String code, String redirectUri) {
        try {
            String form = "grant_type=authorization_code&code=" + enc(code) + "&redirect_uri=" + enc(redirectUri) + "&client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret());
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(authBase + "/auth/token")).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 400 || r.statusCode() == 401 || r.statusCode() == 403) {
                throw new FailedException(INVALID);
            }
            if (r.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            if (json.readValue(r.body(), Object.class) instanceof Map<?, ?> m && m.get("id_token") instanceof String t && !t.isEmpty()) {
                return new String[] {t, m.get("refresh_token") instanceof String rt && !rt.isEmpty() ? rt : null};
            }
            throw new FailedException(INVALID);
        } catch (FailedException | ResponseStatusException e) {
            throw e;
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);   // 서명 키 설정이 잘못됨 (값은 남기지 않는다)
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    /**
     * 탈퇴한 사람의 Apple 토큰을 철회한다 (POST {auth-base}/auth/revoke). 성공하면 true. 설정이 없거나 실패·시간 초과(5초)면 false 이고 예외를 던지지 않는다
     * (탈퇴 응답을 막지 않는다). 토큰과 client_secret 은 로그에 남기지 않는다
     */
    public boolean revoke(String refreshToken) {
        if (clientId.isEmpty() || teamId.isEmpty() || keyId.isEmpty() || privateKey.isEmpty() || refreshToken == null || refreshToken.isEmpty()) {
            return false;
        }
        try {
            String form = "client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret()) + "&token=" + enc(refreshToken) + "&token_type_hint=refresh_token";
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(authBase + "/auth/revoke")).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static String enc(String v) {
        return java.net.URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    SocialIdentity verify(String idToken, String nonce) {
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(idToken);
        } catch (java.text.ParseException e) {
            throw new FailedException(INVALID);
        }
        if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm()) || jwt.getHeader().getKeyID() == null) {
            throw new FailedException(INVALID);
        }
        JWK key = find(jwt.getHeader().getKeyID());
        try {
            if (!(key instanceof RSAKey rsa) || !jwt.verify(new RSASSAVerifier(rsa.toRSAPublicKey()))) {
                throw new FailedException(INVALID);
            }
            JWTClaimsSet c = jwt.getJWTClaimsSet();
            Date exp = c.getExpirationTime();
            if (!ISSUER.equals(c.getIssuer()) || c.getAudience() == null || !c.getAudience().contains(clientId)
                    || exp == null || exp.getTime() < System.currentTimeMillis() - 60_000 || c.getSubject() == null || c.getSubject().isBlank()
                    || c.getSubject().length() > 64) {
                throw new FailedException(INVALID);
            }
            if (nonce != null && !nonce.isEmpty()) {
                Object n = c.getClaim("nonce");
                String hashed = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(nonce.getBytes(StandardCharsets.UTF_8)));
                if (!(n instanceof String s) || !(s.equals(nonce) || s.equals(hashed))) {
                    throw new FailedException(INVALID);
                }
            }
            String email = null;
            if (c.getClaim("email") instanceof String s) {
                email = isTrue(c.getClaim("email_verified")) && !isTrue(c.getClaim("is_private_email")) ? s : "";
            }
            return new SocialIdentity("APPLE", c.getSubject(), null, null, null, email);
        } catch (FailedException e) {
            throw e;
        } catch (Exception e) {
            throw new FailedException(INVALID);
        }
    }

    /** Apple 은 참/거짓을 boolean 으로도 문자열로도 준다 */
    private static boolean isTrue(Object claim) {
        return Boolean.TRUE.equals(claim) || "true".equals(claim);
    }

    private JWK find(String kid) {
        JWKSet set = keys;
        long now = System.currentTimeMillis();
        if (set == null || now - fetchedAt > TTL_MS || (set.getKeyByKeyId(kid) == null && now - fetchedAt > REFETCH_MS)) {
            set = refresh(set, now);
        }
        JWK k = set.getKeyByKeyId(kid);
        if (k == null) {
            throw new FailedException(INVALID);
        }
        return k;
    }

    private synchronized JWKSet refresh(JWKSet old, long now) {
        if (keys != null && keys != old) {
            return keys;
        }
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(keysUrl)).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            keys = JWKSet.parse(r.body());
            fetchedAt = now;
            return keys;
        } catch (ResponseStatusException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
