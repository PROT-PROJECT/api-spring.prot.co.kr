package kr.co.prot.api.config;

import kr.co.prot.api.auth.UserRouteAccess;
import kr.co.prot.api.auth.UserRoutes;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final UserRouteAccess userRouteAccess;

    public WebConfig(UserRouteAccess userRouteAccess) {
        this.userRouteAccess = userRouteAccess;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(userRouteAccess).addPathPatterns(UserRoutes.PATTERNS);
    }
}
