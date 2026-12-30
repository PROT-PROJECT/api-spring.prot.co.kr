package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 소셜 연결 관리 (Spring 전용, 회원 토큰). 내 연결 목록과 연결 해제.
 * 해제는 users 행을 잠그고 보며, 번호가 없는데 마지막 연결이면 막는다 (번호 없는 계정이 로그인 수단을 잃지 않게).
 * 해제된 뒤 카카오/Apple 쪽 정리(Apple 토큰 철회, 카카오 unlink)는 최선 노력이고 실패해도 해제는 된다.
 */
@RestController
public class SocialLinkController {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SocialRevoker revoker;

    public SocialLinkController(JdbcClient jdbc, TransactionTemplate tx, SocialRevoker revoker) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.revoker = revoker;
    }

    @GetMapping("/api/social/links")
    Map<String, Object> links() {
        long userId = CurrentAccount.get().orElseThrow().id();
        List<String> have = jdbc.sql("select provider from user_social_accounts where user_id = :u").param("u", userId).query(String.class).list();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("providers", List.of("KAKAO", "APPLE").stream().filter(have::contains).toList());
        return SignInController.success(data);
    }

    @DeleteMapping({"/api/social/kakao/link", "/api/social/apple/link"})
    Map<String, Object> unlink(HttpServletRequest request) {
        String provider = kr.co.prot.api.common.RequestPaths.of(request).contains("/kakao/") ? "KAKAO" : "APPLE";
        long userId = CurrentAccount.get().orElseThrow().id();
        Map<String, Object> removed = tx.execute(status -> {
            Map<String, Object> user = jdbc.sql("select contact from users where id = :id for update").param("id", userId).query().listOfRows().stream().findFirst().orElse(null);
            if (user == null) {
                throw new ModelNotFoundException("App\\Models\\User", userId);
            }
            List<Map<String, Object>> rows = jdbc.sql("select id, provider, provider_user_id, provider_refresh_token from user_social_accounts where user_id = :u").param("u", userId).query().listOfRows();
            Map<String, Object> mine = rows.stream().filter(r -> provider.equals(r.get("provider"))).findFirst().orElse(null);
            if (mine == null) {
                throw new ModelNotFoundException("App\\Models\\UserSocialAccount", provider);
            }
            if (user.get("contact") == null && rows.size() == 1) {
                throw new FailedException("휴대폰 번호를 인증한 뒤 해제할 수 있습니다.");
            }
            jdbc.sql("delete from user_social_accounts where id = :id").param("id", mine.get("id")).update();
            // 해제한 방법이 이메일로 다시 붙지 않게 남은 연결의 이메일을 빈 글자로 표시하고 (로그인해도 다시 채우지 않는다),
            // 연결을 모두 지우거나 새로 이어도 남도록 회원 단위로도 적는다
            jdbc.sql("insert ignore into user_social_unlinks (user_id, created_at) values (:u, :now)").param("u", userId).param("now", LocalDateTime.now(Dates.SEOUL).withNano(0)).update();
            jdbc.sql("update user_social_accounts set email = '' where user_id = :u").param("u", userId).update();
            return mine;
        });
        if ("APPLE".equals(provider)) {
            revoker.revokeAppleToken(AccountType.USER, (String) removed.get("provider_user_id"), (String) removed.get("provider_refresh_token"));
        } else {
            revoker.unlinkKakao(AccountType.USER, (String) removed.get("provider_user_id"));   // 어드민 키가 없거나 실패해도 연결은 이미 해제됐다. 트레이너 쪽이 같은 카카오 계정을 쓰면 끊지 않는다
        }
        return SignInController.success(null);
    }
}
