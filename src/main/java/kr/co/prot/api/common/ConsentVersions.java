package kr.co.prot.api.common;

import java.util.Map;

/**
 * consent_records.version 의 문서별 값 (PHP ConsentRecord 와 같아야 한다). consent_records 를 쓰는 곳은 모두 여기서 가져온다.
 * 알 수 없는 문서면 예외 (오타가 조용히 틀린 버전으로 저장되지 않게)
 */
public final class ConsentVersions {

    private static final Map<String, String> VERSIONS = Map.of(
            "USER_TERMS", "2027-01-06",
            "TRAINER_TERMS", "2027-01-06",
            "TRAINER_PROFILE", "2027-01-06",
            "MARKETING", "2027-01-06",
            "LOCATION_TERMS", "2027-01-06",
            "TRAINER_GENDER", "2027-01-06",
            "CENTER_THIRD_PARTY", "2027-01-06",
            "PT_CANCEL_RULE", "2027-01-06",
            "OWNER_TERMS", "2027-01-06",
            "PT_HEALTH", "2027-01-06");

    private ConsentVersions() {
    }

    public static String of(String document) {
        String v = VERSIONS.get(document);
        if (v == null) {
            throw new IllegalArgumentException("알 수 없는 동의 문서: " + document);
        }
        return v;
    }
}
