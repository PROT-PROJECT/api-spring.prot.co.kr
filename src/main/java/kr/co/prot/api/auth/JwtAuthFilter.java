package kr.co.prot.api.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * PHP(tymon/jwt-auth) 가 발급한 JWT 를 읽어 로그인한 계정을 정한다.
 * 토큰이 없거나 올바르지 않으면 로그인하지 않은 요청으로 두고 넘긴다 (PHP 의 auth()->user() 가 null 인 것과 같다).
 * 로그인이 필요한 경로는 SecurityConfig 가 401 로 막는다.
 *
 * 확인하는 것 (PHP JWTGuard 와 같게): 서명(HS256, JWT_SECRET), 만료·시작 시각(leeway 0), prv(계정 종류), 블랙리스트(jwt_blacklists),
 * 계정이 지워지지 않았는지
 */
public class JwtAuthFilter extends OncePerRequestFilter {

    private final NimbusJwtDecoder decoder;
    private final JdbcClient jdbc;

    public JwtAuthFilter(NimbusJwtDecoder decoder, JdbcClient jdbc) {
        this.decoder = decoder;
        this.jdbc = jdbc;
        // tymon 의 leeway 기본값이 0 이라 Spring 의 기본 60초 여유를 쓰지 않는다
        decoder.setJwtValidator(new JwtTimestampValidator(Duration.ZERO));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            authenticate(header.substring(7).trim()).ifPresent(account -> {
                var auth = new UsernamePasswordAuthenticationToken(account, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + account.type().name())));
                SecurityContextHolder.getContext().setAuthentication(auth);
            });
        }
        chain.doFilter(request, response);
    }

    private Optional<Account> authenticate(String token) {
        try {
            Jwt jwt = decoder.decode(token);
            Optional<AccountType> type = AccountType.ofPrv(jwt.getClaimAsString("prv"));
            String sub = jwt.getSubject();
            String jti = jwt.getId();
            if (type.isEmpty() || sub == null || !sub.matches("\\d{1,18}") || jti == null || isBlacklisted(jti) || !exists(type.get(), Long.parseLong(sub))) {
                return Optional.empty();
            }
            if ((type.get() == AccountType.OWNER || type.get() == AccountType.ADMIN) && issuedBeforePasswordChange(type.get() == AccountType.OWNER ? "owners" : "admins", Long.parseLong(sub), jwt.getIssuedAt())) {
                return Optional.empty();
            }
            // 관리자 토큰은 exp 가 더 길어도 발급한 지 12시간이 지나면 막는다
            if (type.get() == AccountType.ADMIN && (jwt.getIssuedAt() == null
                    || !jwt.getIssuedAt().isAfter(Instant.now().minus(Duration.ofMinutes(AccountType.ADMIN_TOKEN_TTL_MINUTES))))) {
                return Optional.empty();
            }
            // TrainerMiddleware, UserMiddleware: 탈퇴 후 복구(restored_at)하면 그 전에 발급한 토큰은 되살리지 않는다 (복구한 그 초에 발급한 토큰은 통과)
            if ((type.get() == AccountType.USER || type.get() == AccountType.TRAINER) && issuedBefore(type.get().table(), "restored_at", Long.parseLong(sub), jwt.getIssuedAt())) {
                return Optional.empty();
            }
            return Optional.of(new Account(type.get(), Long.parseLong(sub)));
        } catch (JwtException e) {
            return Optional.empty();
        }
    }

    // OwnerMiddleware: 비밀번호를 바꾸기 전에 발급한 대표 토큰은 막는다 (바꾼 그 초에 발급한 토큰은 통과)
    private boolean issuedBeforePasswordChange(String table, long ownerId, Instant issuedAt) {
        return issuedBefore(table, "password_changed_at", ownerId, issuedAt);
    }

    // table, column 은 코드 상수만 넘긴다
    private boolean issuedBefore(String table, String column, long id, Instant issuedAt) {
        java.time.LocalDateTime changed = jdbc.sql("select " + column + " from " + table + " where id = :id").param("id", id)
                .query((rs, n) -> rs.getObject(1, java.time.LocalDateTime.class)).optional().orElse(null);
        return changed != null && (issuedAt == null ? 0 : issuedAt.getEpochSecond()) < changed.atZone(java.time.ZoneId.of("Asia/Seoul")).toEpochSecond();
    }

    // tymon Blacklist::has — 영원히 무효이거나 valid_until 이 지났으면 무효
    private boolean isBlacklisted(String jti) {
        return jdbc.sql("select valid_until from jwt_blacklists where jti = :jti and (expires_at is null or expires_at > :now)")
                .param("jti", jti).param("now", java.time.LocalDateTime.now(kr.co.prot.api.common.Dates.SEOUL))
                .query((rs, n) -> {
                    long validUntil = rs.getLong("valid_until");
                    return rs.wasNull() || validUntil <= Instant.now().getEpochSecond();
                })
                .optional().orElse(false);
    }

    // 계정 모델은 모두 SoftDeletes 라 지운 계정은 로그인으로 보지 않는다
    private boolean exists(AccountType type, long id) {
        return jdbc.sql("select count(*) from " + type.table() + " where id = :id and deleted_at is null")
                .param("id", id).query(Long.class).single() > 0;
    }
}
