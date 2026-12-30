package kr.co.prot.api.auth;

import java.util.Locale;

/**
 * 소셜 공급자가 확인해 준 사람. phone 은 공급자가 인증한 번호(숫자 0 으로 시작, 하이픈 없음)이고 없으면 null. refreshToken 은 Apple 이 준 것(철회용)이고 없으면 null.
 * email 은 공급자가 확인했다고 한 주소만 담는다 (확인 여부는 KakaoClient, AppleVerifier 가 거른다). 소문자로 맞추고, 주소 모양이 아니거나 저장 칸(255자)보다 길면 null.
 * 빈 글자는 "주소는 왔지만 쓸 수 없다"(Apple 이메일 숨기기, 미확인)는 뜻이라 저장해 둔 주소를 비우는 데만 쓴다
 */
public record SocialIdentity(String provider, String id, String phone, String name, String refreshToken, String email) {

    public SocialIdentity {
        if (email != null && !email.isEmpty()) {
            email = email.strip().toLowerCase(Locale.ROOT);
            if (email.length() > 255 || email.indexOf('@') < 1) {
                email = null;
            }
        }
    }

    public SocialIdentity(String provider, String id, String phone, String name) {
        this(provider, id, phone, name, null, null);
    }
}
