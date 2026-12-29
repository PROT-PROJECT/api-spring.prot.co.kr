package kr.co.prot.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.common.ModelNotFoundException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 소셜 연결 관리 (Spring 전용, 회원 토큰). 내 연결 목록과 연결 해제.
 * 해제는 users 행을 잠그고 보며, 번호가 없는데 마지막 연결이면 막는다 (번호 없는 계정이 로그인 수단을 잃지 않게).
 * 해제된 뒤 카카오/Apple 쪽 정리(Apple 토큰 철회, 카카오 unlink)는 최선 노력이고 실패해도 해제는 된다.
 */
@RestController
public class SocialLinkController {

    private static final long DEVICE_TICKET_TTL_MS = 30L * 24 * 3600 * 1000;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SocialRevoker revoker;
    private final SignupTicket tickets;

    public SocialLinkController(JdbcClient jdbc, TransactionTemplate tx, SocialRevoker revoker, SignupTicket tickets) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.revoker = revoker;
        this.tickets = tickets;
    }

    /**
     * 로그아웃 직전에 화면이 받아 두는 "이 기기의 회원" 표식 (서명된 30일짜리 값). 같은 기기에서 다른 공급자로 처음 로그인할 때 보내면 SocialLoginController 가 그 회원에 붙인다.
     * 로그인 토큰, 가입 티켓과 용도(aud)가 달라 이 용도 말고는 쓸 수 없다. 값은 응답으로만 주고 저장하거나 기록하지 않는다
     */
    @PostMapping("/api/social/device-ticket")
    Map<String, Object> deviceTicket() {
        long userId = CurrentAccount.get().orElseThrow().id();
        return SignInController.success(SignInController.map("device_ticket", tickets.issueFor(SocialLoginController.DEVICE_AUD, DEVICE_TICKET_TTL_MS, Map.of("user_id", userId))));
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
