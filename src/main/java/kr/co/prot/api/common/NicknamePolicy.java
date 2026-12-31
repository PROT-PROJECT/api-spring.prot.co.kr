package kr.co.prot.api.common;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;

/** PHP User::getNicknameRejection — 닉네임을 새로 정하거나 바꿀 때 받지 않는 이유. 문구와 목록을 PHP 와 같게 둔다 */
public final class NicknamePolicy {

    public static final String TAKEN = "이미 사용 중인 닉네임입니다.";
    public static final String CHARS = "닉네임은 한글, 영문, 숫자만 사용할 수 있습니다.";
    public static final String BANNED = "사용할 수 없는 닉네임입니다.";

    private static final Pattern ALLOWED = Pattern.compile("[가-힣a-zA-Z0-9]+");
    // 운영진 사칭과 욕설. 소문자로 바꾸고 숫자를 뺀 닉네임에 들어 있으면 받지 않는다
    private static final List<String> BANNED_WORDS = List.of(
            "관리자", "운영자", "운영진", "고객센터", "고객상담", "프로티", "트레이너", "대표", "공식", "admin", "official", "trainer",
            "씨발", "시발", "씨팔", "시팔", "씨바", "쓰발", "병신", "븅신", "지랄", "좆", "존나", "개새", "새끼야", "미친놈", "미친년", "썅", "닥쳐", "꺼져",
            "느금", "애미", "창녀", "섹스", "fuck", "shit", "bitch", "asshole", "porn");
    // 다른 낱말에 섞여 나올 수 있어 닉네임 전체가 같을 때만 막는다
    private static final List<String> BANNED_EXACT = List.of("prot", "sex", "자지", "보지");

    private NicknamePolicy() {
    }

    /** DB 를 보지 않는 검사. 받을 수 있으면 null */
    static String rejectionByText(String nickname) {
        if (!ALLOWED.matcher(nickname).matches()) {
            return CHARS;
        }
        String plain = nickname.toLowerCase(Locale.ROOT).replaceAll("[0-9]+", "");
        // 욕설 조각이 들어 있지만 흔히 쓰는 낱말은 빼고 검사한다 (PushIt, 시발점)
        String checked = plain.replace("push", " ").replace("시발점", " ");
        return BANNED_WORDS.stream().anyMatch(checked::contains) || BANNED_EXACT.contains(plain) ? BANNED : null;
    }

    /** 새 닉네임을 받을 수 없으면 403. 대소문자를 가리지 않는 비교는 열의 정렬 규칙(unicode_ci)이 한다 */
    public static void check(JdbcClient jdbc, long userId, String nickname) {
        String rejection = rejectionByText(nickname);
        if (rejection != null) {
            throw new FailedException(rejection);
        }
        // 트레이너, 대표의 이름을 써서 사칭하지 못하게 한다. 본인 성함은 그대로 쓸 수 있다
        Object ownName = jdbc.sql("select name from users where id = :id").param("id", userId).query().singleRow().get("name");
        if (!nickname.equals(ownName) && jdbc.sql("select exists (select 1 from trainers where name = :n and deleted_at is null) or exists (select 1 from owners where name = :n and deleted_at is null)")
                .param("n", nickname).query(Boolean.class).single()) {
            throw new FailedException(BANNED);
        }
        // 탈퇴하고 복구 기간이 남은 계정의 닉네임도 쓰는 중이다
        if (jdbc.sql("select count(*) from users where nickname = :n and id <> :id").param("n", nickname).param("id", userId).query(Long.class).single() > 0) {
            throw new FailedException(TAKEN);
        }
    }
}
