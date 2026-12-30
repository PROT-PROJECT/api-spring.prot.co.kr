package kr.co.prot.api.config;

import kr.co.prot.api.auth.UserRouteAccess;
import kr.co.prot.api.auth.UserRoutes;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final UserRouteAccess userRouteAccess;
    private final kr.co.prot.api.auth.AuthThrottle authThrottle;

    private final kr.co.prot.api.auth.VerifyThrottle verifyThrottle;

    public WebConfig(UserRouteAccess userRouteAccess, kr.co.prot.api.auth.AuthThrottle authThrottle, kr.co.prot.api.auth.VerifyThrottle verifyThrottle) {
        this.verifyThrottle = verifyThrottle;
        this.userRouteAccess = userRouteAccess;
        this.authThrottle = authThrottle;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(userRouteAccess).addPathPatterns(UserRoutes.PATTERNS);
        registry.addInterceptor(authThrottle).addPathPatterns(kr.co.prot.api.auth.AuthRoutes.PATTERNS);
        registry.addInterceptor(authThrottle).addPathPatterns("/api/social/kakao/link", "/api/social/apple/link", "/api/users/me/contact/merge");   // 카카오를 부르는 회원 경로도 같은 통
        // PHP RouteServiceProvider 의 client-error 30, install-click 300, app-install 10, upload 30 (분당, IP 마다)
        registry.addInterceptor(new kr.co.prot.api.auth.FixedWindowThrottle(30)).addPathPatterns("/api/client-errors");
        registry.addInterceptor(new kr.co.prot.api.auth.FixedWindowThrottle(300)).addPathPatterns("/api/app-install-clicks");
        registry.addInterceptor(new kr.co.prot.api.auth.FixedWindowThrottle(10)).addPathPatterns("/api/app-installs");
        registry.addInterceptor(new kr.co.prot.api.auth.FixedWindowThrottle(5)).addPathPatterns("/api/admin/password-reset/code");   // PHP throttle:admin-password-code (auth 묶음 안쪽)
        registry.addInterceptor(new kr.co.prot.api.auth.FixedWindowThrottle(10)).addPathPatterns("/api/admin/password-reset");   // PHP throttle:admin-password-reset
        registry.addInterceptor(new kr.co.prot.api.auth.FixedWindowThrottle(30)).addPathPatterns("/api/images");   // throttle:upload
        registry.addInterceptor(verifyThrottle).addPathPatterns(kr.co.prot.api.auth.AuthRoutes.CONTACT_VERIFY);
    }
}
