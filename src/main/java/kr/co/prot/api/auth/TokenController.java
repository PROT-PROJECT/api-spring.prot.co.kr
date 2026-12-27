package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * PHP AuthController::logout, renewToken (회원), Trainer\AuthController (트레이너). 토큰을 블랙리스트(jwt_blacklists)에 넣는다.
 * 블랙리스트는 PHP(JwtBlacklistStorage)와 같은 표를 쓴다: valid_until(초, 이 시각부터 무효), expires_at(이 시각에 행을 지운다)
 */
@RestController
public class TokenController {

    private static final long REFRESH_TTL_MINUTES = 20160;   // config jwt.refresh_ttl
    private static final long RENEWED_TOKEN_GRACE_SECONDS = 60;   // Constants::RENEWED_TOKEN_GRACE_SECONDS

    private final JdbcClient jdbc;
    private final NimbusJwtDecoder decoder;
    private final JwtIssuer issuer;

    public TokenController(JdbcClient jdbc, NimbusJwtDecoder decoder, JwtIssuer issuer) {
        this.jdbc = jdbc;
        this.decoder = decoder;
        this.issuer = issuer;
    }

    @PostMapping({"/api/logout", "/api/trainer/logout"})
    Map<String, Object> logout(HttpServletRequest request) {
        blacklist(request, 0);
        return success(null);
    }

    /** 앱을 열 때 지금 토큰으로 새 30일 토큰을 받는다. 예전 토큰은 60초 더 받는다 */
    @PostMapping({"/api/renew-token", "/api/trainer/renew-token"})
    Map<String, Object> renew(HttpServletRequest request) {
        blacklist(request, RENEWED_TOKEN_GRACE_SECONDS);
        Account account = CurrentAccount.get().orElseThrow();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", issuer.issue(account.type(), account.id(), request.getRequestURL().toString()));
        return success(data);
    }

    // tymon Blacklist::add — 이미 들어 있으면 그대로 두고, 아니면 (지금 + 유예) 부터 무효로 넣는다
    private void blacklist(HttpServletRequest request, long graceSeconds) {
        Jwt jwt = decoder.decode(request.getHeader("Authorization").substring(7).trim());
        long already = jdbc.sql("select count(*) from jwt_blacklists where jti = :jti and (expires_at is null or expires_at > :now)")
                .param("jti", jwt.getId()).param("now", LocalDateTime.now(Dates.SEOUL)).query(Long.class).single();
        if (already > 0) {
            return;
        }
        long nowSec = Instant.now().getEpochSecond();
        long exp = jwt.getExpiresAt().getEpochSecond();
        long iat = jwt.getIssuedAt().getEpochSecond();
        // getMinutesUntilExpired: (exp 와 iat + refresh_ttl 중 늦은 것) + 1분 까지 남은 분, 올림
        long expiration = Math.max(exp, iat + REFRESH_TTL_MINUTES * 60) + 60;
        long minutes = (long) Math.ceil(Math.abs(expiration - nowSec) / 60.0);
        jdbc.sql("insert into jwt_blacklists (jti, valid_until, expires_at) values (:jti, :v, :e) on duplicate key update valid_until = values(valid_until), expires_at = values(expires_at)")
                .param("jti", jwt.getId()).param("v", nowSec + graceSeconds)
                .param("e", LocalDateTime.now(Dates.SEOUL).plusMinutes(minutes)).update();
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("message", "성공적으로 처리되었습니다.");
        return body;
    }
}
