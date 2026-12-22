package kr.co.prot.api.common;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 검증 문구의 조사 표기('(은)는' 등)를 앞 글자의 받침에 맞게 바꾼다. PHP App\Utils\StringUtils::resolveJosa 와 같은 규칙 */
public final class Josa {

    private static final Pattern PATTERN = Pattern.compile(
            "(.)((?:\\s*\\([^()]*\\))?[\\]}'\"’”]*)(\\(은\\)는|\\(이\\)가|\\(을\\)를|\\(와\\)과)");

    // {받침 있을 때, 받침 없을 때}
    private static final Map<String, String[]> PAIRS = Map.of(
            "(은)는", new String[]{"은", "는"},
            "(이)가", new String[]{"이", "가"},
            "(을)를", new String[]{"을", "를"},
            "(와)과", new String[]{"과", "와"});

    private Josa() {
    }

    public static String resolve(String text) {
        Matcher m = PATTERN.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Boolean consonant = hasFinalConsonant(m.group(1).codePointAt(0));
            String replacement = consonant == null
                    ? m.group(0)
                    : m.group(1) + m.group(2) + PAIRS.get(m.group(3))[consonant ? 0 : 1];
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static Boolean hasFinalConsonant(int c) {
        if (c >= '가' && c <= '힣') {
            return (c - '가') % 28 != 0;
        }
        if (c >= '0' && c <= '9') {
            return "013678".indexOf(c) >= 0;
        }
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
            return "LMNR".indexOf(Character.toUpperCase(c)) >= 0;
        }
        return null;
    }
}
