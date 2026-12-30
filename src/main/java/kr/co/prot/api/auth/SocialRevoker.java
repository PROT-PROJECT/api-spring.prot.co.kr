package kr.co.prot.api.auth;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 회원, 트레이너 탈퇴 때 Apple 연결의 refresh_token 을 철회하고 카카오 연결을 끊는다 (App Store 심사 요구). 탈퇴 응답을 막지 않는다: 키가 없거나 철회에 실패하면(5초 제한)
 * 토큰을 DB 에 남겨 두고 값 없이 한 줄만 기록한다. 성공하면 토큰 컬럼만 비우고 sub 연결 행은 그대로 둔다 (7일 안 복구와 로그인 식별에 쓴다).
 * 회원과 트레이너는 같은 카카오 앱, 같은 Apple Services ID 를 쓰므로 같은 공급자 id 가 다른 쪽 표에 탈퇴하지 않은 계정으로 남아 있으면 끊거나 철회하지 않는다
 * (그 사람은 다른 쪽 계정을 계속 쓴다). 다른 쪽도 탈퇴했다면 이쪽이 마지막이라 정리한다. 철회를 건너뛴 Apple 토큰은 다른 쪽 연결에 토큰이 없으면 넘겨 둔다
 * (이쪽 연결은 개인정보를 지울 때 없어져서, 넘기지 않으면 마지막으로 탈퇴하는 쪽에 철회할 토큰이 없다)
 */
@Component
public class SocialRevoker {

    private static final Logger log = LoggerFactory.getLogger(SocialRevoker.class);

    private final JdbcClient jdbc;
    private final AppleVerifier apple;
    private final SocialTokenCrypto crypto;
    private final KakaoClient kakao;

    public SocialRevoker(JdbcClient jdbc, AppleVerifier apple, SocialTokenCrypto crypto, KakaoClient kakao) {
        this.jdbc = jdbc;
        this.apple = apple;
        this.crypto = crypto;
        this.kakao = kakao;
    }

    private static String table(AccountType type) {
        return type == AccountType.TRAINER ? "trainer_social_accounts" : "user_social_accounts";
    }

    private static String column(AccountType type) {
        return type == AccountType.TRAINER ? "trainer_id" : "user_id";
    }

    /** 같은 공급자 id 가 다른 쪽(회원이면 트레이너, 트레이너면 회원) 표에 탈퇴하지 않은 계정으로 남아 있는지. 있으면 그 사람의 연결을 끊거나 철회하지 않는다 */
    boolean usedByOtherSide(AccountType type, String provider, String providerUserId) {
        AccountType other = type == AccountType.TRAINER ? AccountType.USER : AccountType.TRAINER;
        return jdbc.sql("select count(*) from " + table(other) + " s join " + other.table() + " a on a.id = s." + column(other)
                + " where s.provider = :p and s.provider_user_id = :i and a.deleted_at is null")
                .param("p", provider).param("i", providerUserId).query(Long.class).single() > 0;
    }

    private void handOver(AccountType type, String puid, String encrypted) {
        AccountType other = type == AccountType.TRAINER ? AccountType.USER : AccountType.TRAINER;
        jdbc.sql("update " + table(other) + " set provider_refresh_token = :t where provider = 'APPLE' and provider_user_id = :i and provider_refresh_token is null")
                .param("t", encrypted).param("i", puid).update();
    }

    /** 탈퇴 때 카카오 연결을 끊는다. 실패해도 탈퇴는 성공이고 연결 행은 7일 복구를 위해 그대로 둔다 */
    public void unlinkKakao(AccountType type, long accountId) {
        try {
            for (String puid : jdbc.sql("select provider_user_id from " + table(type) + " where " + column(type) + " = :a and provider = 'KAKAO'").param("a", accountId).query(String.class).list()) {
                unlinkKakao(type, puid);
            }
        } catch (RuntimeException e) {
            log.warn("카카오 연결 끊기 중 오류 ({})", e.getClass().getSimpleName());
        }
    }

    /** 연결 해제 때: 이 공급자 id 가 다른 쪽에서 쓰이지 않을 때만 카카오 연결을 끊는다 (실패해도 해제는 진행) */
    public void unlinkKakao(AccountType type, String puid) {
        try {
            if (usedByOtherSide(type, "KAKAO", puid)) {
                return;
            }
            if (!kakao.unlink(puid)) {
                log.warn("카카오 연결 끊기를 건너뛰었거나 실패함 ({})", type.morph());
            }
        } catch (RuntimeException e) {
            log.warn("카카오 연결 끊기 중 오류 ({})", e.getClass().getSimpleName());
        }
    }

    /** 연결 해제, 탈퇴 계정의 로그인 때: 암호화 토큰으로 Apple 철회 (다른 쪽에서 같은 sub 를 쓰면 넘겨 두고 철회하지 않는다. 실패해도 하던 일은 진행) */
    public void revokeAppleToken(AccountType type, String puid, String encrypted) {
        try {
            if (encrypted == null || !crypto.enabled()) {
                return;
            }
            if (usedByOtherSide(type, "APPLE", puid)) {
                handOver(type, puid, encrypted);
                return;
            }
            String token = crypto.decrypt(encrypted);
            if (token != null && !apple.revoke(token)) {
                log.warn("Apple 토큰 철회에 실패함 ({})", type.morph());
            }
        } catch (RuntimeException e) {
            log.warn("Apple 토큰 철회 중 오류 ({})", e.getClass().getSimpleName());
        }
    }

    public void revokeApple(AccountType type, long accountId) {
        if (!crypto.enabled()) {
            return;
        }
        try {
            List<Map<String, Object>> rows = jdbc.sql("select id, provider_user_id, provider_refresh_token from " + table(type) + " where " + column(type)
                    + " = :a and provider = 'APPLE' and provider_refresh_token is not null").param("a", accountId).query().listOfRows();
            for (Map<String, Object> r : rows) {
                if (usedByOtherSide(type, "APPLE", (String) r.get("provider_user_id"))) {
                    handOver(type, (String) r.get("provider_user_id"), (String) r.get("provider_refresh_token"));
                    continue;   // 다른 쪽 계정이 같은 Apple 계정을 쓰는 중이라 토큰을 철회하지 않고 남겨 둔다
                }
                String token = crypto.decrypt((String) r.get("provider_refresh_token"));
                if (token != null && apple.revoke(token)) {
                    jdbc.sql("update " + table(type) + " set provider_refresh_token = null where id = :id").param("id", r.get("id")).update();
                } else {
                    log.warn("Apple 토큰 철회에 실패해 토큰을 남겨 둠 ({} 연결 id={})", type.morph(), r.get("id"));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Apple 토큰 철회 중 오류 ({})", e.getClass().getSimpleName());   // 메시지에 값이 들어갈 수 있어 종류만 남긴다
        }
    }
}
