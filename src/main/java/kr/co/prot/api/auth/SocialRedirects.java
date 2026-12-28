package kr.co.prot.api.auth;

import java.util.Arrays;
import java.util.List;

/** 허용하는 redirect_uri 목록 (쉼표로 구분, 정확히 일치만). 비어 있으면 아무것도 허용하지 않는다 */
final class SocialRedirects {

    private SocialRedirects() {
    }

    static List<String> parse(String csv) {
        return csv == null ? List.of() : Arrays.stream(csv.split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList();
    }
}
