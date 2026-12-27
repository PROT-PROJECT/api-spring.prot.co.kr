package kr.co.prot.api.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * PHP config/cors.php 와 같다: 모든 출처, 모든 메서드·헤더 허용, 자격 증명 허용(supports_credentials), max_age 0.
 * 인증은 Bearer 토큰이라 쿠키가 없어 출처를 가려 받는 이득이 없고, 앱(capacitor)·웹·개발 주소가 모두 쓴다.
 * 보안 필터보다 앞에 두어 401 이나 오류 응답에도 헤더가 붙게 한다 (브라우저가 오류 본문을 읽으려면 필요).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorsFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String origin = req.getHeader("Origin");
        res.addHeader("Vary", "Origin");
        if (origin == null) {
            chain.doFilter(req, res);
            return;
        }
        String method = req.getHeader("Access-Control-Request-Method");
        if ("OPTIONS".equals(req.getMethod()) && method != null) {
            // 프리플라이트: 요청한 메서드와 헤더를 그대로 허용한다
            res.setStatus(204);
            res.setHeader("Access-Control-Allow-Origin", origin);
            res.setHeader("Access-Control-Allow-Methods", method);
            String headers = req.getHeader("Access-Control-Request-Headers");
            if (headers != null) {
                res.setHeader("Access-Control-Allow-Headers", headers);
            }
            res.setHeader("Access-Control-Allow-Credentials", "true");
            res.setHeader("Access-Control-Max-Age", "0");
            res.addHeader("Vary", "Access-Control-Request-Method");
            res.addHeader("Vary", "Access-Control-Request-Headers");
            return;
        }
        res.setHeader("Access-Control-Allow-Origin", origin);
        res.setHeader("Access-Control-Allow-Credentials", "true");
        chain.doFilter(req, res);
    }
}
