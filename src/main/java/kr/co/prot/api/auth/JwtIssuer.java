package kr.co.prot.api.auth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PHP(tymon/jwt-auth) 와 같은 모양의 로그인 토큰을 만든다. PHP 가 읽을 수 있어야 하므로 필수 클레임(iss, iat, exp, nbf, jti, sub, prv)을
 * 모두 넣고 sub 는 글자, prv 는 계정 모델 이름의 sha1, jti 는 16자 영숫자, 헤더는 {"typ":"JWT","alg":"HS256"} 로 맞춘다.
 * exp 는 발급 시각 + 유지 시간(config jwt.ttl, 기본 43200분 = 30일)
 */
@Component
public class JwtIssuer {

    private static final char[] ALNUM = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final SecretKeySpec key;
    private final long ttlMinutes;
    private final SecureRandom random = new SecureRandom();

    public JwtIssuer(@Value("${prot.jwt.secret}") String secret, @Value("${prot.jwt.ttl:43200}") long ttlMinutes) {
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.ttlMinutes = ttlMinutes;
    }

    /** issuer: PHP 는 요청 주소(쿼리 뺀 url)를 iss 로 넣는다. 읽는 쪽은 iss 를 보지 않는다 */
    public String issue(AccountType type, long id, String issuer) {
        return issue(type, id, issuer, ttlMinutes);
    }

    /** 유지 시간을 따로 정한다 (대표가 로그인 상태 유지를 끄면 1일) */
    public String issue(AccountType type, long id, String issuer, long ttlMinutes) {
        return issue(type, id, issuer, Instant.now().getEpochSecond(), ttlMinutes);
    }

    String issue(AccountType type, long id, String issuer, long iat, long ttlMinutes) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("typ", "JWT");
        header.put("alg", "HS256");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("iat", iat);
        claims.put("exp", iat + ttlMinutes * 60);
        claims.put("nbf", iat);
        claims.put("jti", randomString(16));
        claims.put("sub", String.valueOf(id));
        claims.put("prv", type.prv());
        String signingInput = b64(header) + "." + b64(claims);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return signingInput + "." + B64.encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // 값은 글자와 숫자뿐이라 글자만 이스케이프하면 된다 (Jackson 을 쓰지 않는 이유: 버전마다 패키지가 달라 의존하지 않는다)
    private String b64(Map<String, Object> value) {
        StringBuilder sb = new StringBuilder("{");
        value.forEach((k, v) -> {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append('"').append(k).append("\":");
            if (v instanceof Number) {
                sb.append(v);
            } else {
                sb.append('"').append(v.toString().replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            }
        });
        return B64.encodeToString(sb.append('}').toString().getBytes(StandardCharsets.UTF_8));
    }

    private String randomString(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALNUM[random.nextInt(ALNUM.length)]);
        }
        return sb.toString();
    }
}
