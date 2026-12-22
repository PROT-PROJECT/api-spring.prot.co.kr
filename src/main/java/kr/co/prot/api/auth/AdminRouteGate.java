package kr.co.prot.api.auth;

import java.util.function.Supplier;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

/** PHP AdminMiddleware: 관리자 토큰만 통과시킨다 (역할 검사는 AdminRoleFilter) */
@Component
public class AdminRouteGate implements AuthorizationManager<RequestAuthorizationContext> {

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication auth = authentication.get();
        return new AuthorizationDecision(auth != null && auth.getPrincipal() instanceof Account a && a.type() == AccountType.ADMIN);
    }
}
