package kr.co.prot.api.auth;

/** 소셜 공급자가 확인해 준 사람. phone 은 공급자가 인증한 번호(숫자 0 으로 시작, 하이픈 없음)이고 없으면 null. refreshToken 은 Apple 이 준 것(철회용)이고 없으면 null */
public record SocialIdentity(String provider, String id, String phone, String name, String refreshToken) {

    public SocialIdentity(String provider, String id, String phone, String name) {
        this(provider, id, phone, name, null);
    }
}
