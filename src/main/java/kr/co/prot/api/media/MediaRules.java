package kr.co.prot.api.media;

import java.util.List;
import java.util.Map;
import java.util.Set;
import kr.co.prot.api.common.Rules;

/**
 * 사진 칸 검증 (PHP BaseFormRequest::mediaRules, imageFileRules, blockedExtensionRule, ImageRequest). Laravel 은 bail 이 없으면 실패한 규칙마다 메시지를 내므로
 * 파일 규칙(file, mimes, extensions, max, 막은 확장자)은 규칙마다 따로 덧붙인다. 문구는 PHP resources/lang/ko/validation.php 와 같다
 */
public final class MediaRules {

    public static final List<String> EXTENSIONS = List.of("jpg", "jpeg", "png", "gif", "webp");
    public static final long MAX_KILOBYTES = 10240;
    private static final String VALUES = String.join(", ", EXTENSIONS);
    // Laravel validateMimes 가 막는 클라이언트 확장자
    private static final Set<String> PHP_EXTENSIONS = Set.of("php", "php3", "php4", "php5", "php7", "php8", "phtml", "phar");
    // Spatie FileAdder::$defaultDisallowedExtensions
    private static final Set<String> BLOCKED = Set.of("php", "php3", "php4", "php5", "php6", "php7", "php8", "phtml", "phtm", "pht", "phps", "phar", "shtml", "shtm", "stm",
            "htaccess", "htpasswd", "cgi", "pl", "asp", "aspx", "jsp", "jspx");

    private MediaRules() {
    }

    /**
     * imageFileRules: [required|nullable, file, mimes, extensions(이름에 확장자가 있을 때. forceExtensions 면 늘), max, 막은 확장자].
     * value 는 본문 값(표식이면 파일). 값이 없으면(null) required 만 본다
     */
    public static void imageFile(Rules r, String field, Object value, Uploads uploads, boolean required, boolean forceExtensions) {
        if (value == null) {
            if (required) {
                r.addErrorAlso(field, r.name(field), ":attribute(을)를 입력해주세요.");
            }
            return;
        }
        Upload u = uploads.resolve(value);
        if (u == null) {
            // 파일이 아닌 값: file, mimes 가 실패하고 (extensions 는 ImageRequest 만)
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 파일이어야 합니다.");
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 다음 형식의 파일이어야 합니다: " + VALUES + ".");
            if (forceExtensions) {
                r.addErrorAlso(field, r.name(field), ":attribute(은)는 다음 확장자의 파일이어야 합니다: " + VALUES + ".");
            }
            return;
        }
        String clientExt = u.clientExtension().strip();
        if (PHP_EXTENSIONS.contains(clientExt) || !Set.of("image/jpeg", "image/png", "image/gif", "image/webp").contains(u.mime())) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 다음 형식의 파일이어야 합니다: " + VALUES + ".");
        }
        if ((forceExtensions || !clientExt.isEmpty()) && !EXTENSIONS.contains(clientExt)) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 다음 확장자의 파일이어야 합니다: " + VALUES + ".");
        }
        if (u.size() / 1024.0 > MAX_KILOBYTES) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 " + MAX_KILOBYTES + "킬로바이트를 초과할 수 없습니다.");
        }
        if (BLOCKED.contains(clientExt) || BLOCKED.contains(u.guessedExtension())) {
            r.addErrorAlso(field, "", "올릴 수 없는 파일 형식입니다.");
        }
    }

    /** mediaRules($value): 파일이면 파일 규칙(nullable), 아니면 nullable array */
    public static void media(Rules r, String field, Object value, Uploads uploads) {
        if (value == null) {
            return;
        }
        if (uploads.resolve(value) != null) {
            imageFile(r, field, value, uploads, false, false);
        } else if (!(value instanceof List || value instanceof Map)) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 배열이어야 합니다.");
        }
    }

    /**
     * 사진 목록 칸: [nullable, array, max:개수(있으면)] + 항목마다 itemRule. perItem 은 항목 하나를 검사한다 (field.키, 값)
     */
    public static void list(Rules r, String field, Object value, Integer max, java.util.function.BiConsumer<String, Object> perItem) {
        if (value == null) {
            return;
        }
        if (!(value instanceof List || value instanceof Map)) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 배열이어야 합니다.");
            return;
        }
        int n = value instanceof List<?> l ? l.size() : ((Map<?, ?>) value).size();
        if (max != null && n > max) {
            r.addErrorAlso(field, r.name(field), ":attribute(은)는 " + max + "개를 초과할 수 없습니다.");
        }
        if (value instanceof List<?> l) {
            for (int i = 0; i < l.size(); i++) {
                perItem.accept(field + "." + i, l.get(i));
            }
        } else {
            ((Map<?, ?>) value).forEach((k, v) -> perItem.accept(field + "." + k, v));
        }
    }
}
