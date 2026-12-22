package kr.co.prot.api.auth;

import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** 지금 요청의 로그인한 계정 (없으면 비어 있다) */
public final class CurrentAccount {

    private CurrentAccount() {
    }

    public static Optional<Account> get() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Account a ? Optional.of(a) : Optional.empty();
    }
}
