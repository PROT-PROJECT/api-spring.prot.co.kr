package kr.co.prot.api.auth;

import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/**
 * PHP UserMiddleware: 회원 토큰(가드 api)만 통과시킨다. 트레이너, 대표, 관리자 토큰은 401 이다.
 * 관리자가 이용을 정지한(suspended_at) 회원의 토큰도 끊는다. 앱은 401 에 로그인 화면으로 간다
 */
@Component
public class UserAccess implements AuthorizationManager<RequestAuthorizationContext> {

    private final JdbcClient jdbc;

    public UserAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication auth = authentication.get();
        boolean allowed = auth != null && auth.getPrincipal() instanceof Account a && a.type() == AccountType.USER && !isSuspended(a.id());
        return new AuthorizationDecision(allowed);
    }

    private boolean isSuspended(long userId) {
        return jdbc.sql("select count(*) from users where id = :id and suspended_at is not null").param("id", userId).query(Long.class).single() > 0;
    }
}
