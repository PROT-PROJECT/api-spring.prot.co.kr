package kr.co.prot.api.media;

import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 한 요청에 올라온 파일들. RequestNormalizeFilter 가 multipart 의 파일 파트를 모아 요청 속성에 두고, 본문 JSON 에는 그 자리에 표식 글자("~upload:N~")를 넣는다.
 * 표식에는 요청마다 새로 뽑은 무작위 값(nonce)이 들어 있어, 글 칸에 같은 모양의 글자를 보내도 파일로 읽히지 않는다 (PHP 에서 글 값은 파일이 될 수 없다).
 * 컨트롤러는 본문 값이 표식이면 {@link #resolve} 로 파일을 찾는다. 파일이 없는 요청(JSON)에서는 표식을 파일로 보지 않는다
 */
public final class Uploads {

    public static final String ATTR = "prot.uploads";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Uploads NONE = new Uploads(List.of(), "");
    private static final Pattern MARKER = Pattern.compile("~upload:([0-9a-f]{32}):(\\d{1,6})~");

    private final List<Upload> files;
    private final String nonce;

    public Uploads(List<Upload> files) {
        this(files, newNonce());
    }

    public Uploads(List<Upload> files, String nonce) {
        this.files = files;
        this.nonce = nonce;
    }

    /** 요청 하나에서 쓸 표식 값. 필터가 표식을 만들 때 쓰고 같은 값으로 Uploads 를 만든다 */
    public static String newNonce() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public static Uploads of(HttpServletRequest request) {
        Object v = request.getAttribute(ATTR);
        return v instanceof Uploads u ? u : NONE;
    }

    public static String marker(String nonce, int index) {
        return Upload.MARKER_PREFIX + nonce + ":" + index + Upload.MARKER_SUFFIX;
    }

    public String marker(int index) {
        return marker(nonce, index);
    }

    /** 본문 값이 이 요청의 표식이면 그 파일, 아니면 null */
    public Upload resolve(Object value) {
        if (files.isEmpty() || !(value instanceof String s)) {
            return null;
        }
        Matcher m = MARKER.matcher(s);
        if (!m.matches() || !m.group(1).equals(nonce)) {
            return null;
        }
        int i = Integer.parseInt(m.group(2));
        return i < files.size() ? files.get(i) : null;
    }
}
