package kr.co.prot.api.auth;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 회원 탈퇴 때 Apple 연결의 refresh_token 을 철회한다 (App Store 심사 요구). 탈퇴 응답을 막지 않는다: 키가 없거나 철회에 실패하면(5초 제한)
 * 토큰을 DB 에 남겨 두고 값 없이 한 줄만 기록한다. 성공하면 토큰 컬럼만 비우고 sub 연결 행은 그대로 둔다 (7일 안 복구와 로그인 식별에 쓴다).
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

    /** 탈퇴 때 카카오 연결을 끊는다. 실패해도 탈퇴는 성공이고 연결 행은 7일 복구를 위해 그대로 둔다 */
    public void unlinkKakao(long userId) {
        try {
            for (String puid : jdbc.sql("select provider_user_id from user_social_accounts where user_id = :u and provider = 'KAKAO'").param("u", userId).query(String.class).list()) {
                if (!kakao.unlink(puid)) {
                    log.warn("카카오 연결 끊기를 건너뛰었거나 실패함 (user_id={})", userId);
                }
            }
        } catch (RuntimeException e) {
            log.warn("카카오 연결 끊기 중 오류 ({})", e.getClass().getSimpleName());
        }
    }

    /** 연결 해제 때: 이미 읽어 둔 암호화 토큰으로 Apple 철회 (실패해도 해제는 진행) */
    public void revokeAppleToken(String encrypted) {
        try {
            String token = encrypted == null || !crypto.enabled() ? null : crypto.decrypt(encrypted);
            if (token != null && !apple.revoke(token)) {
                log.warn("Apple 토큰 철회에 실패함 (연결 해제)");
            }
        } catch (RuntimeException e) {
            log.warn("Apple 토큰 철회 중 오류 ({})", e.getClass().getSimpleName());
        }
    }

    public void revokeApple(long userId) {
        if (!crypto.enabled()) {
            return;
        }
        try {
            List<Map<String, Object>> rows = jdbc.sql("select id, provider_refresh_token from user_social_accounts where user_id = :u and provider = 'APPLE' and provider_refresh_token is not null")
                    .param("u", userId).query().listOfRows();
            for (Map<String, Object> r : rows) {
                String token = crypto.decrypt((String) r.get("provider_refresh_token"));
                if (token != null && apple.revoke(token)) {
                    jdbc.sql("update user_social_accounts set provider_refresh_token = null where id = :id").param("id", r.get("id")).update();
                } else {
                    log.warn("Apple 토큰 철회에 실패해 토큰을 남겨 둠 (user_social_accounts id={})", r.get("id"));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Apple 토큰 철회 중 오류 ({})", e.getClass().getSimpleName());   // 메시지에 값이 들어갈 수 있어 종류만 남긴다
        }
    }
}
