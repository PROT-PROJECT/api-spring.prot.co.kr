package kr.co.prot.api.auth;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 소셜 refresh_token 을 DB 에 두기 위한 AES-256-GCM 암호화. 키(SOCIAL_TOKEN_KEY, base64 32바이트)가 없거나 모양이 틀리면 꺼진다 (enabled=false):
 * 이때는 토큰을 저장하지 않고 철회도 건너뛰며 로그인은 그대로 된다. 저장 형식은 base64(nonce 12바이트 + 암호문 + 태그). 값은 로그에 남기지 않는다
 */
@Component
public class SocialTokenCrypto {

    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;

    public SocialTokenCrypto(@Value("${prot.social.token-key}") String base64Key) {
        SecretKeySpec k = null;
        try {
            byte[] raw = base64Key == null || base64Key.isBlank() ? new byte[0] : Base64.getDecoder().decode(base64Key.trim());
            if (raw.length == 32) {
                k = new SecretKeySpec(raw, "AES");
            }
        } catch (IllegalArgumentException e) {
            // 잘못된 키는 없는 것으로 본다
        }
        this.key = k;
    }

    public boolean enabled() {
        return key != null;
    }

    /** 꺼져 있으면 null */
    public String encrypt(String plain) {
        if (key == null || plain == null) {
            return null;
        }
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            byte[] ct = c.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + ct.length).put(nonce).put(ct).array());
        } catch (java.security.GeneralSecurityException e) {
            return null;
        }
    }

    /** 꺼져 있거나 키가 다르거나 변조되면 null */
    public String decrypt(String stored) {
        if (key == null || stored == null) {
            return null;
        }
        try {
            byte[] all = Base64.getDecoder().decode(stored);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }
}
