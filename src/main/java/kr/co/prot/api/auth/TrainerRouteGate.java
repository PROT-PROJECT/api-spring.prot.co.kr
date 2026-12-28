package kr.co.prot.api.auth;

import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/** PHP TrainerMiddleware: 트레이너 토큰만 통과시키고, 관리자가 이용을 정지한(suspended_at) 트레이너의 토큰은 끊는다 */
@Component
public class TrainerRouteGate implements AuthorizationManager<RequestAuthorizationContext> {

    private final JdbcClient jdbc;

    public TrainerRouteGate(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication auth = authentication.get();
        boolean allowed = auth != null && auth.getPrincipal() instanceof Account a && a.type() == AccountType.TRAINER
                && jdbc.sql("select count(*) from trainers where id = :id and suspended_at is not null").param("id", a.id()).query(Long.class).single() == 0;
        return new AuthorizationDecision(allowed);
    }
}
