package kr.co.prot.api.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

/**
 * 계정 종류 (PHP App\Utils\AuthUtils::ACCOUNTS). 토큰의 prv 클레임은 계정 모델 클래스 이름의 sha1 이라 그것으로 종류를 구분한다.
 * morph 는 *_type 칸에 들어가는 값 (location_usages.account_type 등)
 */
public enum AccountType {
    USER("App\\Models\\User", "user", "users"),
    TRAINER("App\\Models\\Trainer", "trainer", "trainers"),
    OWNER("App\\Models\\Owner", "owner", "owners"),
    ADMIN("App\\Models\\Admin", "admin", "admins");

    /** PHP Admin::TOKEN_TTL_MINUTES — 관리자 로그인 유지 시간(분) */
    static final long ADMIN_TOKEN_TTL_MINUTES = 720;

    private final String prv;
    private final String morph;
    private final String table;

    AccountType(String phpClass, String morph, String table) {
        this.prv = sha1(phpClass);
        this.morph = morph;
        this.table = table;
    }

    /** 토큰의 prv 클레임 값 */
    public String prv() {
        return prv;
    }

    public String morph() {
        return morph;
    }

    /** 계정 테이블. enum 상수만 쓰므로 SQL 에 그대로 넣어도 안전하다 */
    public String table() {
        return table;
    }

    public static Optional<AccountType> ofPrv(String prv) {
        for (AccountType t : values()) {
            if (t.prv.equals(prv)) {
                return Optional.of(t);
            }
        }
        return Optional.empty();
    }

    private static String sha1(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
