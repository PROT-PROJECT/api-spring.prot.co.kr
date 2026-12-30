package kr.co.prot.api.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Laravel LengthAwarePaginator 를 리소스 컬렉션으로 내보낸 JSON({data, links, meta}) 과 같은 모양을 만든다 */
public final class Paginator {

    /** page 쿼리값. 정수가 아니거나 1 보다 작으면 1 (Laravel 의 페이지 해석) */
    public static int pageOf(String page) {
        try {
            return Math.max(1, Integer.parseInt(page.trim()));
        } catch (RuntimeException e) {
            return 1;
        }
    }


    /** 요청 쿼리(page 만 뺀 정렬, 검색, 필터, 페이지 크기)를 그대로 이어 붙인 링크를 만든다 (Laravel withQueryString) */
    public static java.util.function.IntFunction<String> keepQuery(String path, Map<String, String> params) {
        StringBuilder query = new StringBuilder();
        params.forEach((k, v) -> {
            if (!"page".equals(k) && v != null) {
                query.append(java.net.URLEncoder.encode(k, java.nio.charset.StandardCharsets.UTF_8)).append('=')
                        .append(java.net.URLEncoder.encode(v, java.nio.charset.StandardCharsets.UTF_8)).append('&');
            }
        });
        return p -> path + "?" + query + "page=" + p;
    }

    private static final int ON_EACH_SIDE = 3;

    private Paginator() {
    }

    public static Map<String, Object> of(List<?> items, long total, int page, int perPage, String path) {
        return of(items, total, page, perPage, path, p -> path + "?page=" + p);
    }

    /** 링크를 만드는 함수를 받는다 (쿼리 문자열을 유지하는 목록용. PHP 가 paginator 의 query 옵션에 요청 쿼리를 넘기는 경우) */
    public static Map<String, Object> of(List<?> items, long total, int page, int perPage, String path, java.util.function.IntFunction<String> url) {
        int lastPage = (int) Math.max(1, Math.ceil((double) total / perPage));

        Map<String, Object> links = new LinkedHashMap<>();
        links.put("first", url.apply(1));
        links.put("last", url.apply(lastPage));
        links.put("prev", page > 1 ? url.apply(page - 1) : null);
        links.put("next", page < lastPage ? url.apply(page + 1) : null);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("current_page", page);
        meta.put("from", items.isEmpty() ? null : (page - 1) * perPage + 1);
        meta.put("last_page", lastPage);
        meta.put("links", linkCollection(url, page, lastPage));
        meta.put("path", path);
        meta.put("per_page", perPage);
        meta.put("to", items.isEmpty() ? null : (page - 1) * perPage + items.size());
        meta.put("total", total);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", items);
        body.put("links", links);
        body.put("meta", meta);
        return body;
    }

    private static Map<String, Object> link(String url, String label, Integer page, boolean active) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", url);
        m.put("label", label);
        m.put("page", page);
        m.put("active", active);
        return m;
    }

    // 건너뛴 구간 표시는 page 키가 없다
    private static Map<String, Object> gap() {
        Map<String, Object> m = link(null, "...", null, false);
        m.remove("page");
        return m;
    }

    // Laravel UrlWindow 의 숫자 링크 창 (한쪽 3개씩)
    private static List<Map<String, Object>> linkCollection(java.util.function.IntFunction<String> url, int current, int last) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(link(current > 1 ? url.apply(current - 1) : null, "&laquo; Previous", current > 1 ? current - 1 : null, false));

        List<Integer> first;
        List<Integer> slider = null;
        List<Integer> end = null;
        int window = ON_EACH_SIDE + 4;
        if (last < ON_EACH_SIDE * 2 + 8) {
            first = range(1, last);
        } else if (current <= window) {
            first = range(1, window + ON_EACH_SIDE);
            end = range(last - 1, last);
        } else if (current > last - window) {
            first = range(1, 2);
            end = range(last - (window + (ON_EACH_SIDE - 1)), last);
        } else {
            first = range(1, 2);
            slider = range(current - ON_EACH_SIDE, current + ON_EACH_SIDE);
            end = range(last - 1, last);
        }

        addPages(out, url, first, current);
        if (slider != null) {
            out.add(gap());
            addPages(out, url, slider, current);
        }
        if (end != null) {
            out.add(gap());
            addPages(out, url, end, current);
        }

        out.add(link(current < last ? url.apply(current + 1) : null, "Next &raquo;", current < last ? current + 1 : null, false));
        return out;
    }

    private static void addPages(List<Map<String, Object>> out, java.util.function.IntFunction<String> url, List<Integer> pages, int current) {
        for (int p : pages) {
            out.add(link(url.apply(p), String.valueOf(p), p, p == current));
        }
    }

    private static List<Integer> range(int from, int to) {
        List<Integer> r = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            r.add(i);
        }
        return r;
    }
}
