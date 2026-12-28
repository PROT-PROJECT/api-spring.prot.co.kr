package kr.co.prot.api.auth;

import java.util.function.Supplier;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/** PHP OwnerMiddleware: 대표 토큰만 통과시킨다 (비밀번호 변경 전 토큰은 JwtAuthFilter 가 이미 걸렀다) */
@Component
public class OwnerRouteGate implements AuthorizationManager<RequestAuthorizationContext> {

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication auth = authentication.get();
        return new AuthorizationDecision(auth != null && auth.getPrincipal() instanceof Account a && a.type() == AccountType.OWNER);
    }
}
