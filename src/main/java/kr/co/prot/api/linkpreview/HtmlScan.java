package kr.co.prot.api.linkpreview;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTML 에서 meta 태그와 첫 title 만 읽는다 (PHP 는 DOMDocument + XPath 로 //meta[@property='og:title']/@content, //title).
 * 주석, script, style 안은 건너뛰고 속성 이름은 소문자로, 값은 HTML 엔티티를 풀어 읽는다. 속성이 겹치면 앞의 것을 쓴다.
 * 완전한 HTML 파서는 아니라서 깨진 HTML 에서는 libxml2 와 결과가 다를 수 있다 (읽는 것은 글자와 http, https 주소뿐이다)
 */
final class HtmlScan {

    private final List<Map<String, String>> metas = new ArrayList<>();
    String title;

    private HtmlScan() {
    }

    /** 문서 순서로 첫 meta 중 속성 attr 이 value 와 정확히 같고 content 가 있는 것의 content */
    String meta(String attr, String value) {
        for (Map<String, String> m : metas) {
            if (value.equals(m.get(attr)) && m.containsKey("content")) {
                return m.get("content");
            }
        }
        return "";
    }

    static HtmlScan of(String html) {
        HtmlScan scan = new HtmlScan();
        String lower = html.toLowerCase(Locale.ROOT);
        int n = html.length();
        int i = 0;
        while (i < n) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                break;
            }
            if (html.startsWith("<!--", lt)) {
                int end = html.indexOf("-->", lt + 4);
                i = end < 0 ? n : end + 3;
                continue;
            }
            if (lt + 1 >= n) {
                break;
            }
            char c = html.charAt(lt + 1);
            if (c == '!' || c == '?' || c == '/') {
                int end = html.indexOf('>', lt + 1);
                i = end < 0 ? n : end + 1;
                continue;
            }
            if (!Character.isLetter(c)) {
                i = lt + 1;
                continue;
            }
            int p = lt + 1;
            while (p < n && (Character.isLetterOrDigit(html.charAt(p)) || html.charAt(p) == '-' || html.charAt(p) == ':')) {
                p++;
            }
            String name = lower.substring(lt + 1, p);
            Map<String, String> attrs = new HashMap<>();
            while (p < n) {
                while (p < n && (Character.isWhitespace(html.charAt(p)) || html.charAt(p) == '/')) {
                    p++;
                }
                if (p >= n) {
                    break;
                }
                if (html.charAt(p) == '>') {
                    p++;
                    break;
                }
                int ns = p;
                while (p < n && !Character.isWhitespace(html.charAt(p)) && html.charAt(p) != '=' && html.charAt(p) != '>' && html.charAt(p) != '/') {
                    p++;
                }
                String an = lower.substring(ns, p);
                while (p < n && Character.isWhitespace(html.charAt(p))) {
                    p++;
                }
                String av = "";
                if (p < n && html.charAt(p) == '=') {
                    p++;
                    while (p < n && Character.isWhitespace(html.charAt(p))) {
                        p++;
                    }
                    if (p < n && (html.charAt(p) == '"' || html.charAt(p) == '\'')) {
                        char q = html.charAt(p);
                        int end = html.indexOf(q, p + 1);
                        if (end < 0) {
                            end = n;
                        }
                        av = html.substring(p + 1, end);
                        p = Math.min(n, end + 1);
                    } else {
                        int vs = p;
                        while (p < n && !Character.isWhitespace(html.charAt(p)) && html.charAt(p) != '>') {
                            p++;
                        }
                        av = html.substring(vs, p);
                    }
                }
                if (!an.isEmpty()) {
                    attrs.putIfAbsent(an, decode(av));
                }
            }
            i = p;
            switch (name) {
                case "script", "style" -> {
                    int end = lower.indexOf("</" + name, i);
                    i = end < 0 ? n : end;
                }
                case "meta" -> scan.metas.add(attrs);
                case "title" -> {
                    int end = lower.indexOf("</title", i);
                    if (scan.title == null) {
                        scan.title = decode((end < 0 ? html.substring(i) : html.substring(i, end)).replaceAll("<[^>]*>", ""));
                    }
                    i = end < 0 ? n : end;
                }
                default -> {
                }
            }
        }
        return scan;
    }

    private static final Map<String, String> NAMED = Map.ofEntries(
            Map.entry("amp", "&"), Map.entry("lt", "<"), Map.entry("gt", ">"), Map.entry("quot", "\""), Map.entry("apos", "'"), Map.entry("nbsp", "\u00a0"),
            Map.entry("copy", "\u00a9"), Map.entry("reg", "\u00ae"), Map.entry("hellip", "\u2026"), Map.entry("middot", "\u00b7"), Map.entry("ndash", "\u2013"),
            Map.entry("mdash", "\u2014"), Map.entry("lsquo", "\u2018"), Map.entry("rsquo", "\u2019"), Map.entry("ldquo", "\u201c"), Map.entry("rdquo", "\u201d"),
            Map.entry("laquo", "\u00ab"), Map.entry("raquo", "\u00bb"), Map.entry("bull", "\u2022"), Map.entry("trade", "\u2122"), Map.entry("times", "\u00d7"),
            Map.entry("deg", "\u00b0"), Map.entry("euro", "\u20ac"), Map.entry("yen", "\u00a5"), Map.entry("pound", "\u00a3"), Map.entry("cent", "\u00a2"));

    static String decode(String s) {
        if (s.indexOf('&') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '&') {
                out.append(c);
                continue;
            }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 10) {
                out.append(c);
                continue;
            }
            String ent = s.substring(i + 1, semi);
            String rep = null;
            try {
                if (ent.startsWith("#x") || ent.startsWith("#X")) {
                    rep = new String(Character.toChars(Integer.parseInt(ent.substring(2), 16)));
                } else if (ent.startsWith("#")) {
                    rep = new String(Character.toChars(Integer.parseInt(ent.substring(1))));
                } else {
                    rep = NAMED.get(ent);
                }
            } catch (IllegalArgumentException e) {
                rep = null;
            }
            if (rep == null) {
                out.append(c);
            } else {
                out.append(rep);
                i = semi;
            }
        }
        return out.toString();
    }
}
