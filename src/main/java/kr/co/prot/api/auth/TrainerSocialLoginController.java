package kr.co.prot.api.auth;

import com.nimbusds.jwt.JWTClaimsSet;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.co.prot.api.common.Dates;
import kr.co.prot.api.common.FailedException;
import kr.co.prot.api.scheduler.WithdrawnAccountEraser;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 트레이너 카카오, Apple 로그인 (Spring 전용, PHP 에 없다). trainers.contact 는 번호가 꼭 있어야 해서 회원처럼 소셜만으로 계정을 만들지 않는다.
 * 처음 한 번은 번호 로그인, 가입을 거치고, 로그인된 뒤 /api/trainer/social/link 로 소셜 계정을 붙인다. 이후에는 그 소셜 계정만으로 로그인된다.
 * 소셜 계정은 공급자가 준 id 로만 찾는다 (trainer_social_accounts). 번호나 이메일이 같다고 자동으로 붙이지 않는다.
 * 연결이 없거나 연결된 트레이너가 탈퇴한 상태면 link_required 와 10분짜리 link_ticket 을 준다 (탈퇴 복구는 번호 로그인 화면이 한다).
 * 티켓은 aud 가 달라서 회원 가입 티켓과 서로 바꿔 쓸 수 없다. 정지된 계정은 번호 로그인과 같은 문구로 거절한다
 */
@RestController
public class TrainerSocialLoginController {

    static final String AUD = "trainer_social_link";
    private static final String SUSPENDED = "이용이 정지된 계정입니다.";
    private static final long TICKET_TTL_MS = 600_000;
    private static final int REJOIN_BLOCKED_DAYS = 7;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final SignInController auth;
    private final KakaoClient kakao;
    private final AppleVerifier apple;
    private final SignupTicket tickets;
    private final SocialTokenCrypto crypto;
    private final WithdrawnAccountEraser eraser;
    private final SocialRevoker revoker;

