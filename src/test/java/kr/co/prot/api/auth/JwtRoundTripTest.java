package kr.co.prot.api.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/** 발급한 토큰을 읽는 쪽(SecurityConfig 와 같은 디코더)이 그대로 읽는지, 변조·만료·다른 비밀키는 거부하는지 */
class JwtRoundTripTest {

    private static final String SECRET = "test-only-secret-test-only-secret-test-only";

    private static NimbusJwtDecoder decoder(String secret) {
        return NimbusJwtDecoder.withSecretKey(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).macAlgorithm(MacAlgorithm.HS256).build();
    }

    private final JwtIssuer issuer = new JwtIssuer(SECRET, 43200);

    @Test
    void 발급한_토큰의_클레임을_읽는다() {
        Jwt jwt = decoder(SECRET).decode(issuer.issue(AccountType.TRAINER, 77, "http://x/api/trainer/sign-in"));
        assertEquals("77", jwt.getSubject());
        assertEquals(AccountType.TRAINER.prv(), jwt.getClaimAsString("prv"));
        assertEquals(16, jwt.getId().length());
        assertEquals(43200L * 60, jwt.getExpiresAt().getEpochSecond() - jwt.getIssuedAt().getEpochSecond());
    }

    @Test
    void 변조_다른_비밀키_만료는_거부한다() {
        String token = issuer.issue(AccountType.USER, 1, "x");
        String tampered = token.substring(0, token.length() - 3) + (token.endsWith("AAA") ? "BBB" : "AAA");
        assertThrows(JwtException.class, () -> decoder(SECRET).decode(tampered));
        assertThrows(JwtException.class, () -> decoder("another-secret-another-secret-another-secret").decode(token));
        String expired = issuer.issue(AccountType.USER, 1, "x", java.time.Instant.now().getEpochSecond() - 1000, 1);
        assertThrows(JwtException.class, () -> decoder(SECRET).decode(expired));
        assertTrue(token.split("\\.").length == 3);
    }

    @Test
    void 계정_종류마다_prv_가_다르다() {
        assertTrue(java.util.Arrays.stream(AccountType.values()).map(AccountType::prv).distinct().count() == AccountType.values().length);
    }
}
