package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Rules;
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
    private final SocialRevoker revoker;

    public TokenController(JdbcClient jdbc, NimbusJwtDecoder decoder, JwtIssuer issuer, SocialRevoker revoker) {
        this.revoker = revoker;
        this.jdbc = jdbc;
        this.decoder = decoder;
        this.issuer = issuer;
    }

    @PostMapping({"/api/logout", "/api/trainer/logout", "/api/owner/logout"})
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

    /** 회원 탈퇴 (PHP UserController::destroy): 사유를 남기고 soft delete, 기기 토큰을 지우고 이 요청의 토큰을 끊는다 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/users")
    Map<String, Object> withdrawUser(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return withdraw(AccountType.USER, body, request, List.of("UNSUPPORTED_GYM", "PRICE", "APP_ERROR", "SLOW_ANSWER", "PAYMENT", "ETC"));
    }

    /** 트레이너 탈퇴 (Trainer\\TrainerController::destroy). 소속, 이용권, 수업 등은 그대로 둔다 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/trainer/trainers")
    Map<String, Object> withdrawTrainer(@org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return withdraw(AccountType.TRAINER, body, request, List.of("RARELY_USED", "INCONVENIENT", "MISSING_FEATURE", "PRIVACY", "ETC"));
    }

    private Map<String, Object> withdraw(AccountType type, Map<String, Object> body, HttpServletRequest request, List<String> reasons) {
        Object raw = body == null ? null : body.get("withdraw_reason");
        Rules rules = new Rules(raw == null ? Map.of() : Map.of("withdraw_reason", raw.toString()), Map.of());
        rules.in("withdraw_reason", reasons).validate();
        Account account = CurrentAccount.get().orElseThrow();
        LocalDateTime now = LocalDateTime.now(Dates.SEOUL);
        jdbc.sql("update " + type.table() + " set withdraw_reason = :r, deleted_at = :now, updated_at = :now where id = :id")
                .param("r", rules.get("withdraw_reason"), java.sql.Types.VARCHAR).param("now", now).param("id", account.id()).update();
        jdbc.sql("delete from push_tokens where account_type = :t and account_id = :id").param("t", type.morph()).param("id", account.id()).update();
        blacklist(request, 0);
        if (type == AccountType.USER) {
            revoker.revokeApple(account.id());   // 실패해도 탈퇴는 성공 (Apple 심사: 탈퇴 때 토큰 철회)
            revoker.unlinkKakao(account.id());   // 카카오 연결 끊기, 같은 원칙
        }
        return success(null);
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
