package kr.co.prot.api.auth;

import org.springframework.stereotype.Component;

/** PHP throttle:verify (RouteServiceProvider::VERIFY_REQUESTS_PER_MINUTE = 30) — 인증번호 확인은 IP 당 1분에 30번. 통은 AuthThrottle 과 따로다 */
@Component("verifyThrottle")
public class VerifyThrottle extends AuthThrottle {

    @Override
    protected int limit() {
        return 30;
    }
}
