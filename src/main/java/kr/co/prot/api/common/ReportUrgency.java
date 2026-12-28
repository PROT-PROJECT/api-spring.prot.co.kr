package kr.co.prot.api.common;

import java.util.List;
import java.util.stream.Collectors;

/** 긴급 신고 사유 (성적인 내용, 사기·개인정보 요구). 대화 신고의 긴급 판정과 지점별 지표의 긴급 신고 수가 이 한 곳을 쓴다 */
public final class ReportUrgency {

    public static final List<String> REASONS = List.of("SEXUAL", "FRAUD");

    /** SQL 의 in 목록: ('SEXUAL', 'FRAUD') */
    public static final String SQL_IN = REASONS.stream().map(r -> "'" + r + "'").collect(Collectors.joining(", ", "(", ")"));

    private ReportUrgency() {
    }

    public static boolean is(Object reason) {
        return REASONS.contains(reason);
    }
}
