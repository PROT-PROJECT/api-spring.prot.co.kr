package kr.co.prot.api.config;

import java.nio.charset.StandardCharsets;
import javax.crypto.spec.SecretKeySpec;
import kr.co.prot.api.auth.AdminRoleFilter;
import kr.co.prot.api.auth.AdminRouteGate;
import kr.co.prot.api.auth.AdminRoutes;
import kr.co.prot.api.auth.JwtAuthFilter;
import kr.co.prot.api.auth.OwnerRouteGate;
import kr.co.prot.api.auth.OwnerRoutes;
import kr.co.prot.api.auth.TrainerRouteGate;
import kr.co.prot.api.auth.UsableCenterFilter;
import kr.co.prot.api.auth.TrainerRoutes;
import kr.co.prot.api.auth.UserAccess;
import kr.co.prot.api.auth.UserRoutes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    // PHP 의 로그인 필요 응답 (Laravel 예외 처리기)
    private static final String UNAUTHENTICATED = "{\"message\":\"로그인이 필요합니다.\",\"status_code\":401}";

    // PHP 와 같은 JWT_SECRET 을 써야 PHP 가 발급한 토큰을 읽는다. 값은 저장소에 두지 않고 환경 변수로 받는다
    @Bean
    NimbusJwtDecoder jwtDecoder(@Value("${prot.jwt.secret}") String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET 환경 변수가 필요합니다 (PHP 서버와 같은 값)");
        }
        return NimbusJwtDecoder.withSecretKey(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
    }

    private static void unauthenticated(jakarta.servlet.http.HttpServletResponse res) throws java.io.IOException {
        res.setStatus(401);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.setCharacterEncoding("UTF-8");
        res.getWriter().write(UNAUTHENTICATED);
    }

    // 옮긴 경로만 연다. 나머지는 닫아 둔다 (아직 PHP 가 처리한다)
    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, NimbusJwtDecoder decoder, JdbcClient jdbc, UserAccess userAccess, TrainerRouteGate trainerGate, OwnerRouteGate ownerGate, AdminRouteGate adminGate, kr.co.prot.api.center.CenterService centerService,
                                    @org.springframework.beans.factory.annotation.Value("${prot.api-throttle.per-minute:500}") int apiPerMinute) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new JwtAuthFilter(decoder, jdbc), UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new kr.co.prot.api.auth.ApiThrottleFilter(apiPerMinute), JwtAuthFilter.class)
                .addFilterAfter(new UsableCenterFilter(jdbc, centerService), JwtAuthFilter.class)
                .addFilterAfter(new AdminRoleFilter(jdbc), JwtAuthFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health", "/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/centers", "/api/centers/*").permitAll()
                        .requestMatchers(HttpMethod.POST, kr.co.prot.api.auth.AuthRoutes.PATTERNS).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/client-errors", "/api/app-install-clicks", "/api/app-installs").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/images").permitAll()   // 대표, 관리자 확인은 컨트롤러가 한다 (PHP ImageRequest::authorize, 로그인 가드 없는 경로)
                        .requestMatchers(HttpMethod.POST, kr.co.prot.api.auth.AuthRoutes.CONTACT_SEND).permitAll()
                        .requestMatchers(HttpMethod.POST, kr.co.prot.api.auth.AuthRoutes.CONTACT_VERIFY).permitAll()
                        .requestMatchers(UserRoutes.PATTERNS).access(userAccess)
                        .requestMatchers(TrainerRoutes.PATTERNS).access(trainerGate)
                        .requestMatchers(OwnerRoutes.PATTERNS).access(ownerGate)
                        .requestMatchers(AdminRoutes.PATTERNS).access(adminGate)
                        .anyRequest().denyAll())
                // 로그인하지 않았거나 다른 종류의 토큰이어도 PHP 는 모두 401 이다
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> unauthenticated(res))
                        .accessDeniedHandler((req, res, ex) -> unauthenticated(res)))
                .build();
    }
}
