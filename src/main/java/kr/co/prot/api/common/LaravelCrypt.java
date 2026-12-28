package kr.co.prot.api.common;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Laravel Crypt::encryptString / decryptString 과 같은 형식 (AES-256-CBC, base64(JSON {iv, value, mac, tag})). PHP 가 APP_KEY 로 만든 값을 읽고 쓴다.
 * 키(APP_KEY)는 환경 변수로만 받고 로그, 예외 메시지에 값을 남기지 않는다. 키가 없으면 쓸 수 없다 (available() 로 먼저 확인).
 */
@Component
public class LaravelCrypt {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final byte[] key;

    public LaravelCrypt(@Value("${APP_KEY:}") String appKey) {
        this.key = parse(appKey);
    }

    /** 시험용: 키를 직접 준다 ("base64:..." 또는 32바이트 글자) */
    public static LaravelCrypt of(String appKey) {
        return new LaravelCrypt(appKey);
    }

    private static byte[] parse(String appKey) {
        if (appKey == null || appKey.isBlank()) {
            return null;
        }
        // 앞뒤 공백, 줄바꿈이 섞이거나 base64 가 깨졌어도 서버가 뜨지 않으면 안 된다: 키 없음으로 본다 (이 경로만 501 로 PHP 에 되돌린다)
        String key = appKey.trim();
        try {
            byte[] k = key.startsWith("base64:") ? Base64.getDecoder().decode(key.substring(7).trim()) : key.getBytes(StandardCharsets.UTF_8);
            return k.length == 32 ? k : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public boolean available() {
        return key != null;
    }

    public String encryptString(String plain) {
        requireKey();
        try {
            byte[] iv = new byte[16];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            String value = Base64.getEncoder().encodeToString(c.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
            String ivB64 = Base64.getEncoder().encodeToString(iv);
            String json = "{\"iv\":\"" + ivB64 + "\",\"value\":\"" + value + "\",\"mac\":\"" + mac(ivB64, value) + "\",\"tag\":\"\"}";
            return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("암호화하지 못했습니다");
        }
    }

    /** 형식이 틀리거나 MAC 이 맞지 않으면 예외 (메시지에 값이 들어가지 않는다). Laravel DecryptException 과 같이 500 이 된다 */
    public String decryptString(String payload) {
        requireKey();
        try {
            JsonNode n = JSON.readTree(new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8));
            String ivB64 = n.path("iv").asString("");
            String value = n.path("value").asString("");
            String mac = n.path("mac").asString("");
            if (ivB64.isEmpty() || value.isEmpty() || !MessageDigest.isEqual(mac(ivB64, value).getBytes(StandardCharsets.UTF_8), mac.getBytes(StandardCharsets.UTF_8))) {
                throw new IllegalStateException("복호화하지 못했습니다");
            }
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(Base64.getDecoder().decode(ivB64)));
            return new String(c.doFinal(Base64.getDecoder().decode(value)), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalStateException("복호화하지 못했습니다");
        }
    }

    private String mac(String ivB64, String value) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        StringBuilder hex = new StringBuilder();
        for (byte b : m.doFinal((ivB64 + value).getBytes(StandardCharsets.UTF_8))) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private void requireKey() {
        if (key == null) {
            throw new NotInSpringException("APP_KEY 가 없어 건강정보를 암호화할 수 없습니다");
        }
    }
}
