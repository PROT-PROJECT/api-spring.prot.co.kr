package kr.co.prot.api.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;
import kr.co.prot.api.common.FailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 소셜 가입 티켓: 인가 코드는 한 번만 쓸 수 있어서, 약관 동의를 받으러 가는 동안 "이 공급자의 이 사람을 확인했다"는 것을 서버가 서명해 둔다 (10분).
 * 로그인 토큰과 같은 비밀키를 쓰되 aud 가 social_signup 이고 prv(계정 종류)가 없어서 로그인 토큰으로는 쓰이지 않고, 로그인 토큰도 티켓으로 쓰이지 않는다.
 * 카카오가 준 인증 번호와 Apple 이름도 서명 안에 있어 앱이 바꿀 수 없다
 */
@Component
public class SignupTicket {

    static final String AUD = "social_signup";
    static final String INVALID = "가입 정보가 올바르지 않거나 만료되었습니다. 다시 시도해 주세요.";
    private static final long TTL_MS = 600_000;

    private final byte[] secret;

    public SignupTicket(@Value("${prot.jwt.secret}") String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** 코드는 한 번만 쓸 수 있어 가입 동의를 받는 동안 Apple refresh_token 과 이메일을 암호화해 티켓에 실어 둔다 (앱은 읽지 못한다). 암호화 키가 없으면 둘 다 싣지 않는다 */
    public String issue(SocialIdentity who, SocialTokenCrypto crypto) {
        try {
            JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().audience(AUD).jwtID(UUID.randomUUID().toString()).issueTime(new Date())
                    .expirationTime(new Date(System.currentTimeMillis() + TTL_MS)).claim("provider", who.provider()).claim("puid", who.id());
            if (who.phone() != null) {
                c.claim("phone", who.phone());
            }
            String refresh = crypto.encrypt(who.refreshToken());
            if (refresh != null) {
                c.claim("rt", refresh);
            }
            String email = crypto.encrypt(who.email());
            if (email != null) {
                c.claim("em", email);
            }
            if (who.name() != null) {
                c.claim("name", who.name());
            }
            SignedJWT j = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), c.build());
            j.sign(new MACSigner(secret));
            return j.serialize();
        } catch (com.nimbusds.jose.JOSEException e) {
            throw new IllegalStateException("서명 실패");
        }
    }

    /** 다른 용도(aud)의 서명 티켓 (번호 연결 확인, 탈퇴 복구). 변조, 만료, 용도가 다르면 403 */
    public String issueFor(String aud, long ttlMs, java.util.Map<String, Object> claims) {
        try {
            JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().audience(aud).jwtID(UUID.randomUUID().toString()).issueTime(new Date()).expirationTime(new Date(System.currentTimeMillis() + ttlMs));
            claims.forEach(c::claim);
            SignedJWT j = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), c.build());
            j.sign(new MACSigner(secret));
            return j.serialize();
        } catch (com.nimbusds.jose.JOSEException e) {
            throw new IllegalStateException("서명 실패");
        }
    }

    public JWTClaimsSet readFor(String ticket, String aud) {
        try {
            SignedJWT j = SignedJWT.parse(ticket);
            JWTClaimsSet c = j.getJWTClaimsSet();
            if (!JWSAlgorithm.HS256.equals(j.getHeader().getAlgorithm()) || !j.verify(new MACVerifier(secret)) || c.getAudience() == null || !c.getAudience().contains(aud)
                    || c.getExpirationTime() == null || c.getExpirationTime().getTime() < System.currentTimeMillis()) {
                throw new FailedException(INVALID);
            }
            return c;
        } catch (FailedException e) {
            throw e;
        } catch (Exception e) {
            throw new FailedException(INVALID);
        }
    }

    /** 변조, 만료, 다른 공급자면 403 */
    public SocialIdentity read(String ticket, String provider, SocialTokenCrypto crypto) {
        try {
            SignedJWT j = SignedJWT.parse(ticket);
            JWTClaimsSet c = j.getJWTClaimsSet();
            if (!JWSAlgorithm.HS256.equals(j.getHeader().getAlgorithm()) || !j.verify(new MACVerifier(secret)) || c.getAudience() == null || !c.getAudience().contains(AUD)
                    || c.getExpirationTime() == null || c.getExpirationTime().getTime() < System.currentTimeMillis() || !provider.equals(c.getStringClaim("provider"))
                    || c.getStringClaim("puid") == null) {
                throw new FailedException(INVALID);
            }
            return new SocialIdentity(provider, c.getStringClaim("puid"), c.getStringClaim("phone"), c.getStringClaim("name"), crypto.decrypt(c.getStringClaim("rt")), crypto.decrypt(c.getStringClaim("em")));
        } catch (FailedException e) {
            throw e;
        } catch (Exception e) {
            throw new FailedException(INVALID);
        }
    }
}
