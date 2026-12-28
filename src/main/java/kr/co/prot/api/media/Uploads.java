package kr.co.prot.api.media;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;

/**
 * 한 요청에 올라온 파일들. RequestNormalizeFilter 가 multipart 의 파일 파트를 모아 요청 속성에 두고, 본문 JSON 에는 그 자리에 표식 글자("~upload:N~")를 넣는다.
 * 컨트롤러는 본문 값이 표식이면 {@link #resolve} 로 파일을 찾는다. 파일이 없는 요청(JSON)에서는 표식을 파일로 보지 않는다
 */
public final class Uploads {

    public static final String ATTR = "prot.uploads";
    private static final Uploads NONE = new Uploads(List.of());

    private final List<Upload> files;

    public Uploads(List<Upload> files) {
        this.files = files;
    }

    public static Uploads of(HttpServletRequest request) {
        Object v = request.getAttribute(ATTR);
        return v instanceof Uploads u ? u : NONE;
    }

    public static String marker(int index) {
        return Upload.MARKER_PREFIX + index + Upload.MARKER_SUFFIX;
    }

    /** 본문 값이 표식이면 그 파일, 아니면 null */
    public Upload resolve(Object value) {
        if (!(value instanceof String s) || !s.startsWith(Upload.MARKER_PREFIX) || !s.endsWith(Upload.MARKER_SUFFIX)) {
            return null;
        }
        String n = s.substring(Upload.MARKER_PREFIX.length(), s.length() - Upload.MARKER_SUFFIX.length());
        if (!n.matches("\\d{1,6}")) {
            return null;
        }
        int i = Integer.parseInt(n);
        return i < files.size() ? files.get(i) : null;
    }
}
