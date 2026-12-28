package kr.co.prot.api.auth;

/** 로그인한 계정 (토큰의 prv 로 종류, sub 로 id) */
public record Account(AccountType type, long id) {
}