    public TrainerSocialLoginController(JdbcClient jdbc, TransactionTemplate tx, SignInController auth, KakaoClient kakao, AppleVerifier apple, SignupTicket tickets, SocialTokenCrypto crypto, WithdrawnAccountEraser eraser, SocialRevoker revoker) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.auth = auth;
        this.kakao = kakao;
        this.apple = apple;
        this.tickets = tickets;
        this.crypto = crypto;
        this.eraser = eraser;
        this.revoker = revoker;
    }

    @PostMapping("/api/trainer/social/kakao")
    Map<String, Object> kakaoLogin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return login(kakao.identify(SocialLoginController.str(body, "code"), SocialLoginController.str(body, "redirect_uri")), request);
    }

    @PostMapping("/api/trainer/social/apple")
    Map<String, Object> appleLogin(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {
        return login(apple.identify(SocialLoginController.str(body, "code"), SocialLoginController.str(body, "redirect_uri"),
                SocialLoginController.optional(body, "nonce"), SocialLoginController.optional(body, "name")), request);
    }

    private Map<String, Object> login(SocialIdentity who, HttpServletRequest request) {
        List<Map<String, Object>> linked = jdbc.sql("select t.* from trainer_social_accounts s join trainers t on t.id = s.trainer_id where s.provider = :p and s.provider_user_id = :i")
                .param("p", who.provider()).param("i", who.id()).query().listOfRows();
        if (!linked.isEmpty()) {
            Map<String, Object> t = linked.get(0);
            String contact = (String) t.get("contact");
            if (t.get("suspended_at") != null || (contact != null && auth.isContactSuspended(AccountType.TRAINER, contact))) {
                throw new FailedException(SUSPENDED);
            }
            if (t.get("deleted_at") == null) {
                storeToken(who);
                return auth.withToken(AccountType.TRAINER, ((Number) t.get("id")).longValue(), request, "result", "signed_in");
            }
            // 탈퇴한 계정에는 새 Apple 토큰을 남기지도 티켓에 싣지도 않는다 (복구하지 않으면 철회할 기회가 없다)
            revoker.revokeAppleToken(AccountType.TRAINER, who.id(), crypto.encrypt(who.refreshToken()));
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("provider", who.provider());
        claims.put("puid", who.id());
        String rt = linked.isEmpty() ? crypto.encrypt(who.refreshToken()) : null;
        if (rt != null) {
            claims.put("rt", rt);
        }
        return SignInController.success(SignInController.map("result", "link_required", "link_ticket", tickets.issueFor(AUD, TICKET_TTL_MS, claims)));
    }

    /** 로그인한 트레이너 계정에 link_required 에서 받은 티켓의 소셜 계정을 붙인다 */
    @PostMapping("/api/trainer/social/link")
    Map<String, Object> link(@RequestBody(required = false) Map<String, Object> body) {
        JWTClaimsSet c = tickets.readFor(SocialLoginController.str(body, "link_ticket", "연결 정보"), AUD);
        String provider;
        String puid;
        String rt;
        try {
            provider = c.getStringClaim("provider");
            puid = c.getStringClaim("puid");
            rt = c.getStringClaim("rt");
        } catch (java.text.ParseException e) {
            throw new FailedException(SignupTicket.INVALID);
        }
        if (puid == null || !List.of("KAKAO", "APPLE").contains(provider)) {
            throw new FailedException(SignupTicket.INVALID);
        }
        long trainerId = CurrentAccount.get().orElseThrow().id();
        String label = "KAKAO".equals(provider) ? "카카오" : "Apple";
        String taken = "이미 다른 계정에 연결된 " + label + " 계정입니다.";
        try {
            tx.executeWithoutResult(st -> {
                // 행을 잠근 뒤 다시 본다: 토큰을 받은 뒤 정지됐거나 (그 사이) 탈퇴했으면 잇지 않는다
                List<Map<String, Object>> me = jdbc.sql("select deleted_at, suspended_at, contact from trainers where id = :id for update").param("id", trainerId).query().listOfRows();
                if (me.isEmpty() || me.get(0).get("deleted_at") != null) {
                    throw new FailedException("로그인이 필요합니다.");
                }
                if (me.get(0).get("suspended_at") != null || (me.get(0).get("contact") != null && auth.isContactSuspended(AccountType.TRAINER, (String) me.get(0).get("contact")))) {
                    throw new FailedException(SUSPENDED);
                }
                List<Map<String, Object>> owner = jdbc.sql("select id, trainer_id from trainer_social_accounts where provider = :p and provider_user_id = :i for update")
                        .param("p", provider).param("i", puid).query().listOfRows();
                if (!owner.isEmpty()) {
                    long ownerId = ((Number) owner.get(0).get("trainer_id")).longValue();
                    if (ownerId == trainerId) {
                        if (rt != null) {
                            jdbc.sql("update trainer_social_accounts set provider_refresh_token = :t where id = :id").param("t", rt).param("id", owner.get(0).get("id")).update();
                        }
                        return;
                    }
                    // 다른 트레이너에게 붙어 있어도 그 트레이너가 탈퇴하고 7일이 지났으면(복구할 수 없다) 옛 연결을 지우고 붙인다.
                    // 정지했거나 신고를 확인 중이라 개인정보 삭제가 연결을 남겨 둔 계정(WithdrawnAccountEraser 와 같은 기준)의 연결은 옮기지 않는다
                    List<Map<String, Object>> old = jdbc.sql("select deleted_at, suspended_at from trainers where id = :id").param("id", ownerId).query().listOfRows();
                    if (old.isEmpty() || old.get(0).get("deleted_at") == null || old.get(0).get("suspended_at") != null || eraser.hasPendingReport("trainer", ownerId)
                            || !LocalDateTime.parse(SignInController.ts(old.get(0).get("deleted_at")).replace(' ', 'T')).plusDays(REJOIN_BLOCKED_DAYS).isBefore(LocalDateTime.now(Dates.SEOUL))) {
                        throw new FailedException(taken);
                    }
                    jdbc.sql("delete from trainer_social_accounts where id = :id").param("id", owner.get(0).get("id")).update();
                }
                if (jdbc.sql("select count(*) from trainer_social_accounts where trainer_id = :t and provider = :p").param("t", trainerId).param("p", provider).query(Long.class).single() > 0) {
                    throw new FailedException("이미 다른 " + label + " 계정이 연결된 계정입니다.");
                }
                LocalDateTime now = LocalDateTime.now(Dates.SEOUL).withNano(0);
                jdbc.sql("insert into trainer_social_accounts (trainer_id, provider, provider_user_id, provider_refresh_token, created_at, updated_at) values (:t, :p, :i, :r, :now, :now)")
                        .param("t", trainerId).param("p", provider).param("i", puid).param("r", rt, java.sql.Types.LONGVARCHAR).param("now", now).update();
            });
        } catch (DuplicateKeyException e) {
            throw new FailedException(taken);
        }
        return SignInController.success(SignInController.map("linked", true));
    }

    /** 로그인할 때마다 Apple 이 준 새 refresh_token 으로 바꿔 둔다 (키가 없거나 토큰이 없으면 그대로) */
    private void storeToken(SocialIdentity who) {
        String enc = crypto.encrypt(who.refreshToken());
        if (enc != null) {
            jdbc.sql("update trainer_social_accounts set provider_refresh_token = :t where provider = :p and provider_user_id = :i").param("t", enc).param("p", who.provider()).param("i", who.id()).update();
        }
    }
}
