package kr.co.prot.api.auth;

import com.nimbusds.jose.JWSAlgorithm;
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
import java.util.HexFormat;
import kr.co.prot.api.common.FailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Apple id_token(identity_token) 확인: Apple 공개 키(JWKS)로 RS256 서명, iss, aud(APPLE_CLIENT_ID), exp, 선택 nonce 를 본다.
 * 사람은 sub 로만 구분한다 (이메일은 믿지 않고 저장하지 않는다). 키 목록은 1시간 캐시, 모르는 kid 면 다시 받되 1분에 한 번만. 키를 못 받으면 닫힘(503)
 */
@Component
public class AppleVerifier {

    static final String INVALID = "Apple 인증에 실패했습니다.";
    private static final String ISSUER = "https://appleid.apple.com";
    private static final long TTL_MS = 3_600_000;
    private static final long REFETCH_MS = 60_000;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String keysUrl;
    private final String clientId;
    private volatile JWKSet keys;
    private volatile long fetchedAt;

    public AppleVerifier(@Value("${prot.apple.keys-url}") String keysUrl, @Value("${prot.apple.client-id}") String clientId) {
        this.keysUrl = keysUrl;
        this.clientId = clientId == null ? "" : clientId.trim();
    }

    public SocialIdentity identify(String idToken, String nonce) {
        if (clientId.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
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
            return new SocialIdentity("APPLE", c.getSubject(), null, null);
        } catch (FailedException e) {
            throw e;
        } catch (Exception e) {
            throw new FailedException(INVALID);
        }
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
