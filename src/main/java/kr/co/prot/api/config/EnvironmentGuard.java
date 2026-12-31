package kr.co.prot.api.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * prot.environment 가 prod 가 아니면 인증번호 문자를 보내지 않는다. 환경 변수를 빠뜨린 채 운영 DB 로 뜨는 사고를 막으려고,
 * 로컬이 아닌 DB 에 붙는데 PROT_ENVIRONMENT 가 prod 가 아니면 시작하지 않는다 (일부러 시험 서버로 쓸 때만 PROT_ALLOW_NONPROD=true).
 */
@Component
public class EnvironmentGuard {

    private final String environment;
    private final String datasourceUrl;
    private final boolean allowNonProd;

    public EnvironmentGuard(@Value("${prot.environment:local}") String environment,
                            @Value("${spring.datasource.url:}") String datasourceUrl,
                            @Value("${PROT_ALLOW_NONPROD:false}") boolean allowNonProd) {
        this.environment = environment;
        this.datasourceUrl = datasourceUrl;
        this.allowNonProd = allowNonProd;
    }

    @PostConstruct
    void check() {
        boolean local = datasourceUrl.contains("//127.0.0.1") || datasourceUrl.contains("//localhost") || datasourceUrl.contains("//[::1]") || datasourceUrl.isBlank();
        if (!"prod".equals(environment) && !local && !allowNonProd) {
            throw new IllegalStateException("PROT_ENVIRONMENT 가 prod 가 아닌데 로컬이 아닌 DB 에 붙으려 합니다. 시험용 동작이 켜질 수 있어 시작하지 않습니다. 운영이면 PROT_ENVIRONMENT=prod 를 넣고, 시험 서버면 PROT_ALLOW_NONPROD=true 를 넣으세요.");
        }
    }
}
